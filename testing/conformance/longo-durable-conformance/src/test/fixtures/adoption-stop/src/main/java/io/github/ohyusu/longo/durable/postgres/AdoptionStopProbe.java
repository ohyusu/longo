package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority.CollectChoice;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.durable.protocol.DurableStepEvidence;
import io.github.ohyusu.longo.harness.step.SourceMessageDigests;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.durable.session.EffectDisclosure;
import io.github.ohyusu.longo.durable.session.InteractionAuthorization;
import io.github.ohyusu.longo.durable.session.InteractionMaterialResolver;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.protocol.decode.CommandReadContext;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.protocol.json.RawJsonDocument;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.service.ManagedServiceMain;
import io.github.ohyusu.longo.service.RegisteredManagedExecutionHost;
import io.github.ohyusu.longo.service.application.ManagedReadApplicationFactory;
import io.github.ohyusu.longo.service.application.ManagedReadApplications;
import io.github.ohyusu.longo.service.application.release.OrderedRuntimeArtifacts;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.run.ProcessStopPolicy;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import tools.jackson.databind.json.JsonMapper;

/** JAR-only consumer probing child Step adoption against the native WAIT_CONFIRMED stop boundary. */
public final class AdoptionStopProbe {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final IntentActor ACTOR = new IntentActor("collect-probe", "owner", ActorKind.SERVICE);
    private static final String OWNER = InternalMaterialCodec.encode(Map.of("owner", "collect-probe"), 1024).digest();
    private static final TrustedOwner OWNER_AUTHORITY = new TrustedOwner(ACTOR, OWNER, action -> true);
    private static final byte[] TEST_KEY = new byte[32]; // Isolated fixture material, never deployment credentials.

    public static void main(String[] args) throws Exception {
        require(args.length <= 2 && (args.length == 0 || args[0].equals("stop-after-adoption")),
                "Usage: AdoptionStopProbe [stop-after-adoption [runtime-mode]]");
        ProcessRuntimeMode mode = args.length < 2 ? ProcessRuntimeMode.INTERPRETED : ProcessRuntimeMode.valueOf(args[1]);
        String url = System.getenv("LONGO_DURABLE_TEST_URL");
        require(url != null && url.startsWith("jdbc:postgresql://127.0.0.1:"), "Explicit isolated loopback PostgreSQL URL required");
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(System.getenv().getOrDefault("LONGO_DURABLE_TEST_USER", "postgres"));
        config.setPassword(System.getenv().getOrDefault("LONGO_DURABLE_TEST_PASSWORD", ""));
        config.setMaximumPoolSize(20); config.setMinimumIdle(0); config.setConnectionTimeout(5000);
        config.setPoolName("adoption-stop-probe");
        try (var database = new HikariDataSource(config)) {
            migrate(database);
            try (var fixture = new Fixture(database, mode)) {
                stopAfterAdoption(fixture);
                System.out.println("PASS stop-after-adoption " + mode + " originalRun=" + fixture.run);
            }
        }
    }

    private static void stopAfterAdoption(Fixture f) throws Exception {
        f.startOriginal();
        f.barrier.armed.set(true);
        f.prepareCollect();
        f.controls.deliverChild();
        require(f.barrier.committed.await(25, TimeUnit.SECONDS), "Exact original T1 adoption commit not reached");
        var work = f.workRow();
        require(work.text("adoption_ref") != null, "Original Longo adoption absent after commit");
        var proof = f.document(work.text("adoption_ref"), PostgresChildSelections.AdoptionProof.class);
        var choice = f.only("SELECT effect_id,result_digest FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND operation='materialize:result' AND result_digest=?",
                f.namespace, f.run, proof.resultRef());
        UUID effectId = UUID.fromString(choice.text("effect_id"));
        UUID runId = UUID.fromString(f.run);
        byte[] checkpointBeforeStop = f.only(
                "SELECT continuation_envelope FROM cf_durable_run WHERE run_id=?", runId)
                .bytes("continuation_envelope").clone();
        require(checkpointBeforeStop.length > 0, "Original native checkpoint is empty");
        var inputFrame = f.document(proof.inputFrameRef(), DurableAgentFrame.class);
        var selectedContinuation = f.document(proof.resultRef(), DurableAgentContinuation.class);
        var selectedFrame = f.document(selectedContinuation.frameRef(), DurableAgentFrame.class);
        require(f.run.equals(inputFrame.agentRunId())
                        && f.run.equals(selectedContinuation.runId())
                        && f.run.equals(selectedFrame.agentRunId()),
                "Original selection evidence changed Run identity");
        require(!selectedFrame.currentStep().isEmpty(), "Selected materialization has no provider Step");
        var selectedStep = DurableStepEvidence.decode(selectedFrame.currentStep());
        String selectedStepDigest = bareDigest(selectedStep.stepDigest());
        require(selectedStepDigest.equals(proof.stepRef()), "Adoption proof does not identify the selected Step");
        require(f.publicWork().adoption().orElseThrow().stepRef().equals(proof.stepRef()),
                "Public Step identity differs from its original adoption proof");
        var inputMessages = AgentObservationCodec.decodeMessages(inputFrame.agentState().get("messages"));
        int childMessageIndex = Math.toIntExact(proof.messageIndex());
        require(childMessageIndex >= 0 && childMessageIndex < inputMessages.size(),
                "Original child transcript position is outside the input frame");
        var originalChildMessage = inputMessages.get(childMessageIndex);
        require(originalChildMessage.id().value().equals(proof.messageId()),
                "Input frame lacks the original child message at its recorded position");
        require(bareDigest(SourceMessageDigests.messageDigest(originalChildMessage)).equals(proof.messageDigest()),
                "Input child message differs from the retained original digest");
        require(inputMessages.stream().filter(message -> message.id().value().equals(proof.messageId())).count() == 1,
                "Original child message identity is not unique in the input transcript");
        require(selectedStep.messages().contains(originalChildMessage),
                "Selected provider Step does not contain the original child message verbatim");
        boolean inputStepPresent = !inputFrame.currentStep().isEmpty();
        String inputStepDigest = inputStepPresent
                ? bareDigest(DurableStepEvidence.decode(inputFrame.currentStep()).stepDigest()) : "";
        require(!selectedStepDigest.equals(inputStepDigest), "Fixture did not select a distinct subsequent provider Step");
        require(f.only("SELECT consumed_at FROM cf_durable_effect WHERE run_id=? AND effect_id=?", runId, effectId)
                .value("consumed_at") == null, "Selected materialize occurrence was already consumed");
        require(f.publicWork().adoption().isPresent(), "Public read did not expose original early Step adoption");
        var nativeStore = new PostgresDurableStore(f.database);
        var id = new ProcessRunId(f.run);
        nativeStore.requestCancel(new DurableStore.CancelCommand(id));
        require(nativeStore.findRun(id).orElseThrow().termination().policy().mode() == ProcessStopPolicy.Mode.WAIT_CONFIRMED,
                "Wrong original stop policy");
        f.barrier.released.countDown();
        await(() -> nativeStore.findRun(id).orElseThrow().status().name().equals("CANCELLED"), "original CF cancellation terminal");
        var after = f.only("SELECT status,consumed_at FROM cf_durable_effect WHERE run_id=? AND effect_id=?", runId, effectId);
        require(f.publicWork().adoption().isPresent(), "Expected early Step adoption was not retained");
        require(after.text("status").equals("COMPLETED"), "Original effect result was not preserved");
        require(after.value("consumed_at") == null, "Original candidate was consumed unexpectedly");
        byte[] checkpointAfterStop = f.only(
                "SELECT continuation_envelope FROM cf_durable_run WHERE run_id=?", runId)
                .bytes("continuation_envelope");
        boolean checkpointUnchanged = Arrays.equals(checkpointBeforeStop, checkpointAfterStop);
        require(checkpointUnchanged, "Native continuation changed across the stopped selection window");
        require(f.publicWork().adoption().orElseThrow().stepRef().equals(selectedStepDigest),
                "Retained public adoption no longer identifies the unconsumed selected Step");
        require(f.controls.parentCalls.get() == 1, "A successor provider ran after the stop");
        long adoptedFacts = f.only("SELECT count(*) AS n FROM cfa_durable_session_revision_fact WHERE scope_id=? AND session_id=? AND kind='CHILD_ADOPTED'",
                f.domain, f.session.sessionId()).number("n");
        require(adoptedFacts == 1, "Expected one original public child-adopted fact");
        // This observes selection publication without consumption of the later materialize occurrence.
        // The original tool message already exists in an earlier committed inputFrame.
        Map<String, Object> observation = new LinkedHashMap<>();
        observation.put("scenario", "stop-after-adoption");
        observation.put("mode", f.mode.name());
        observation.put("runStatus", "CANCELLED");
        observation.put("publicAdoption", true);
        observation.put("effectStatus", after.text("status"));
        observation.put("consumed", false);
        observation.put("parentProviderCalls", f.controls.parentCalls.get());
        observation.put("childProviderCalls", f.controls.childCalls.get());
        observation.put("childAdoptedFacts", adoptedFacts);
        observation.put("originalChildMessageInInputTranscript", true);
        observation.put("originalChildMessageInSelectedStep", true);
        observation.put("inputStepPresent", inputStepPresent);
        observation.put("inputStepDigest", inputStepDigest);
        observation.put("selectedStepDigest", selectedStepDigest);
        observation.put("publicStepMatchesSelectedStep", true);
        observation.put("nativeCheckpointUnchanged", checkpointUnchanged);
        observation.put("nativeCheckpointBytes", checkpointBeforeStop.length);
        observation.put("selectionPublishedWithoutStepConsumption", true);
        System.out.println("OBSERVATION " + JSON.writeValueAsString(observation));
    }

    private static void migrate(DataSource source) {
        Flyway.configure().dataSource(source).locations("classpath:db/compileflow-durable/postgres/migration").load().migrate();
        for (var migration : List.of(Map.entry("cfa_evidence_schema_history", "classpath:db/longo/durable"),
                Map.entry("cfa_session_schema_history", "classpath:db/longo/session"))) {
            Flyway.configure().dataSource(source).table(migration.getKey()).baselineOnMigrate(true).baselineVersion("0")
                    .locations(migration.getValue()).load().migrate();
        }
    }

    private static final class Fixture implements AutoCloseable {
        final DataSource database;
        final ProcessRuntimeMode mode;
        final String domain = "collect-" + UUID.randomUUID(), namespace = "material-" + UUID.randomUUID();
        final ScopeContext scope = new ScopeContext("collect-probe", "fixture-tenant", "fixture-app");
        final ChildCollectProbeFactory.Controls controls = new ChildCollectProbeFactory.Controls();
        final List<ManagedReadApplications.Opened> opened = new ArrayList<>();
        final AdoptionCommitBarrier barrier;
        final PostgresDurableAgentApplication application;
        final SessionContractSettings settings;
        final ChildTargetRef childTarget;
        SessionRef session;
        TurnRef turn;
        CommandRef work;
        String run;

        Fixture(DataSource database, ProcessRuntimeMode mode) throws Exception {
            this.database = database; this.mode = mode; this.barrier = new AdoptionCommitBarrier(database);
            var factory = new ChildCollectProbeFactory(controls);
            var parent = ManagedReadApplications.prepareChildren(factory, ChildCollectProbeFactory.definition("parent"));
            var target = ManagedReadApplications.prepare(factory, ChildCollectProbeFactory.definition("target"));
            ManagedReadApplicationFactory.Credentials credentials = reference -> "fixture-no-external-secret";
            opened.add(ManagedReadApplications.open(parent, factory, credentials, scope));
            opened.add(ManagedReadApplications.open(target, factory, credentials, scope));
            EffectiveProfile targetProfile = EffectiveProfile.withTurnPublication(EffectiveProfile.withSessionUpdates(profile(domain), 4));
            EffectiveProfile parentProfile = EffectiveProfile.withManagedChildSessions(targetProfile, 2, 4);
            var creation = CreateSessionRequest.of(Optional.of(target.releaseRef()), Optional.empty(), Optional.empty());
            var registration = new PostgresChildTargetRegistration("child", targetProfile, OWNER_AUTHORITY, creation, RunLimits.defaults());
            var assembly = RegisteredManagedExecutionHost.createWithChildren(
                    opened.stream().map(ManagedReadApplications.Opened::publication).toList(), List.of(registration),
                    (actor, owner, action) -> ACTOR.equals(actor) && OWNER.equals(owner));
            var key = new MaterialEnvelope.KeyMaterial("fixture-material", "k1", new SecretKeySpec(TEST_KEY, "AES"));
            var protection = new MaterialProtection(new MaterialEnvelope.StorageIdentity(namespace, scope), key, MaterialEnvelope.KeyRing.of(key));
            var grants = new HashSet<EffectDisclosure.OwnerReadGrant>();
            opened.forEach(value -> grants.addAll(value.ownerReadGrants()));
            settings = new SessionContractSettings(parentProfile, parent.releaseRef(), namespace, 2, 32, 32, assembly.catalog(),
                    (actor, owner, action) -> ACTOR.equals(actor) && OWNER.equals(owner),
                    InteractionAuthorization.DENY, InteractionMaterialResolver.UNAVAILABLE, Optional.of(protection),
                    EffectDisclosure.ownerAuthorizedReads(grants), assembly.runtime());
            String artifact = OrderedRuntimeArtifacts.capture().artifact(ManagedServiceMain.class).content().digest().substring(7);
            application = new PostgresDurableAgentApplication(barrier.source(), domain, TEST_KEY, assembly.catalog(), artifact,
                    new PostgresDurableAgentApplication.Settings(100, 32, 8, Duration.ofMillis(20)),
                    builder -> builder.runtimeMode(mode).stopPolicy(ProcessStopPolicy.waitConfirmed())
                            .worker(new DurableProcessEngineConfig.Worker(true, "worker-" + UUID.randomUUID(),
                                    Duration.ofSeconds(3), Duration.ofMillis(20), Duration.ofMillis(100), 10000, 32, 2, 8, 2)),
                    settings, assembly.runtime());
            childTarget = registration.resolve(application).ref();
            application.start();
        }

        void startOriginal() throws Exception {
            var authority = application.sessionAuthority();
            String creationScope = authority.creationScope(OWNER_AUTHORITY).scope();
            var created = authority.command(OWNER_AUTHORITY, "create-" + UUID.randomUUID(), raw(Map.of()),
                    new CommandReadContext.Create(creationScope, ACTOR, Optional.empty()));
            session = ((CommandReceipt.SessionCreated) created.result()).sessionRef();
            var submitted = authority.command(OWNER_AUTHORITY, "submit-" + UUID.randomUUID(),
                    raw(Map.of("input", Map.of("content", List.of(Map.of("type", "text", "text", "ORIGINAL_PARENT"))),
                            "deadline", WireScalars.microInstant(databaseNow().plusSeconds(300).truncatedTo(ChronoUnit.MILLIS)))),
                    new CommandReadContext.Submit(session, ACTOR, Optional.empty()));
            turn = ((CommandReceipt.TurnAccepted) submitted.result()).turnRef();
            run = controls.parentEntered.get(30, TimeUnit.SECONDS);
            Instant deadline = databaseNow().plusSeconds(8).truncatedTo(ChronoUnit.MILLIS);
            var request = new ChildSubmitRequest(new ChildDestination.NewSession(childTarget),
                    SubmitRequest.of(List.of(MessageContent.text("ORIGINAL_CHILD")), Optional.empty(), Optional.empty(),
                            OptionalLong.empty(), Optional.of(deadline)));
            var intent = new CommandIntentInput.SubmitChild(turn, ACTOR, request, Optional.empty());
            var accepted = authority.command(OWNER_AUTHORITY, "child-" + UUID.randomUUID(),
                    StrictJsonReader.read(CommandIntentCodec.encodeRequest(intent).bytes(), 1_048_576),
                    new CommandReadContext.SubmitChild(turn, ACTOR, Optional.empty()));
            work = accepted.commandRef();
            require(((CommandReceipt.ChildWorkAccepted) accepted.result()).goalRevision() == 1, "Original goal changed");
            controls.childEntered.get(20, TimeUnit.SECONDS);
        }

        void prepareCollect() throws Exception {
            controls.collect(work, 1);
            String receiptSql = "SELECT result_digest FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND operation='child-collect-prepare'";
            await(() -> !rows(receiptSql, namespace, run).isEmpty(), "original collect preparation");
            var prepared = document(only(receiptSql, namespace, run).text("result_digest"), CollectChoice.class).prepared();
            require(prepared != null && prepared.runId().equals(run), "Original collect preparation missing");
            await(() -> !rows("SELECT event_id FROM cfa_durable_inbox WHERE tenant=? AND child_run_id=? AND child_wait_kind='COLLECT'",
                    namespace, UUID.fromString(run)).isEmpty(), "actual native collect Wait notification");
            require(databaseNow().isBefore(prepared.deadline()), "Fixture setup exhausted original work deadline");
        }

        PostgresSessionAuthority.Row workRow() {
            return only("SELECT * FROM cfa_durable_child_work WHERE scope_id=? AND work_command_id=?", domain, work.commandId());
        }
        ChildWorkResponse publicWork() { return application.sessionAuthority().childWork(OWNER_AUTHORITY, session, work); }
        <T> T document(String ref, Class<T> type) {
            try (var connection = database.getConnection()) {
                connection.setAutoCommit(false);
                try {
                    T value = new EvidenceDocuments(new PostgresContextEvidence(connection, settings, session.scope(), "TURN", turn.turnId())).read(ref, type);
                    connection.commit(); return value;
                } catch (RuntimeException failure) { connection.rollback(); throw failure; }
            } catch (SQLException failure) { throw new IllegalStateException("Original evidence read failed", failure); }
        }
        List<PostgresSessionAuthority.Row> rows(String sql, Object... args) {
            try (var connection = database.getConnection()) { return PostgresChildController.rows(connection, sql, args); }
            catch (SQLException failure) { throw new IllegalStateException("Probe SQL read failed", failure); }
        }
        PostgresSessionAuthority.Row only(String sql, Object... args) {
            var found = rows(sql, args); require(found.size() == 1, "Expected one exact original SQL row"); return found.get(0);
        }
        Instant databaseNow() { return only("SELECT clock_timestamp() AS observed_at").instant("observed_at"); }
        @Override public void close() throws Exception {
            barrier.released.countDown(); controls.release(); application.close();
            for (int i = opened.size() - 1; i >= 0; i--) opened.get(i).close();
        }
    }

    @SuppressWarnings("unchecked")
    private static EffectiveProfile profile(String domain) throws Exception {
        Map<String, Object> value;
        try (var input = ManagedReadApplications.class.getResourceAsStream("/managed-read/read-profile.value.json")) {
            require(input != null, "Production preview template absent");
            value = JSON.readValue(input.readAllBytes(), Map.class);
        }
        var declaration = InternalMaterialCodec.encode(Map.of("schema", "example.collect-probe-profile/1",
                "productionQualification", "NOT_EVALUATED", "executionScope", domain,
                "template", InternalMaterialCodec.encode(value, 65536).digest()), 65536);
        var execution = (Map<String, Object>) value.get("execution");
        execution.put("transactionDomainRef", domain); execution.put("qualificationRef", declaration.digest());
        var canonical = InternalMaterialCodec.encode(value, 65536);
        return ProfileReaderV1.readEffective(InternalMaterialCodec.encode(
                Map.of("value", value, "digest", canonical.digest()), 65536).bytes(), 65536);
    }

    /** Pauses after the real database commit, before it returns to the selecting Effect handler. */
    private static final class AdoptionCommitBarrier {
        final AtomicBoolean armed = new AtomicBoolean();
        final CountDownLatch committed = new CountDownLatch(1), released = new CountDownLatch(1);
        final DataSource proxy;
        AdoptionCommitBarrier(DataSource database) {
            proxy = (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] { DataSource.class },
                    (ignored, method, args) -> {
                        Object result = invoke(database, method, args);
                        return result instanceof Connection connection ? connection(connection) : result;
                    });
        }
        DataSource source() { return proxy; }
        Connection connection(Connection delegate) {
            var adopted = new AtomicBoolean();
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class },
                    (ignored, method, args) -> {
                        Object result = invoke(delegate, method, args);
                        if (method.getName().equals("commit") && adopted.getAndSet(false) && armed.get()) {
                            committed.countDown();
                            if (!released.await(30, TimeUnit.SECONDS)) throw new SQLException("Adoption barrier expired");
                        }
                        if (method.getName().equals("rollback")) adopted.set(false);
                        if (method.getName().equals("prepareStatement") && result instanceof PreparedStatement statement)
                            return statement(statement, args[0].toString(), adopted);
                        return result;
                    });
        }
        PreparedStatement statement(PreparedStatement delegate, String sql, AtomicBoolean adopted) {
            return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] { PreparedStatement.class },
                    (ignored, method, args) -> {
                        Object result = invoke(delegate, method, args);
                        if (method.getName().equals("executeUpdate") && sql.startsWith("UPDATE cfa_durable_child_work SET adoption_ref=")
                                && result instanceof Integer count && count == 1) adopted.set(true);
                        return result;
                    });
        }
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try { return method.invoke(target, args); }
        catch (InvocationTargetException failure) { throw failure.getCause(); }
    }
    private static String bareDigest(String value) {
        return value.startsWith("sha256:") ? value.substring(7) : value;
    }
    private static RawJsonDocument raw(Map<String, ?> value) {
        return StrictJsonReader.read(InternalMaterialCodec.encode(value, 1_048_576).bytes(), 1_048_576);
    }
    private static void await(BooleanSupplier condition, String description) throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(35).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= end) throw new AssertionError("Timed out: " + description);
            Thread.sleep(20);
        }
    }
    private static void require(boolean condition, String description) { if (!condition) throw new AssertionError(description); }
}
