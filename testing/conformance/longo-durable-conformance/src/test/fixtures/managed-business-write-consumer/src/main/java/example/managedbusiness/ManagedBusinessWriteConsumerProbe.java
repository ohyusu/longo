package example.managedbusiness;

import static example.managedbusiness.ManagedBusinessWriteConsumerFactory.require;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.durable.business.PostgresBusinessReceipts;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.material.Blob;
import io.github.ohyusu.longo.durable.postgres.*;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.protocol.decode.CommandReadContext;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.protocol.json.RawJsonDocument;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.service.*;
import io.github.ohyusu.longo.service.application.ManagedApplications;
import io.github.ohyusu.longo.service.application.ManagedApplicationAccess;
import io.github.ohyusu.longo.http.SessionPrincipal;
import io.github.ohyusu.longo.service.application.release.OrderedRuntimeArtifacts;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.run.ProcessRunStatus;
import com.alibaba.compileflow.durable.api.run.ProcessStopPolicy;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Real PostgreSQL, actual JAR publication, public author and registered Host assembly.
 * The fixture issues explicitly INTEGRATION_TEST_ONLY runtime qualification.
 * It does not qualify a production deployment or claim the convenience launch() path supports WRITE.
 */
public final class ManagedBusinessWriteConsumerProbe {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final ScopeContext SCOPE = new ScopeContext("probe-source", "probe-tenant", "probe-app");
    private static final IntentActor INITIATOR = new IntentActor("probe-identity", "initiator", ActorKind.SERVICE);
    private static final IntentActor APPROVER = new IntentActor("probe-identity", "approver", ActorKind.SERVICE);
    private static final String OWNER_REF = InternalMaterialCodec.encode(Map.of("owner", "business-consumer"), 1024).digest();
    private static final TrustedOwner OWNER = new TrustedOwner(INITIATOR, OWNER_REF, action -> true);
    private static final TrustedInteractionActor APPROVAL_AUTHORITY = new TrustedInteractionActor(APPROVER, action -> true);
    private static final ActorRef REVIEWER = new ActorRef("fixture-qualification", "test-registrar", ActorRef.Kind.SERVICE);
    private static final byte[] TEST_KEY = new byte[32]; // Isolated test material, never a deployment credential.

    public static void main(String[] arguments) throws Exception {
        require(arguments.length == 2, "Expected runtime mode and owned work directory");
        ProcessRuntimeMode mode = ProcessRuntimeMode.valueOf(arguments[0]);
        Path work = Path.of(arguments[1]).toAbsolutePath();
        Files.createDirectories(work);
        String url = System.getenv("LONGO_DURABLE_TEST_URL");
        require(url != null && url.startsWith("jdbc:postgresql://127.0.0.1:"),
                "An explicitly owned loopback PostgreSQL database is required");
        HikariConfig configuration = new HikariConfig();
        configuration.setJdbcUrl(url);
        configuration.setUsername(System.getenv().getOrDefault("LONGO_DURABLE_TEST_USER", "postgres"));
        configuration.setPassword(System.getenv().getOrDefault("LONGO_DURABLE_TEST_PASSWORD", ""));
        configuration.setMaximumPoolSize(20); configuration.setMinimumIdle(0); configuration.setConnectionTimeout(5000);
        configuration.setPoolName("managed-business-consumer");
        try (var database = new HikariDataSource(configuration)) {
            migrate(database);
            Environment environment = new Environment(work, database);
            approvalAndCrossRequestIdempotency(environment, database, mode);
            committedReceiptRecoversWithOriginalVersion(environment, database, mode);
            cancellationPreventsLateApprovalDispatch(environment, database, mode);
            revokedNewWritePermissionPreventsDispatch(environment, database, mode);
        }
        System.out.println("PASS managed-business-consumer " + mode + " scenarios=4 qualification=INTEGRATION_TEST_ONLY");
    }

    private static void approvalAndCrossRequestIdempotency(Environment environment, DataSource database,
            ProcessRuntimeMode mode) throws Exception {
        try (Fixture fixture = new Fixture(environment, database, mode)) {
            Turn first = fixture.submit("same-business-key");
            Interaction firstApproval = fixture.awaitApproval(first);
            require(fixture.controls.executes.get() == 0 && count(database, "same-business-key") == 0,
                    "A WRITE ran before original native approval");
            String material = new String(fixture.application.sessionAuthority().interactionMaterial(
                    APPROVAL_AUTHORITY, first.session().scope(), firstApproval.viewRef()).bytes(), StandardCharsets.UTF_8);
            require(material.contains("same-business-key") && material.contains("120"), "Original final proposal was not disclosed");

            try {
                fixture.approve(firstApproval, "sha256:" + "0".repeat(64));
                throw new AssertionError("Approval accepted a different prepared operation");
            } catch (SessionAuthorityException rejected) {
                require(fixture.controls.executes.get() == 0, "Rejected approval dispatched the WRITE");
            }
            fixture.approve(firstApproval, firstApproval.preparedRef());
            fixture.awaitFinished(first);
            var firstNative = fixture.controls.verifiedDispatch.get();

            Turn second = fixture.submit("same-business-key");
            Interaction secondApproval = fixture.awaitApproval(second);
            require(!first.run().equals(second.run()) && !first.session().equals(second.session()),
                    "Idempotency scenario reused the same Session/Run");
            fixture.approve(secondApproval, secondApproval.preparedRef());
            fixture.awaitFinished(second);
            var secondNative = fixture.controls.verifiedDispatch.get();
            require(firstNative.prepared().operation().equals(secondNative.prepared().operation()),
                    "Stable business identity was salted with Run, call or approval identity");
            require(fixture.controls.executes.get() == 2 && fixture.controls.mutations.get() == 1
                    && count(database, "same-business-key") == 1, "Cross-request replay mutated twice");
            require(fixture.controls.identifies.get() == 2 && fixture.controls.finalModels.get() == 2,
                    "Original preparations or provider continuation count changed");
            var receipt = new PostgresBusinessReceipts(database, ManagedBusinessWriteConsumerFactory.SCOPE, 5)
                    .queryReceipt(firstNative.prepared().resource(), firstNative.prepared().operation()).receipt().orElseThrow();
            require(receipt.knowledge() == BusinessReceipt.Knowledge.APPLIED
                    && receipt.digest().equals(fixture.controls.receiptDigests.get("same-business-key")),
                    "Permanent original typed receipt is absent or changed");
            fixture.assertNativeDispatch(first.run(), firstNative.nativeInvocation().effectId(), false);
            fixture.assertNativeDispatch(second.run(), secondNative.nativeInvocation().effectId(), false);
            System.out.println("PASS approval-and-cross-request-idempotency " + mode
                    + " targetRows=" + count(database, "same-business-key") + " mutations=" + fixture.controls.mutations
                    + " adapterDispatches=" + fixture.controls.executes + " preparations=" + fixture.controls.identifies);
        }
    }

    private static void committedReceiptRecoversWithOriginalVersion(Environment environment, DataSource database,
            ProcessRuntimeMode mode) throws Exception {
        try (Fixture fixture = new Fixture(environment, database, mode)) {
            fixture.controls.loseAcknowledgement.set("ack-lost");
            Turn original = fixture.submit("ack-lost");
            Interaction approval = fixture.awaitApproval(original);
            fixture.approve(approval, approval.preparedRef());
            PreparedBusinessOperation prepared = fixture.controls.committed.get(30, TimeUnit.SECONDS);
            var dispatched = fixture.controls.verifiedDispatch.get();
            require(count(database, "ack-lost") == 1 && fixture.controls.mutations.get() == 1,
                    "Target transaction did not commit before the lost acknowledgement");
            String originalPrepared = prepared.digest();
            int originalIdentifies = fixture.controls.identifies.get();
            fixture.stopAfterLostAcknowledgement();
            require(fixture.controls.queries.values().stream().mapToInt(java.util.concurrent.atomic.AtomicInteger::get).sum() == 0
                    && fixture.controls.modelCalls.values().stream().mapToInt(java.util.concurrent.atomic.AtomicInteger::get).sum() == 1,
                    "Receipt query or provider continuation completed before the Host restart checkpoint");
            fixture.controls.releaseAcknowledgement.countDown();
            fixture.controls.allowWrites.set(false);
            fixture.controls.forbidIdentify.set(true);
            fixture.controls.forbidExecute.set(true);

            // A new default publication is available, but the original Session still owns v1.
            fixture.open("v2");
            fixture.awaitFinished(original);
            require(fixture.controls.identifies.get() == originalIdentifies && fixture.controls.executes.get() == 1
                    && fixture.controls.mutations.get() == 1 && count(database, "ack-lost") == 1,
                    "Recovery re-prepared or redispatched the original operation");
            require(fixture.controls.queries.getOrDefault("v1", new java.util.concurrent.atomic.AtomicInteger()).get() >= 1
                    && fixture.controls.queries.getOrDefault("v2", new java.util.concurrent.atomic.AtomicInteger()).get() == 0,
                    "Recovery substituted the current adapter version");
            require(prepared.digest().equals(originalPrepared)
                    && fixture.runtime.preparedOperation(originalPrepared).digest().equals(originalPrepared),
                    "Recovery replaced original prepared material");
            require(fixture.controls.finalModels.get() == 1 && fixture.controls.modelVersions.equals(List.of("v1", "v1")),
                    "Recovery did not continue the original model binding");
            fixture.assertNativeDispatch(original.run(), dispatched.nativeInvocation().effectId(), true);
            var receipt = new PostgresBusinessReceipts(database, ManagedBusinessWriteConsumerFactory.SCOPE, 5)
                    .queryReceipt(prepared.resource(), prepared.operation()).receipt().orElseThrow();
            require(receipt.knowledge() == BusinessReceipt.Knowledge.APPLIED
                    && receipt.digest().equals(fixture.controls.receiptDigests.get("ack-lost"))
                    && receipt.result().requireTextOnly().contains("\"adapterVersion\":\"v1\""),
                    "Recovery replaced the target's original typed receipt bytes");
            System.out.println("PASS original-version-receipt-after-ack-loss " + mode + " run=" + original.run()
                    + " targetRows=" + count(database, "ack-lost") + " mutations=" + fixture.controls.mutations
                    + " adapterDispatches=" + fixture.controls.executes + " queries=" + fixture.controls.queries);
        }
    }

    private static void cancellationPreventsLateApprovalDispatch(Environment environment, DataSource database,
            ProcessRuntimeMode mode) throws Exception {
        try (Fixture fixture = new Fixture(environment, database, mode)) {
            Turn original = fixture.submit("cancel-before-approval");
            Interaction approval = fixture.awaitApproval(original);
            fixture.application.sessionAuthority().command(OWNER, "cancel-" + UUID.randomUUID(), raw(Map.of()),
                    new CommandReadContext.Cancel(original.turn(), INITIATOR, Optional.empty()));
            await(() -> fixture.application.operator().getRun(new ProcessRunId(original.run())).orElseThrow().status()
                    == ProcessRunStatus.CANCELLED, "original native cancellation");
            try {
                fixture.approve(approval, approval.preparedRef());
            } catch (SessionAuthorityException expectedLateResponseRefusal) {
                // A closed original interaction may reject before it retains an answer.
            }
            for (int attempt = 0; attempt < 5; attempt++) fixture.application.recoverOnce();
            require(fixture.application.operator().getRun(new ProcessRunId(original.run())).orElseThrow().status()
                    == ProcessRunStatus.CANCELLED, "A late approval revived the Run");
            require(fixture.controls.executes.get() == 0 && count(database, "cancel-before-approval") == 0,
                    "Cancellation allowed a later new dispatch");
            System.out.println("PASS cancelled-before-approval-no-dispatch " + mode
                    + " targetRows=" + count(database, "cancel-before-approval") + " adapterDispatches=" + fixture.controls.executes);
        }
    }

    private static void revokedNewWritePermissionPreventsDispatch(Environment environment, DataSource database,
            ProcessRuntimeMode mode) throws Exception {
        try (Fixture fixture = new Fixture(environment, database, mode)) {
            Turn original = fixture.submit("write-revoked");
            Interaction approval = fixture.awaitApproval(original);
            fixture.controls.allowWrites.set(false);
            fixture.approve(approval, approval.preparedRef());
            fixture.awaitTerminal(original);
            require(fixture.controls.verifiedDispatch.get() != null, "Original approved invocation did not reach current authorization");
            require(fixture.controls.executes.get() == 0 && count(database, "write-revoked") == 0,
                    "Revoked new-write permission reached the target mutation");
            System.out.println("PASS current-write-revocation-no-dispatch " + mode
                    + " targetRows=" + count(database, "write-revoked") + " adapterDispatches=" + fixture.controls.executes);
        }
    }

    private static final class Environment {
        final Path root;
        final Map<String, Path> bundles;
        final Map<String, String> releases;
        final FileRetainedContent content;
        final MeasuredRuntime measured;
        final String domain = "business-" + UUID.randomUUID(), namespace = "business-material-" + UUID.randomUUID();
        CanonicalMaterial originalDeployment;
        Map<String, String> compatibility, deploymentEvidenceRefs;
        FileRuntimeQualificationReader qualifications;
        Environment(Path root, DataSource database) throws Exception {
            this.root = root;
            var factory = new ManagedBusinessWriteConsumerFactory(new ManagedBusinessWriteConsumerFactory.Controls(database));
            Map<String, Path> paths = new LinkedHashMap<>();
            Map<String, String> refs = new LinkedHashMap<>();
            for (String version : List.of("v1", "v2")) {
                var prepared = ManagedApplications.prepare(factory, ManagedBusinessWriteConsumerFactory.definition(version));
                Path directory = root.resolve("original-bundle-" + version);
                prepared.write(directory);
                paths.put(version, directory); refs.put(version, prepared.releaseRef());
            }
            bundles = Map.copyOf(paths); releases = Map.copyOf(refs);
            Path retained = Files.createDirectory(root.resolve("retained-content"));
            content = FileRetainedContent.open(retained, Files.createDirectory(root.resolve("retained-pins")));
            var manifest = ReleaseManifest.read(Files.readAllBytes(bundles.get("v1").resolve("release.json")));
            SchemaContent environment = manifest.executionArtifacts().platform().environmentContract();
            measured = MeasuredRuntime.capture(retained, environment.schemaId(), environment.codecId(), List.of());
        }
    }

    private static final class Fixture implements AutoCloseable {
        final Environment environment;
        final DataSource database;
        final ProcessRuntimeMode mode;
        final String domain, namespace;
        final ManagedBusinessWriteConsumerFactory.Controls controls;
        final ManagedBusinessWriteConsumerFactory factory;
        final List<ManagedApplications.Opened> opened = new ArrayList<>();
        PostgresDurableAgentApplication application;
        PostgresManagedBusinessRuntime runtime;
        Map<String, String> compatibility, deploymentEvidenceRefs;
        FileRuntimeQualificationReader qualifications;
        CanonicalMaterial originalDeployment;

        Fixture(Environment environment, DataSource database, ProcessRuntimeMode mode) throws Exception {
            this.environment = environment; this.database = database; this.mode = mode;
            domain = environment.domain; namespace = environment.namespace;
            controls = new ManagedBusinessWriteConsumerFactory.Controls(database);
            factory = new ManagedBusinessWriteConsumerFactory(controls);
            open("v1");
        }

        void open(String defaultVersion) throws Exception {
            for (String version : List.of("v1", "v2")) {
                var retained = ManagedApplications.load(factory, environment.bundles.get(version));
                require(retained.releaseRef().equals(environment.releases.get(version)), "Original bundle identity changed");
                var value = ManagedApplications.open(retained, factory, reference -> "fixture-only", SCOPE);
                opened.add(value);
            }
            List<PublishedRelease> publications = opened.stream().map(ManagedApplications.Opened::publication).toList();
            CanonicalMaterial deployment = RegisteredManagedExecutionHost.deploymentEvidence(publications, domain, SCOPE,
                    environment.measured.descriptor(), RegisteredManagedExecutionHost.DeploymentMode.CLEAN_DEPLOYMENT, Optional.empty());
            if (originalDeployment == null) qualify(deployment);
            else require(Arrays.equals(originalDeployment.bytes(), deployment.bytes()), "Restart changed original deployment evidence");
            ManagedApplicationAccess noOnlineReads = new ManagedApplicationAccess() {
                @Override public Optional<SessionPrincipal> authenticate(String token) { return Optional.empty(); }
                @Override public Optional<SessionPrincipal> currentOwner(IntentActor actor, String owner) { return Optional.empty(); }
            };
            var assembly = ManagedApplications.businessAssembly(opened, domain, environment.measured, qualifications,
                    compatibility, deploymentEvidenceRefs, new SecurityAuthority("probe-identity", "fixture"),
                    ManagedBusinessWriteConsumerFactory.EXECUTOR, environment.content, noOnlineReads);
            require(assembly.runtime() instanceof PostgresManagedBusinessRuntime, "Public assembly did not select business runtime");
            runtime = (PostgresManagedBusinessRuntime) assembly.runtime();
            var key = new MaterialEnvelope.KeyMaterial("fixture-business-material", "k1", new SecretKeySpec(TEST_KEY, "AES"));
            var protection = new MaterialProtection(new MaterialEnvelope.StorageIdentity(namespace, SCOPE),
                    key, MaterialEnvelope.KeyRing.of(key));
            var profile = EffectiveProfile.withBusinessOperations(profile(domain, originalDeployment.digest()), 4);
            var settings = new SessionContractSettings(profile, environment.releases.get(defaultVersion), namespace,
                    2, 32, 32, assembly.catalog(),
                    (actor, owner, action) -> INITIATOR.equals(actor) && OWNER_REF.equals(owner),
                    (actor, target, action) -> APPROVER.equals(actor), runtime, Optional.of(protection), runtime, runtime);
            String artifact = OrderedRuntimeArtifacts.capture().artifact(ManagedServiceMain.class).content().digest().substring(7);
            application = new PostgresDurableAgentApplication(database, domain, TEST_KEY, assembly.catalog(), artifact,
                    new PostgresDurableAgentApplication.Settings(100, 32, 8, Duration.ofMillis(20)),
                    builder -> builder.runtimeMode(mode).stopPolicy(ProcessStopPolicy.boundedDrain(Duration.ofSeconds(2), "business-probe"))
                            .worker(new DurableProcessEngineConfig.Worker(true, "worker-" + UUID.randomUUID(),
                                    Duration.ofSeconds(3), Duration.ofMillis(20), Duration.ofMillis(100), 10000, 32, 2, 8, 2)),
                    settings, runtime);
            // Validate the exact published binding before the protocol intentionally redacts assembly failures.
            var selected = publications.stream().filter(value -> value.releaseRef().equals(environment.releases.get(defaultVersion)))
                    .findFirst().orElseThrow();
            runtime.prepare(OWNER, selected.releaseRef(), selected.binding().value(), profile);
            application.start();
        }

        private void qualify(CanonicalMaterial deployment) throws Exception {
            if (environment.qualifications != null) {
                require(Arrays.equals(environment.originalDeployment.bytes(), deployment.bytes()),
                        "A new Host changed the original database deployment qualification");
                originalDeployment = environment.originalDeployment;
                compatibility = environment.compatibility; deploymentEvidenceRefs = environment.deploymentEvidenceRefs;
                qualifications = environment.qualifications;
                return;
            }
            // This is an explicit test registrar, never a production launch-time approval.
            originalDeployment = deployment;
            environment.content.put(deployment.bytes());
            byte[] evidence = InternalMaterialCodec.encode(Map.of("schema", "example.business-qualification/1",
                    "use", "INTEGRATION_TEST_ONLY", "productionQualification", "NOT_EVALUATED",
                    "fixture", ManagedBusinessWriteConsumerProbe.class.getName()), 4096).bytes();
            String evidenceRef = environment.content.put(evidence);
            Map<String, String> approvals = new LinkedHashMap<>(), deployments = new LinkedHashMap<>();
            List<Map<String, String>> records = new ArrayList<>();
            for (String version : List.of("v1", "v2")) {
                String release = environment.releases.get(version);
                RuntimeCompatibility allowed = new RuntimeCompatibility(release, environment.measured.descriptor().digest(),
                        REVIEWER, "fixture-" + version, Instant.now().truncatedTo(ChronoUnit.MICROS),
                        List.of(new Blob(evidenceRef, evidence.length, "application/json"),
                                new Blob(deployment.digest(), deployment.bytes().length, "application/json")));
                environment.content.put(allowed.bytes());
                approvals.put(release, allowed.digest()); deployments.put(release, deployment.digest());
                records.add(Map.of("compatibilityRef", allowed.digest(), "status", "ACTIVE", "scope", "INTEGRATION_TEST_ONLY"));
            }
            compatibility = Map.copyOf(approvals); deploymentEvidenceRefs = Map.copyOf(deployments);
            Path registry = environment.root.resolve("integration-only-qualification-" + domain + ".json");
            Files.write(registry, InternalMaterialCodec.encode(Map.of("schema", FileRuntimeQualificationReader.SCHEMA,
                    "revision", "1", "records", records), 16384).bytes(), StandardOpenOption.CREATE_NEW);
            qualifications = FileRuntimeQualificationReader.open(registry, environment.content, Set.of(REVIEWER),
                    FileRuntimeQualificationReader.Use.INTEGRATION_TEST);
            try {
                FileRuntimeQualificationReader.open(registry, environment.content, Set.of(REVIEWER),
                        FileRuntimeQualificationReader.Use.PRODUCTION).requireActive(environment.releases.get("v1"),
                                environment.measured.descriptor().digest(), compatibility.get(environment.releases.get("v1")));
                throw new AssertionError("Integration-only qualification admitted a production reader");
            } catch (IllegalStateException expected) {
                System.out.println("QUALIFICATION integration-only; production reader refused the same registry");
            }
            environment.originalDeployment = originalDeployment;
            environment.compatibility = compatibility; environment.deploymentEvidenceRefs = deploymentEvidenceRefs;
            environment.qualifications = qualifications;
        }

        Turn submit(String businessKey) throws Exception {
            var authority = application.sessionAuthority();
            var created = authority.command(OWNER, "create-" + UUID.randomUUID(), raw(Map.of()),
                    new CommandReadContext.Create(authority.creationScope(OWNER).scope(), INITIATOR, Optional.empty()));
            var session = ((CommandReceipt.SessionCreated) created.result()).sessionRef();
            var accepted = authority.command(OWNER, "submit-" + UUID.randomUUID(),
                    raw(Map.of("input", Map.of("content", List.of(Map.of("type", "text", "text", "INVOICE:" + businessKey))),
                            "deadline", WireScalars.microInstant(Instant.now().plusSeconds(180).truncatedTo(ChronoUnit.MILLIS)))),
                    new CommandReadContext.Submit(session, INITIATOR, Optional.empty()));
            var turn = ((CommandReceipt.TurnAccepted) accepted.result()).turnRef();
            await(() -> row("SELECT run_id FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=?",
                    domain, session.sessionId(), turn.turnId()) != null, "original admitted Run");
            String run = row("SELECT run_id FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=?",
                    domain, session.sessionId(), turn.turnId());
            require(run != null, "Original Run missing");
            return new Turn(session, turn, run, businessKey);
        }

        Interaction awaitApproval(Turn turn) throws Exception {
            await(() -> row("SELECT interaction_id FROM cfa_durable_inbox WHERE command_scope_ref=? AND session_id=? AND turn_id=? AND interaction_state='OPEN'",
                    turn.session().scope(), turn.session().sessionId(), turn.turn().turnId()) != null, "original Managed approval");
            String id = row("SELECT interaction_id FROM cfa_durable_inbox WHERE command_scope_ref=? AND session_id=? AND turn_id=? AND interaction_state='OPEN'",
                    turn.session().scope(), turn.session().sessionId(), turn.turn().turnId());
            var target = InteractionRef.of(turn.turn(), id);
            JsonNode view = JSON.readTree(application.sessionAuthority().interaction(APPROVAL_AUTHORITY, target).bytes()).get("interaction");
            require(view.get("state").stringValue().equals("PENDING"), "Approval did not refer to an open original interaction");
            return new Interaction(target, Long.parseLong(view.get("revision").stringValue()),
                    view.get("preparedCallRef").stringValue(), view.get("preparedCallViewRef").stringValue());
        }

        void approve(Interaction original, String preparedRef) {
            application.sessionAuthority().respond(APPROVAL_AUTHORITY, "approve-" + UUID.randomUUID(),
                    raw(Map.of("expectedRevision", Long.toString(original.revision()),
                            "decision", Map.of("kind", "APPROVE", "preparedCallRef", preparedRef))),
                    new CommandReadContext.Respond(original.target(), APPROVER, Optional.empty()));
        }
        void awaitTerminal(Turn turn) throws Exception {
            await(() -> application.operator().getRun(new ProcessRunId(turn.run())).orElseThrow().status().isTerminal(),
                    "original native terminal result");
        }
        void awaitFinished(Turn turn) throws Exception {
            awaitTerminal(turn);
            var nativeRun = application.operator().getRun(new ProcessRunId(turn.run())).orElseThrow();
            if (nativeRun.status() != ProcessRunStatus.SUCCEEDED
                    || controls.modelCalls.getOrDefault(turn.run(), new java.util.concurrent.atomic.AtomicInteger()).get() != 2) {
                System.err.println("DIAGNOSTIC run=" + turn.run() + " status=" + nativeRun.status()
                        + " control=" + nativeRun.control() + " errorCode=" + nativeRun.errorCode()
                        + " errorMessage=" + nativeRun.errorMessage() + " termination=" + nativeRun.termination());
                System.err.println("DIAGNOSTIC providerCalls=" + controls.modelCalls + " keys=" + controls.runForKey
                        + " identifies=" + controls.identifies + " dispatches=" + controls.executes
                        + " mutations=" + controls.mutations + " queries=" + controls.queries
                        + " verifiedDispatch=" + (controls.verifiedDispatch.get() != null));
                try (var connection = database.getConnection(); var query = connection.prepareStatement(
                        "SELECT effect_id,element_id,status,running_operation,dispatch_attempts,reconcile_attempts,"
                        + "readiness_code,review_reason,resolution_decision FROM cf_durable_effect WHERE run_id=?::uuid "
                        + "ORDER BY occurrence_sequence LIMIT 16")) {
                    query.setQueryTimeout(5); query.setString(1, turn.run());
                    try (var result = query.executeQuery()) {
                        while (result.next()) {
                            Map<String, String> values = new LinkedHashMap<>();
                            for (int column = 1; column <= result.getMetaData().getColumnCount(); column++)
                                values.put(result.getMetaData().getColumnLabel(column), result.getString(column));
                            System.err.println("DIAGNOSTIC nativeEffect=" + values);
                        }
                    }
                }
                throw new AssertionError("Original Run terminated without selecting the committed business result");
            }
            var authority = application.sessionAuthority();
            await(() -> authority.turn(OWNER, turn.turn()).state()
                    == io.github.ohyusu.longo.durable.session.TurnView.State.TERMINAL,
                    "original Session terminal result");
            var adopted = authority.turn(OWNER, turn.turn());
            require(adopted.termination().orElseThrow()
                    == io.github.ohyusu.longo.durable.session.TurnView.TerminationReason.COMPLETED,
                    "Session did not adopt the successful original Run");
            var result = adopted.result().orElseThrow();
            String expectedText = "INVOICE_CONFIRMED:" + turn.businessKey();
            require(result.runId().value().equals(turn.run()) && result.termination() == RunTermination.COMPLETED
                    && result.text().equals(expectedText) && result.controlSettlementFailure().isEmpty(),
                    "Formal Turn result did not retain the exact completed answer");
            var history = authority.history(OWNER, turn.session(), 32).messages();
            var expectedMessage = AgentMessage.assistant(MessageId.of("invoice-done"), expectedText, List.of());
            require(!history.isEmpty() && history.get(history.size() - 1).equals(expectedMessage),
                    "Formal Session history did not retain the exact final assistant message");
        }
        void assertNativeDispatch(String run, String effect, boolean reconciled) throws Exception {
            String dispatches = row("SELECT dispatch_attempts FROM cf_durable_effect WHERE run_id=?::uuid AND effect_id=?::uuid", run, effect);
            String queries = row("SELECT reconcile_attempts FROM cf_durable_effect WHERE run_id=?::uuid AND effect_id=?::uuid", run, effect);
            require("1".equals(dispatches), "Original native WRITE had more than one dispatch attempt");
            if (reconciled) require(queries != null && Long.parseLong(queries) >= 1, "No native receipt reconciliation occurred");
        }
        String row(String sql, String... values) {
            try (var connection = database.getConnection(); var query = connection.prepareStatement(sql)) {
                query.setQueryTimeout(5);
                for (int i = 0; i < values.length; i++) query.setString(i + 1, values[i]);
                try (var result = query.executeQuery()) {
                    if (!result.next()) return null;
                    String value = result.getString(1);
                    require(!result.next(), "Ambiguous original database observation");
                    return value;
                }
            } catch (SQLException failure) { throw new IllegalStateException("Fixture observation failed", failure); }
        }
        void stopAfterLostAcknowledgement() throws Exception {
            var originalApplication = application;
            boolean boundedDrainExpired = false;
            try {
                stop();
            } catch (IllegalStateException firstClose) {
                if (!"Durable workers did not terminate within the shutdown budget".equals(firstClose.getMessage())) {
                    throw firstClose;
                }
                boundedDrainExpired = true;
                System.out.println("CHECKPOINT original-host-close budget-expired; termination not yet established");
                try {
                    controls.acknowledgementInterrupted.get(5, TimeUnit.SECONDS);
                    require(application == originalApplication, "Close retry changed the original Host");
                    // The public close contract requires retrying those same resources after failed cleanup.
                    stop();
                } catch (Exception notTerminated) {
                    notTerminated.addSuppressed(firstClose);
                    throw notTerminated;
                }
            }
            controls.acknowledgementInterrupted.get(5, TimeUnit.SECONDS);
            require(application == null, "Original Host did not complete its close");
            System.out.println("CHECKPOINT original-host-terminated interruptedAck=true boundedDrainExpired=" + boundedDrainExpired);
        }
        void stop() throws Exception {
            if (application != null) { application.close(); application = null; }
            Exception primary = null;
            for (int i = opened.size() - 1; i >= 0; i--) {
                try { opened.get(i).close(); } catch (Exception failure) { if (primary == null) primary = failure; else primary.addSuppressed(failure); }
            }
            opened.clear();
            if (primary != null) throw primary;
        }
        @Override public void close() throws Exception { controls.releaseAcknowledgement.countDown(); stop(); }
    }

    private static void migrate(DataSource source) throws Exception {
        Flyway.configure().dataSource(source).locations("classpath:db/compileflow-durable/postgres/migration").load().migrate();
        for (var entry : List.of(Map.entry("cfa_evidence_schema_history", "classpath:db/longo/durable"),
                Map.entry("cfa_session_schema_history", "classpath:db/longo/session"),
                Map.entry("cfa_business_schema_history", "classpath:db/longo-business/postgres"))) {
            Flyway.configure().dataSource(source).table(entry.getKey()).baselineOnMigrate(true).baselineVersion("0")
                    .locations(entry.getValue()).load().migrate();
        }
        try (var connection = source.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE consumer_invoice(business_key text PRIMARY KEY,amount integer NOT NULL,adapter_version text NOT NULL)");
        }
    }
    @SuppressWarnings("unchecked")
    private static EffectiveProfile profile(String domain, String deploymentRef) throws Exception {
        Map<String, Object> value;
        try (var input = ManagedApplications.class.getResourceAsStream("/managed-read/read-profile.value.json")) {
            require(input != null, "Production profile template absent");
            value = JSON.readValue(input.readAllBytes(), Map.class);
        }
        var execution = (Map<String, Object>) value.get("execution");
        execution.put("transactionDomainRef", domain); execution.put("qualificationRef", deploymentRef);
        var canonical = InternalMaterialCodec.encode(value, 65536);
        return ProfileReaderV1.readEffective(InternalMaterialCodec.encode(
                Map.of("value", value, "digest", canonical.digest()), 65536).bytes(), 65536);
    }
    private static long count(DataSource database, String key) throws Exception {
        try (var connection = database.getConnection();
                var query = connection.prepareStatement("SELECT count(*) FROM consumer_invoice WHERE business_key=?")) {
            query.setString(1, key);
            try (var result = query.executeQuery()) { result.next(); return result.getLong(1); }
        }
    }
    private static RawJsonDocument raw(Map<String, ?> value) {
        return StrictJsonReader.read(InternalMaterialCodec.encode(value, 65536).bytes(), 65536);
    }
    private static void await(BooleanSupplier condition, String phase) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
        do {
            if (condition.getAsBoolean()) return;
            Thread.sleep(20);
        } while (System.nanoTime() < until);
        throw new AssertionError("Timed out: " + phase);
    }
    private record Turn(SessionRef session, TurnRef turn, String run, String businessKey) {}
    private record Interaction(InteractionRef target, long revision, String preparedRef, String viewRef) {}
}