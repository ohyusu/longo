package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority.CollectChoice;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.harness.step.SourceMessageDigests;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.durable.session.EffectDisclosure;
import io.github.ohyusu.longo.durable.session.InteractionAuthorization;
import io.github.ohyusu.longo.durable.session.InteractionMaterialResolver;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import tools.jackson.databind.json.JsonMapper;

/** Isolated JAR consumer verifying child provenance in legitimately settled history without a selected successor Step. */
public final class ChildHistorySourceProbe {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final IntentActor ACTOR = new IntentActor("collect-probe", "owner", ActorKind.SERVICE);
    private static final String OWNER = InternalMaterialCodec.encode(Map.of("owner", "collect-probe"), 1024).digest();
    private static final String CHILD_OWNER = InternalMaterialCodec.encode(Map.of("owner", "child-history-source"), 1024).digest();
    private static final TrustedOwner OWNER_AUTHORITY = new TrustedOwner(ACTOR, OWNER, action -> true);
    private static final byte[] TEST_KEY = new byte[32]; // Isolated fixture material, never deployment credentials.

    public static void main(String[] args) throws Exception {
        require(args.length <= 2, "Usage: ChildHistorySourceProbe [runtime-mode [observe|require-denial]]");
        ProcessRuntimeMode mode = args.length == 0 ? ProcessRuntimeMode.INTERPRETED : ProcessRuntimeMode.valueOf(args[0]);
        boolean requireDenial = args.length == 2 && args[1].equals("require-denial");
        require(args.length < 2 || requireDenial || args[1].equals("observe"), "Unknown assertion mode");
        String url = System.getenv("LONGO_DURABLE_TEST_URL");
        require(url != null && url.startsWith("jdbc:postgresql://127.0.0.1:"), "Explicit isolated loopback PostgreSQL URL required");
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(System.getenv().getOrDefault("LONGO_DURABLE_TEST_USER", "postgres"));
        config.setPassword(System.getenv().getOrDefault("LONGO_DURABLE_TEST_PASSWORD", ""));
        config.setMaximumPoolSize(20); config.setMinimumIdle(0); config.setConnectionTimeout(5000);
        config.setPoolName("child-history-source-probe");
        try (var database = new HikariDataSource(config)) {
            migrate(database);
            try (var fixture = new Fixture(database, mode)) {
                observeHistorySource(fixture, requireDenial);
                System.out.println("PASS child-history-source " + mode + " originalRun=" + fixture.run);
            }
        }
    }

    private static void observeHistorySource(Fixture f, boolean requireDenial) throws Exception {
        f.startOriginal();
        f.prepareCollect();
        f.barrier.arm(f.run); // Initial materialization and the real collect Wait already exist.
        f.controls.deliverChild();
        require(f.barrier.reached.await(30, TimeUnit.SECONDS), "Next materialize selection query not reached");
        String materializeEffect = f.barrier.effectId;
        require(materializeEffect != null, "Exact blocked materialize occurrence missing");
        require(f.rows("SELECT 1 FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND effect_id=? AND operation='materialize:result'",
                f.namespace, f.run, materializeEffect).isEmpty(), "Next Step was already selected");
        var observation = f.only("SELECT request_digest,result_digest FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND effect_id=? AND operation='materialize'",
                f.namespace, f.run, materializeEffect);
        var input = f.document(observation.text("request_digest"), DurableAgentFrame.class);
        require(input.currentStep().isEmpty(), "Committed child TOOL input unexpectedly retains a selected Step");
        var inputMessages = AgentObservationCodec.decodeMessages(input.agentState().get("messages"));
        var matches = inputMessages.stream().filter(message -> message.role() == io.github.ohyusu.longo.api.message.MessageRole.TOOL
                && message.inResponseTo().map(id -> id.value().equals("original-collect")).orElse(false)).toList();
        require(matches.size() == 1, "Input lacks one exact original child TOOL message");
        var childMessage = matches.get(0);
        require(JSON.writeValueAsString(AgentObservationCodec.encodeMessage(childMessage)).contains("ORIGINAL_CHILD_DELIVERY"),
                "Tool message is not the real successful child delivery");
        var accept = f.only("SELECT effect_id,result_digest FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND operation='child-collect-accept'",
                f.namespace, f.run);
        var nativeAccept = f.only("SELECT status,consumed_at FROM cf_durable_effect WHERE run_id=? AND effect_id=?",
                UUID.fromString(f.run), UUID.fromString(accept.text("effect_id")));
        require("COMPLETED".equals(nativeAccept.text("status")) && nativeAccept.value("consumed_at") != null,
                "Native child collect acceptance has not entered a committed checkpoint");
        require(f.workRow().text("adoption_ref") == null && f.publicWork().adoption().isEmpty(),
                "Child Step selection already exists");
        boolean activeHistoryRefused = false;
        try {
            f.application.sessionAuthority().history(OWNER_AUTHORITY, f.session, 256);
        } catch (DurableAgentProtocolException unavailable) {
            require(unavailable.getMessage().contains("no complete reusable publication"),
                    "Active history failed at an unrelated boundary");
            activeHistoryRefused = true;
        }
        require(activeHistoryRefused, "Incomplete active Run unexpectedly became reusable history");
        f.application.sessionAuthority().command(OWNER_AUTHORITY, "cancel-" + UUID.randomUUID(), raw(Map.of()),
                new CommandReadContext.Cancel(f.turn, ACTOR, Optional.empty()));
        require(f.only("SELECT first_cancel_command_id FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=?",
                f.domain, f.session.sessionId(), f.turn.turnId()).text("first_cancel_command_id") != null,
                "Original Session cancellation was not accepted");
        f.barrier.released.countDown();
        var nativeStore = new PostgresDurableStore(f.database);
        await(() -> nativeStore.findRun(new ProcessRunId(f.run)).orElseThrow().status().name().equals("CANCELLED"),
                "original CF cancellation terminal");
        await(() -> !f.rows("SELECT 1 FROM cfa_durable_admission WHERE scope_id=? AND run_id=? AND settled_final_seq IS NOT NULL",
                f.domain, UUID.fromString(f.run)).isEmpty(), "original complete reusable settlement");
        var history = f.application.sessionAuthority().history(OWNER_AUTHORITY, f.session, 256);
        require(history.messages().contains(childMessage), "Settled history lost the accepted original child TOOL");
        require(f.workRow().text("adoption_ref") == null, "Cancellation created a child Step selection");
        require(history.messages().stream().filter(message -> message.id().equals(childMessage.id())).count() == 1,
                "Published child message is not unique");
        require(f.controls.parentCalls.get() == 1, "Successor provider already dispatched");
        long historyHead = history.snapshotHead();
        require(historyHead > 0, "No published prefix");

        var link = f.only("SELECT child_command_scope,child_session_id FROM cfa_durable_child_link WHERE scope_id=? AND link_command_id=?",
                f.domain, f.workRow().text("link_command_id"));
        var childSession = SessionRef.of(link.text("child_command_scope"), link.text("child_session_id"));
        require(!f.childRuntimeTarget.authority.history(f.childOwner, childSession, 256).messages().isEmpty(),
                "Positive child READ control failed");
        int readsBeforePositive = f.childReadChecks.get();
        var allowed = f.fork(historyHead, "allowed");
        require(f.application.sessionAuthority().history(OWNER_AUTHORITY, allowed.sessionRef(), 256).messages().equals(history.messages()),
                "Positive Fork changed the exact published prefix");
        int positiveForkChildReadChecks = f.childReadChecks.get() - readsBeforePositive;

        var reused = f.application.sessionAuthority().command(OWNER_AUTHORITY, "reuse-" + UUID.randomUUID(),
                raw(Map.of("input", Map.of("content", List.of(Map.of("type", "text", "text", "CONTINUE_FORK"))),
                        "deadline", WireScalars.microInstant(f.databaseNow().plusSeconds(120).truncatedTo(ChronoUnit.MILLIS)))),
                new CommandReadContext.Submit(allowed.sessionRef(), ACTOR, Optional.empty()));
        TurnRef reusedTurn = ((CommandReceipt.TurnAccepted) reused.result()).turnRef();
        require(f.controls.forkMessages.get(30, TimeUnit.SECONDS).contains(childMessage),
                "New Fork Run did not receive the exact inherited child TOOL message");
        await(() -> !f.rows("SELECT 1 FROM cfa_durable_admission WHERE scope_id=? AND session_id=? AND settled_final_seq IS NOT NULL",
                f.domain, allowed.sessionRef().sessionId()).isEmpty(), "Fork Run complete publication");
        String reusedRun = f.only("SELECT run_id FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=?",
                f.domain, allowed.sessionRef().sessionId(), reusedTurn.turnId()).text("run_id");
        require(!reusedRun.equals(f.run), "Fork reused the original native Run identity");
        require(f.application.sessionAuthority().history(OWNER_AUTHORITY, allowed.sessionRef(), 256).messages().stream()
                .anyMatch(message -> message.id().value().equals("fork-answer")), "Fork answer was not accepted");
        require(f.controls.forkCalls.get() == 1 && f.workRow().text("adoption_ref") == null,
                "New Run rewrote adoption of the original foreign work");


        f.childReadable.set(false);
        String childReadControl;
        try {
            f.childRuntimeTarget.authority.history(f.childOwner, childSession, 256);
            throw new AssertionError("Revoked child READ was still permitted");
        } catch (SessionAuthorityException denied) {
            childReadControl = denied.reason().name();
            require("UNAUTHORIZED".equals(childReadControl), "Wrong child READ control failure: " + childReadControl);
        }
        OWNER_AUTHORITY.require(TrustedOwner.Action.READ);
        require(f.application.sessionAuthority().history(OWNER_AUTHORITY, f.session, 256).messages().equals(history.messages()),
                "Parent history changed or its general READ was denied");
        int deniedBeforeFork = f.childReadDenials.get();
        String deniedReason = "", deniedType = "", revokedForkSession = "";
        boolean revokedForkAllowed = false;
        try {
            var forked = f.fork(historyHead, "revoked");
            revokedForkAllowed = true;
            revokedForkSession = forked.sessionRef().sessionId();
        } catch (SessionAuthorityException denied) {
            deniedReason = denied.reason().name(); deniedType = denied.getClass().getName();
        } catch (io.github.ohyusu.longo.durable.runtime.DurableAgentManagedRuntime.ExecutionRefused denied) {
            deniedReason = denied.reasonCode(); deniedType = denied.getClass().getName();
        }
        int childDenialsDuringFork = f.childReadDenials.get() - deniedBeforeFork;
        boolean sourceDenial = !revokedForkAllowed && childDenialsDuringFork > 0
                && Set.of("UNAUTHORIZED", "child.source-unavailable").contains(deniedReason);
        require(f.controls.parentCalls.get() == 1, "Successor provider dispatched after original cancellation");
        require(f.workRow().text("adoption_ref") == null, "Original work gained a successor Step selection");
        var completedSelection = f.rows("SELECT adoption_ref FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND effect_id=? AND operation='materialize:result'",
                f.namespace, f.run, materializeEffect);
        for (var selected : completedSelection) {
            require(!f.document(selected.text("adoption_ref"), PostgresContextAdoptions.ResultProof.class).allowed(),
                    "Cancelled materialization selected an allowed successor Step");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("scenario", "child-history-source");
        result.put("mode", f.mode.name());
        result.put("runId", f.run);
        result.put("historyHead", historyHead);
        result.put("activeHistoryRefusedUntilCompletePublication", activeHistoryRefused);
        result.put("sourceRunTerminal", "CANCELLED");
        result.put("sourceRunSettled", true);
        result.put("childCancelEvidencePresent", f.workRow().text("cancel_evidence_ref") != null);
        result.put("childClosurePresent", f.workRow().text("closure_ref") != null);
        result.put("childSettlementPresent", f.workRow().text("settlement_ref") != null);
        result.put("materializeResultReceiptPresent", !completedSelection.isEmpty());
        result.put("childMessageId", childMessage.id().value());
        result.put("childMessageDigest", SourceMessageDigests.messageDigest(childMessage));
        result.put("childToolInCommittedInputAndPublicHistory", true);
        result.put("nativeCollectAcceptConsumed", true);
        result.put("nextMaterializeEffectId", materializeEffect);
        result.put("nextMaterializeSelected", false);
        result.put("publicStepAdoption", false);
        result.put("positiveForkSession", allowed.sessionRef().sessionId());
        result.put("positiveForkChildReadChecks", positiveForkChildReadChecks);
        result.put("forkReuseRunId", reusedRun);
        result.put("forkReusedExactChildMessage", true);
        result.put("forkReuseProviderCalls", f.controls.forkCalls.get());
        result.put("foreignWorkAdoptionAbsent", f.workRow().text("adoption_ref") == null);
        result.put("childReadControlReason", childReadControl);
        result.put("parentReadStillAllowed", true);
        result.put("revokedForkAllowed", revokedForkAllowed);
        result.put("revokedForkSession", revokedForkSession);
        result.put("revokedForkFailureType", deniedType);
        result.put("revokedForkFailureReason", deniedReason);
        result.put("childReadDenialsDuringFork", childDenialsDuringFork);
        result.put("sourceRevocationEnforced", sourceDenial);
        result.put("parentProviderCalls", f.controls.parentCalls.get());
        System.out.println("OBSERVATION " + JSON.writeValueAsString(result));
        if (requireDenial) require(sourceDenial, "Fork did not reject the revoked original child source");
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
        final ChildHistorySourceProbeFactory.Controls controls = new ChildHistorySourceProbeFactory.Controls();
        final List<ManagedReadApplications.Opened> opened = new ArrayList<>();
        final MaterializeSelectionBarrier barrier;
        final PostgresDurableAgentApplication application;
        final SessionContractSettings settings;
        final ChildTargetRef childTarget;
        final PostgresChildTarget childRuntimeTarget;
        final AtomicBoolean childReadable = new AtomicBoolean(true);
        final AtomicInteger childReadChecks = new AtomicInteger(), childReadDenials = new AtomicInteger();
        final TrustedOwner childOwner = new TrustedOwner(ACTOR, CHILD_OWNER, action -> {
            if (action != TrustedOwner.Action.READ) return true;
            childReadChecks.incrementAndGet();
            if (!childReadable.get()) { childReadDenials.incrementAndGet(); return false; }
            return true;
        });
        String creationScope, parentRelease;
        SessionRef session;
        TurnRef turn;
        CommandRef work;
        String run;

        Fixture(DataSource database, ProcessRuntimeMode mode) throws Exception {
            this.database = database; this.mode = mode; this.barrier = new MaterializeSelectionBarrier(database);
            var factory = new ChildHistorySourceProbeFactory(controls);
            var parent = ManagedReadApplications.prepareChildren(factory, ChildHistorySourceProbeFactory.definition("parent"));
            var target = ManagedReadApplications.prepare(factory, ChildHistorySourceProbeFactory.definition("target"));
            ManagedReadApplicationFactory.Credentials credentials = reference -> "fixture-no-external-secret";
            opened.add(ManagedReadApplications.open(parent, factory, credentials, scope));
            opened.add(ManagedReadApplications.open(target, factory, credentials, scope));
            EffectiveProfile targetProfile = EffectiveProfile.withTurnPublication(EffectiveProfile.withSessionUpdates(profile(domain), 4));
            EffectiveProfile parentProfile = EffectiveProfile.withSessionForks(
                    EffectiveProfile.withManagedChildSessions(targetProfile, 2, 4), EffectiveProfile.ForkLimits.standard());
            var creation = CreateSessionRequest.of(Optional.of(target.releaseRef()), Optional.empty(), Optional.empty());
            var registration = new PostgresChildTargetRegistration("child", targetProfile, childOwner, creation, RunLimits.defaults());
            var assembly = RegisteredManagedExecutionHost.createWithChildren(
                    opened.stream().map(ManagedReadApplications.Opened::publication).toList(), List.of(registration),
                    (actor, owner, action) -> ACTOR.equals(actor) && (OWNER.equals(owner) || CHILD_OWNER.equals(owner)));
            var key = new MaterialEnvelope.KeyMaterial("fixture-material", "k1", new SecretKeySpec(TEST_KEY, "AES"));
            var protection = new MaterialProtection(new MaterialEnvelope.StorageIdentity(namespace, scope), key, MaterialEnvelope.KeyRing.of(key));
            var grants = new HashSet<EffectDisclosure.OwnerReadGrant>();
            opened.forEach(value -> grants.addAll(value.ownerReadGrants()));
            settings = new SessionContractSettings(parentProfile, parent.releaseRef(), namespace, 2, 32, 32, assembly.catalog(),
                    (actor, owner, action) -> ACTOR.equals(actor) && (OWNER.equals(owner) || CHILD_OWNER.equals(owner)),
                    InteractionAuthorization.DENY, InteractionMaterialResolver.UNAVAILABLE, Optional.of(protection),
                    EffectDisclosure.ownerAuthorizedReads(grants), assembly.runtime());
            String artifact = OrderedRuntimeArtifacts.capture().artifact(ManagedServiceMain.class).content().digest().substring(7);
            application = new PostgresDurableAgentApplication(barrier.source(), domain, TEST_KEY, assembly.catalog(), artifact,
                    new PostgresDurableAgentApplication.Settings(100, 32, 8, Duration.ofMillis(20)),
                    builder -> builder.runtimeMode(mode).stopPolicy(ProcessStopPolicy.waitConfirmed())
                            .worker(new DurableProcessEngineConfig.Worker(true, "worker-" + UUID.randomUUID(),
                                    Duration.ofSeconds(3), Duration.ofMillis(20), Duration.ofMillis(100), 10000, 32, 2, 8, 2)),
                    settings, assembly.runtime());
            parentRelease = parent.releaseRef();
            childRuntimeTarget = registration.resolve(application);
            childTarget = childRuntimeTarget.ref();
            application.start();
        }

        void startOriginal() throws Exception {
            var authority = application.sessionAuthority();
            creationScope = authority.creationScope(OWNER_AUTHORITY).scope();
            var created = authority.command(OWNER_AUTHORITY, "create-" + UUID.randomUUID(), raw(Map.of()),
                    new CommandReadContext.Create(creationScope, ACTOR, Optional.empty()));
            session = ((CommandReceipt.SessionCreated) created.result()).sessionRef();
            var submitted = authority.command(OWNER_AUTHORITY, "submit-" + UUID.randomUUID(),
                    raw(Map.of("input", Map.of("content", List.of(Map.of("type", "text", "text", "ORIGINAL_PARENT"))),
                            "deadline", WireScalars.microInstant(databaseNow().plusSeconds(300).truncatedTo(ChronoUnit.MILLIS)))),
                    new CommandReadContext.Submit(session, ACTOR, Optional.empty()));
            turn = ((CommandReceipt.TurnAccepted) submitted.result()).turnRef();
            run = controls.parentEntered.get(30, TimeUnit.SECONDS);
            Instant deadline = databaseNow().plusSeconds(60).truncatedTo(ChronoUnit.MILLIS);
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

        CommandReceipt.SessionForked fork(long head, String label) {
            var request = new ForkSessionRequest(session, new ForkSessionRequest.Prefix(head),
                    CreateSessionRequest.of(Optional.of(parentRelease), Optional.empty(), Optional.empty()));
            var intent = new CommandIntentInput.ForkSession(creationScope, ACTOR, request, Optional.empty());
            var receipt = application.sessionAuthority().command(OWNER_AUTHORITY, "fork-" + label + "-" + UUID.randomUUID(),
                    StrictJsonReader.read(CommandIntentCodec.encodeRequest(intent).bytes(), 1_048_576),
                    new CommandReadContext.Fork(creationScope, ACTOR, Optional.empty()));
            require(receipt.kind() == CommandReceipt.Kind.FORK_SESSION, "Wrong Fork receipt kind");
            return (CommandReceipt.SessionForked) receipt.result();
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
            if (run != null) new PostgresDurableStore(database).requestCancel(new DurableStore.CancelCommand(new ProcessRunId(run)));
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

    /** Pauses before the first selected-result read, before source/Session row locks are acquired. */
    private static final class MaterializeSelectionBarrier {
        final AtomicBoolean armed = new AtomicBoolean();
        final CountDownLatch reached = new CountDownLatch(1), released = new CountDownLatch(1);
        final DataSource proxy;
        volatile String parentRun, effectId;
        MaterializeSelectionBarrier(DataSource database) {
            proxy = (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] { DataSource.class },
                    (ignored, method, args) -> {
                        Object result = invoke(database, method, args);
                        return result instanceof Connection connection ? connection(connection) : result;
                    });
        }
        void arm(String run) { parentRun = run; armed.set(true); }
        DataSource source() { return proxy; }
        Connection connection(Connection delegate) {
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class },
                    (ignored, method, args) -> {
                        Object result = invoke(delegate, method, args);
                        if (method.getName().equals("prepareStatement") && result instanceof PreparedStatement statement)
                            return statement(statement, args[0].toString());
                        return result;
                    });
        }
        PreparedStatement statement(PreparedStatement delegate, String sql) {
            var parameters = new HashMap<Integer, Object>();
            return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] { PreparedStatement.class },
                    (ignored, method, args) -> {
                        if (method.getName().equals("setString")) parameters.put((Integer) args[0], args[1]);
                        if (method.getName().equals("executeQuery")
                                && sql.startsWith("SELECT request_digest,result_digest,adoption_ref FROM cfa_durable_receipt ")
                                && Objects.equals(parentRun, parameters.get(2))
                                && "materialize:result".equals(parameters.get(4)) && armed.compareAndSet(true, false)) {
                            effectId = (String) parameters.get(3);
                            reached.countDown();
                            if (!released.await(90, TimeUnit.SECONDS)) throw new SQLException("Materialize selection barrier expired");
                        }
                        return invoke(delegate, method, args);
                    });
        }
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try { return method.invoke(target, args); }
        catch (InvocationTargetException failure) { throw failure.getCause(); }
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
