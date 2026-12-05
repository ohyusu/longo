package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.api.error.ErrorInfo;
import io.github.ohyusu.longo.api.session.CommandKey;
import io.github.ohyusu.longo.api.session.CommandLookupRef;
import io.github.ohyusu.longo.api.session.CommandReply;
import io.github.ohyusu.longo.api.session.TurnView;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.PublicContentCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.evidence.PostgresDurableEvidenceStore;
import io.github.ohyusu.longo.durable.postgres.ManagedRefundHost;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.durable.session.ReadDisclosureSource;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.SubmitRequest;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.RespondRequest;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.client.SessionClient;
import io.github.ohyusu.longo.client.AgentClient;
import io.github.ohyusu.longo.client.ClientOptions;
import io.github.ohyusu.longo.client.SessionClientException;
import io.github.ohyusu.longo.durable.business.PostgresRefundAuthority;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentApplication;
import io.github.ohyusu.longo.durable.postgres.PostgresManagedRefundRuntime;
import io.github.ohyusu.longo.durable.postgres.PostgresSessionMaterials;
import io.github.ohyusu.longo.durable.postgres.PostgresSessionBindings;
import io.github.ohyusu.longo.durable.session.SessionBindingResolver;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.durable.protocol.DurableStepEvidence;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.http.SessionPrincipal;
import io.github.ohyusu.longo.http.SessionHttpServer;
import io.github.ohyusu.longo.protocol.decode.ContentMaterials;
import io.github.ohyusu.longo.protocol.decode.ObservationReader;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.service.*;
import com.alibaba.compileflow.durable.api.run.ProcessStopPolicy;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Real HTTP service + PostgreSQL + native Wait + target transaction. The model is deterministic;
 * no test constructs VerifiedAppliedApproval or writes native receipts. Orderly same-process service
 * reconstruction is tested; this is not a production qualification or crash/remote failover claim.
 */
@Execution(ExecutionMode.SAME_THREAD)
@EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_V2_TEST_URL", matches = ".+")
class ManagedV2ConsumerConformanceTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String DOMAIN = "managed-v2-execution", NAMESPACE = "managed-v2-materials", ACCOUNT = "account";
    private static final ScopeContext SOURCE = new ScopeContext("managed-v2-cfa", "tenant-v2", "refund-app");
    private static final ScopeContext TARGET = new ScopeContext("managed-v2-target", "tenant-v2", "refund-app");
    private static final IntentActor A = new IntentActor("fixture-iam", "submitter-a", ActorKind.HUMAN);
    private static final IntentActor B = new IntentActor("fixture-iam", "approver-b", ActorKind.HUMAN);
    private static final IntentActor C = new IntentActor("fixture-iam", "unrelated-c", ActorKind.HUMAN);
    private static final ActorRef H = new ActorRef("fixture-iam", "executor-h", ActorRef.Kind.SERVICE);
    private static final ActorRef ADMIN = new ActorRef("fixture-iam", "target-admin", ActorRef.Kind.SERVICE);
    private static DataSource database;
    private static ManagedV2Databases databases;
    private static ManagedV2Databases normalDatabases;
    private final Set<InteractionRef> grants = ConcurrentHashMap.newKeySet();
    private final MaterialProtection sourceProtection = protection(NAMESPACE, SOURCE, 1);
    private final MaterialProtection targetProtection = protection("managed-v2-target-materials", TARGET, 2);
    private final byte[] inboxKey = HexFormat
        .of()
        .parseHex(EvidenceDigests.sha256("managed-v2-test-inbox-key".getBytes(StandardCharsets.UTF_8)));

    @BeforeAll
    static void schema() throws Exception {
        normalDatabases = ManagedV2Databases.open("LONGO_MANAGED_V2_TEST_URL");
        selectDatabases(normalDatabases);
        migrateFreshScenario();
    }

    private static void selectDatabases(ManagedV2Databases selected) {
        databases = selected;
        database = selected.source();
    }

    private static void migrateFreshScenario() throws Exception {
        DurablePostgresFixture.migrate(database);
        Flyway
            .configure()
            .dataSource(database)
            .table("cfa_session_schema_history")
            .baselineOnMigrate(true)
            .baselineVersion("0")
            .locations("classpath:db/longo/session")
            .load()
            .migrate();
        databases.installTarget();
        assertThat(count("SELECT count(*) FROM cfa_durable_command")).as("dedicated fresh Managed V2 database").isZero();
    }

    /**
     * A restored typed Session QUEUED command is not an uncertain CF Effect. The external
     * deployment qualification remains revoked; this drill proves quarantine, not reconciliation.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_V2_RESTORE_TEST_URL", matches = ".+")
    void staleQueuedBackupRemainsQuarantinedAfterIndependentTargetSuccess() throws Exception {
        seedTarget();
        var originalDatabases = databases;
        var restoredDatabases = ManagedV2Databases.open("LONGO_MANAGED_V2_RESTORE_TEST_URL");
        assertThat(restoredDatabases.targetUrl()).isEqualTo(originalDatabases.targetUrl());
        Path artifacts = Files.createDirectories(Path.of(
                ManagedV2Databases.required("LONGO_MANAGED_V2_RESTORE_ARTIFACTS")));
        Path dump = artifacts.resolve("pending-source.dump");
        var target = new PostgresRefundAuthority(databases.targetBroker(), TARGET, ACCOUNT, SOURCE.authorityId(),
                new PostgresRefundAuthority.TargetAccess("orders", "refund-slot", "credentials", "refund-logical",
                        "refund-target"), targetProtection, 10, databases.binding());
        var request = new BusinessKey(TARGET.authorityId(), TARGET.tenantId(), TARGET.applicationId(), "refund",
                "restore-original-request");
        var resource = TargetResource.order(TARGET.authorityId(), TARGET.tenantId(), TARGET.applicationId(),
                ACCOUNT, "orders", "order");
        assertThat(target.createRefundRequest(actor(A), request, resource,
                new RefundParameters("order", 100, ManagedV2Fixture.INITIAL_ORDER_VERSION)).status())
            .isEqualTo(PostgresRefundAuthority.Status.CONFIRMED);
        try (var registered = new ManagedV2RegisteredFixture(databases.targetBroker(), target, SOURCE, TARGET,
                ACCOUNT, H)) {
            var assembly = registered.assembly;
            var effective = profile(assembly.publication().releaseRef());
            CommandReceipt created;
            CommandReceipt accepted;
            SessionBinding binding;
            TurnRef blocked;
            TurnRef pending;
            Submit input;
            byte[] pendingRow;
            // Only CF execution workers are disabled. Public Service admission is normally RUNNING.
            // The first admitted Run owns the Session slot; the second remains genuinely QUEUED.
            try (var serving = serve(assembly.runtime(), registered.publication, assembly.catalog(), effective, false)) {
                var owner = serving.client("token-a", A);
                String parent = JSON.readTree(owner.creationScope().bytes()).path("scope").asString();
                created = owner.command("restore-create", new CreateSession(parent, A,
                        new CreateRequest(Optional.empty(), Optional.empty(), Optional.empty()), Optional.empty()));
                SessionRef session = ((CommandReceipt.SessionCreated) created.result()).sessionRef();
                binding = assertOriginalBinding(serving, session, created);
                var first = owner.command("restore-blocking-submit", new Submit(session, A,
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("Hold the original Session slot")),
                                Optional.empty()), Optional.empty(), OptionalLong.empty(), Optional.empty()),
                        Optional.empty()));
                blocked = ((CommandReceipt.TurnAccepted) first.result()).turnRef();
                awaitSql("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='BOUND' "
                        + "AND run_id IS NOT NULL", blocked.turnId());
                assertThat(count("SELECT count(*) FROM cf_durable_run WHERE status='RUNNABLE'")).isOne();
                assertThat(count("SELECT count(*) FROM cf_durable_effect")).isZero();
                input = new Submit(session, A,
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("Refund the original request exactly")),
                                Optional.of(Map.of("refundRequestId", request.businessKey()))), Optional.empty(),
                                OptionalLong.empty(), Optional.empty()), Optional.empty());
                accepted = owner.command("restore-pending-submit", input);
                pending = ((CommandReceipt.TurnAccepted) accepted.result()).turnRef();
                assertRestoreQueued(pending);
                assertThat(registered.modelExecutions()).isZero();
                assertThat(registered.readExecutions()).isZero();
                assertThat(count("SELECT count(*) FROM cfa_refund.refund_receipt")).isZero();
                pendingRow = restoreBytes("SELECT convert_to(row_to_json(t)::text,'UTF8') "
                        + "FROM cfa_durable_submission t WHERE turn_id=?", pending.turnId());
                restorePostgresCommand("pg_dump", ManagedV2Databases.required("LONGO_MANAGED_V2_TEST_URL"), dump, artifacts);
                Files.write(artifacts.resolve("original-create-receipt.json"), CommandReceiptCodec.encode(created).bytes());
                Files.write(artifacts.resolve("original-submit-receipt.json"), CommandReceiptCodec.encode(accepted).bytes());
                Files.write(artifacts.resolve("original-session-binding.json"), binding.bytes());
                Files.write(artifacts.resolve("pending-at-backup.json"), pendingRow);
                // The original control owner closes the blocker; no native state is fabricated.
                owner.command("restore-cancel-blocker", new CancelTurn(blocked, A, Optional.empty()));
            }
            PreparedCall prepared;
            byte[] targetReceipt;
            long originalModelCalls;
            long originalEffects;
            // An attached runtime has one application owner. Reopen the registered inputs while
            // qualification is still ACTIVE; this also supplies the positive control for rejection below.
            var reopened = registered.reopenWithCurrentQualification(databases.targetBroker(), target,
                    TARGET, ACCOUNT, H);
            var runningAssembly = reopened.assembly();
            try (var serving = serve(runningAssembly.runtime(), registered.publication, runningAssembly.catalog(), effective)) {
                var owner = serving.client("token-a", A);
                assertThat(CommandReceiptCodec.encode(owner.command("restore-pending-submit", input)).bytes())
                    .containsExactly(CommandReceiptCodec.encode(accepted).bytes());
                awaitSql("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'",
                        blocked.turnId());
                assertThat(count("SELECT count(*) FROM cf_durable_effect e JOIN cfa_durable_submission t "
                        + "ON t.run_id=e.run_id WHERE t.turn_id=?", blocked.turnId())).isZero();
                InteractionRef interaction = awaitInteraction(pending);
                grants.add(interaction);
                var view = ObservationReader.interaction(get(serving.uri(), "token-b", pending.sessionRef().scope(),
                        path(interaction)).body()).interaction();
                serving.client("token-b", B).command("restore-approve", new Respond(interaction, B,
                        new RespondRequest(view.revision(), new Approve(view.preparedCallRef())), Optional.empty()));
                awaitSql("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'",
                        pending.turnId());
                try (var connection = database.getConnection()) {
                    prepared = PreparedCall.read(PostgresSessionMaterials.read(connection, serving.settings(),
                            view.preparedCallRef(), PreparedCall.SCHEMA), view.preparedCallRef());
                }
                var receipt = target.queryRefund(prepared.operation(), resource, H);
                assertThat(receipt.status()).isEqualTo(PostgresRefundAuthority.Status.CONFIRMED);
                targetReceipt = receipt.value().orElseThrow().receipt().bytes();
                assertThat(receipt.value().orElseThrow().dispatch().sessionBindingRef()).isEqualTo(binding.digest());
                assertRecoveredToolOutput(owner, pending, receipt.value().orElseThrow().receipt().digest());
                assertOneRefund();
                assertThat(registered.readExecutions()).isOne();
                originalModelCalls = registered.modelExecutions();
                originalEffects = count("SELECT count(*) FROM cf_durable_effect");
                assertThat(originalModelCalls).isPositive();
                Files.write(artifacts.resolve("original-prepared-call.json"), prepared.bytes());
                Files.write(artifacts.resolve("independent-target-receipt.json"), targetReceipt);
                // This deployment-owned file lies outside the database backup/restore boundary.
                registered.revokeRuntimeQualification();
                assertThatThrownBy(() -> runningAssembly.host().verifySessionBinding(binding,
                        reopened.fixture().deployment.executionRegistration().orElseThrow()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Runtime qualification is unavailable or not active");
                Files.copy(registered.files.resolve("qualification-registry.json"),
                        artifacts.resolve("revoked-qualification-registry.json"));
            }
            isolateRestoreSource(ManagedV2Databases.required("LONGO_MANAGED_V2_TEST_URL"));
            assertThatThrownBy(originalDatabases.source()::getConnection).isInstanceOf(SQLException.class);
            restorePostgresCommand("pg_restore", ManagedV2Databases.required("LONGO_MANAGED_V2_RESTORE_TEST_URL"),
                    dump, artifacts);
            selectDatabases(restoredDatabases);
            assertRestoreQueued(pending);
            assertThat(restoreBytes("SELECT receipt_bytes FROM cfa_durable_command WHERE command_id=?",
                    accepted.commandRef().commandId())).containsExactly(CommandReceiptCodec.encode(accepted).bytes());
            assertThat(restoreBytes("SELECT receipt_bytes FROM cfa_durable_command WHERE command_id=?",
                    created.commandRef().commandId())).containsExactly(CommandReceiptCodec.encode(created).bytes());
            assertThat(restoreBytes("SELECT convert_to(row_to_json(t)::text,'UTF8') FROM cfa_durable_submission t "
                    + "WHERE turn_id=?", pending.turnId())).containsExactly(pendingRow);
            assertThat(registered.modelExecutions()).isEqualTo(originalModelCalls);
            assertThat(count("SELECT count(*) FROM cf_durable_effect")).isZero();
            assertThat(count("SELECT count(*) FROM cfa_durable_command WHERE kind='RESPOND'")).isZero();
            // A fresh reader and a fresh registered Host must not turn restored data into new authority.
            assertThatThrownBy(() -> registered.reopenWithCurrentQualification(databases.targetBroker(), target,
                    TARGET, ACCOUNT, H)).isInstanceOf(IllegalStateException.class)
                .hasMessage("Runtime qualification is unavailable or not active");
            assertRestoreQueued(pending);
            assertThat(registered.modelExecutions()).isEqualTo(originalModelCalls);
            assertThat(count("SELECT count(*) FROM cf_durable_effect")).isZero();
            assertThat(registered.readExecutions()).isOne();
            var independent = target.queryRefund(prepared.operation(), resource, H);
            assertThat(independent.status()).isEqualTo(PostgresRefundAuthority.Status.CONFIRMED);
            assertThat(independent.value().orElseThrow().receipt().bytes()).containsExactly(targetReceipt);
            // The restored source predates approval; only the independent target keeps the completed receipt.
            assertOneRefund(0);
            Files.write(artifacts.resolve("pending-after-restore.json"), pendingRow);
            var evidence = new LinkedHashMap<String, Object>();
            evidence.put("scope", "INTEGRATION_TEST_ONLY");
            evidence.put("sourceCut", "TYPED_SESSION_QUEUED_NO_RUN");
            evidence.put("restoredDisposition", "QUARANTINED_NOT_RECONCILED");
            evidence.put("backupSha256", EvidenceDigests.sha256(Files.readAllBytes(dump)));
            evidence.put("originalCommandId", accepted.commandRef().commandId());
            evidence.put("originalTurnId", pending.turnId());
            evidence.put("originalSessionId", pending.sessionRef().sessionId());
            evidence.put("originalSessionBindingRef", binding.digest());
            evidence.put("originalPreparedCallRef", prepared.digest());
            evidence.put("targetReceiptRef", independent.value().orElseThrow().receipt().digest());
            evidence.put("originalModelCalls", originalModelCalls);
            evidence.put("originalEffects", originalEffects);
            evidence.put("originalReadExecutions", registered.readExecutions());
            evidence.put("targetRefunds", count("SELECT count(*) FROM cfa_refund.refund"));
            evidence.put("targetReceipts", count("SELECT count(*) FROM cfa_refund.refund_receipt"));
            evidence.put("newModelExecutionsAfterRestore", registered.modelExecutions() - originalModelCalls);
            evidence.put("modelExecutionsAfterFreshHostRefusal", registered.modelExecutions());
            evidence.put("restoredEffects", count("SELECT count(*) FROM cf_durable_effect"));
            evidence.put("freshHostRejected", true);
            evidence.put("sourceWriterFenced", true);
            evidence.put("nativeStateFabricated", false);
            evidence.put("operatorConfirmationAttempted", false);
            Files.write(artifacts.resolve("evidence.json"), JSON.writeValueAsBytes(evidence));
        } finally {
            selectDatabases(originalDatabases);
        }
    }

    private static void assertRestoreQueued(TurnRef turn) throws Exception {
        assertThat(count("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='QUEUED' "
                + "AND run_id IS NULL AND decided_at IS NULL AND rejection_reason IS NULL", turn.turnId())).isOne();
    }

    private static byte[] restoreBytes(String sql, String identity) throws Exception {
        try (var connection = database.getConnection(); var query = connection.prepareStatement(sql)) {
            query.setString(1, identity);
            try (var rows = query.executeQuery()) {
                assertThat(rows.next()).isTrue();
                byte[] value = rows.getBytes(1);
                assertThat(rows.next()).isFalse();
                return value;
            }
        }
    }

    private static void restorePostgresCommand(String program, String databaseUrl, Path dump, Path artifacts)
            throws Exception {
        URI address = URI.create(databaseUrl.substring("jdbc:".length()));
        var command = new ArrayList<String>();
        command.add(Path.of(ManagedV2Databases.required("LONGO_POSTGRES_BIN"), program).toString());
        command.addAll(List.of("--host", address.getHost(), "--port", Integer.toString(address.getPort()),
                "--username", ManagedV2Databases.required("LONGO_MANAGED_V2_SOURCE_USER"), "--no-password",
                "--no-owner", "--no-privileges", "--dbname", address.getPath().substring(1)));
        if (program.equals("pg_dump")) {
            command.addAll(List.of("--format=custom", "--file", dump.toAbsolutePath().toString()));
        } else if (program.equals("pg_restore")) {
            command.addAll(List.of("--exit-on-error", dump.toAbsolutePath().toString()));
        } else {
            throw new IllegalArgumentException("Only the two explicit backup tools are permitted");
        }
        var builder = new ProcessBuilder(command).redirectErrorStream(true)
            .redirectOutput(artifacts.resolve(program + ".log").toFile());
        builder.environment().put("PGPASSWORD", ManagedV2Databases.required("LONGO_MANAGED_V2_SOURCE_PASSWORD"));
        Process process = builder.start();
        try {
            assertThat(process.waitFor(60, TimeUnit.SECONDS)).as(program + " completed").isTrue();
            assertThat(process.exitValue()).as(program + " log: " + artifacts.resolve(program + ".log")).isZero();
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertThat(process.waitFor(10, TimeUnit.SECONDS)).as("Owned backup command stopped").isTrue();
            }
        }
    }

    private static void isolateRestoreSource(String sourceUrl) throws Exception {
        URI source = URI.create(sourceUrl.substring("jdbc:".length()));
        String name = source.getPath().substring(1);
        if (!name.matches("cfa_e18_restore_source_[a-z0-9]+")) {
            throw new IllegalArgumentException("Only this explicitly named drill source may be fenced");
        }
        var admin = ManagedV2Databases.connection(ManagedV2Databases.required("LONGO_RECOVERY_ADMIN_URL"),
                ManagedV2Databases.required("LONGO_RECOVERY_ADMIN_USER"),
                ManagedV2Databases.required("LONGO_RECOVERY_ADMIN_PASSWORD"));
        try (var connection = admin.getConnection(); var statement = connection.createStatement()) {
            statement.execute("ALTER DATABASE " + name + " ALLOW_CONNECTIONS false");
            try (var stop = connection.prepareStatement("SELECT pg_terminate_backend(pid) FROM pg_stat_activity "
                    + "WHERE datname=? AND pid<>pg_backend_pid()")) {
                stop.setString(1, name);
                stop.execute();
            }
        }
    }

    void runRegisteredHostScenario(boolean configurationEnabled) throws Exception {
        boundaryDatabase(configurationEnabled ? "LONGO_MANAGED_V2_REGISTERED_CONFIGURED_TEST_URL"
                : "LONGO_MANAGED_V2_REGISTERED_TEST_URL");
        seedTarget();
        var target = new PostgresRefundAuthority(databases.targetBroker(), TARGET, ACCOUNT, SOURCE.authorityId(),
                new PostgresRefundAuthority.TargetAccess("orders", "refund-slot", "credentials", "refund-logical",
                        "refund-target"), targetProtection, 10, databases.binding());
        BusinessKey request = new BusinessKey(TARGET.authorityId(), TARGET.tenantId(), TARGET.applicationId(), "refund",
                "registered-original-request");
        TargetResource resource = TargetResource.order(TARGET.authorityId(), TARGET.tenantId(), TARGET.applicationId(),
                ACCOUNT, "orders", "order");
        assertThat(target
            .createRefundRequest(actor(A), request, resource,
                    new RefundParameters("order", 100, ManagedV2Fixture.INITIAL_ORDER_VERSION))
            .status())
            .isEqualTo(PostgresRefundAuthority.Status.CONFIRMED);
        try (var registered =
                new ManagedV2RegisteredFixture(databases.targetBroker(), target, SOURCE, TARGET, ACCOUNT, H)) {
            var assembly = registered.assembly;
            var baseProfile = profile(assembly.publication().releaseRef());
            var effective = configurationEnabled ? EffectiveProfile.withSessionUpdates(baseProfile, 4) : baseProfile;
            try (var serving = serve(assembly.runtime(), registered.publication, assembly.catalog(), effective)) {
                var a = serving.client("token-a", A);
                var b = serving.client("token-b", B);
                String parent = JSON.readTree(a.creationScope().bytes()).path("scope").asString();
                var created = a.command("registered-create",
                        new CreateSession(parent, A,
                                new CreateRequest(Optional.empty(), Optional.empty(), Optional.empty()),
                                Optional.empty()));
                SessionRef session = ((CommandReceipt.SessionCreated) created.result()).sessionRef();
                SessionBinding frozen = assertOriginalBinding(serving, session, created);
                assertOriginalSessionClosureRequired(serving, frozen);
                var submitted = a.command("registered-submit",
                        new Submit(session, A,
                                new SubmitRequest(new UserInput(List.of(MessageContent.text(
                                                        "Refund the original request exactly")),
                                                Optional.of(Map.of("refundRequestId", request.businessKey()))),
                                        Optional.empty(), OptionalLong.empty(), Optional.of(now().plusSeconds(300))),
                                Optional.empty()));
                TurnRef turn = ((CommandReceipt.TurnAccepted) submitted.result()).turnRef();
                InteractionRef interaction = awaitInteraction(turn);
                grants.add(interaction);
                var view = ObservationReader
                    .interaction(get(serving.uri(), "token-b", session.scope(), path(interaction)).body())
                    .interaction();
                assertThat(registered.fixture.readExecutions()).isOne();
                var response = new Respond(interaction, B,
                        new RespondRequest(view.revision(), new Approve(view.preparedCallRef())), Optional.empty());
                var approved = b.command("registered-response", response);
                awaitSql("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'",
                        turn.turnId());
                PreparedCall prepared;
                try (var c = database.getConnection()) {
                    prepared = PreparedCall.read(PostgresSessionMaterials.read(c, serving.settings(),
                                    view.preparedCallRef(), PreparedCall.SCHEMA), view.preparedCallRef());
                }
                var receipt = target.queryRefund(prepared.operation(), resource, H).value().orElseThrow();
                assertThat(receipt.dispatch().sessionBindingRef()).isEqualTo(frozen.digest());
                var credential = receipt.dispatch().credentialResolution();
                assertThat(credential.resolvedAccountId()).isEqualTo(ACCOUNT);
                assertThat(credential.targetAuthorityId()).isEqualTo(TARGET.authorityId());
                assertThat(credential.credentialSlot()).isEqualTo("refund-slot");
                assertThat(credential.logicalCredentialId()).isEqualTo("refund-logical");
                assertThat(credential.resolvedAt()).isAfterOrEqualTo(approved.acceptedAt());
                assertThat(credential.resolvedAt()).isBeforeOrEqualTo(now());
                assertOneRefund();
                assertThat(count("SELECT count(*) FROM cfa_durable_command WHERE kind='RESPOND'")).isOne();
                assertThat(
                        count(
                                "SELECT count(*) FROM cfa_durable_inbox WHERE approval_fact_ref IS NOT NULL AND native_"
                                + "adoption_evidence_ref IS NOT NULL AND close_basis='ADOPTED'"))
                    .isOne();
                assertRecoveredToolOutput(a, turn, receipt.receipt().digest());
                assertRegisteredMaterializations(serving, turn, registered);
                assertThat(assertOriginalBinding(serving, session, created).bytes()).containsExactly(frozen.bytes());
                assertThat(serving.service().readiness().unhealthyDomains()).isZero();
                // Revocation prohibits further use but cannot change original admission or target truth.
                registered.revokeRuntimeQualification();
                assertThatThrownBy(() -> assembly
                    .host()
                    .verifySessionBinding(frozen, registered.fixture.deployment.executionRegistration().orElseThrow()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Runtime qualification is unavailable or not active");
                assertThat(CommandReceiptCodec.encode(b.command("registered-response", response)).bytes())
                    .containsExactly(CommandReceiptCodec.encode(approved).bytes());
                assertOneRefund();
                assertThat(count("SELECT count(*) FROM cfa_refund.refund_receipt")).isOne();
            }
        }
    }

    /**
     * Original-root integrity oracle over a real CREATE, restored before the actual HTTP work starts.
     */
    private static void assertOriginalSessionClosureRequired(Serving serving, SessionBinding original) throws Exception {
        String digest = original.resourceBindings().get("orders").resolverContractRef().substring(7);
        long blobs = count("SELECT count(*) FROM cfa_durable_content WHERE tenant=? AND digest=?", NAMESPACE, digest);
        assertThat(blobs).isOne();
        try {
            try (var c = database.getConnection();
                    var q = c.prepareStatement(
                            "DELETE FROM cfa_durable_material_root WHERE scope_ref=? AND owner_kind='SESSION' AND "
                            + "owner_id=? AND tenant=? AND digest=? AND schema_id='opaque-bytes/v1'")) {
                q.setString(1, original.sessionRef().scope());
                q.setString(2, original.sessionRef().sessionId());
                q.setString(3, NAMESPACE);
                q.setString(4, digest);
                assertThat(q.executeUpdate()).isOne();
            }
            assertThatThrownBy(() -> {
                try (var c = database.getConnection()) {
                    PostgresSessionBindings.read(c, serving.settings(), DOMAIN, original.sessionRef());
                }
            })
                .isInstanceOfSatisfying(SessionAuthorityException.class, error -> assertThat(error.reason())
                    .isEqualTo(
                            SessionAuthorityException.Reason.INTEGRITY_FAILURE));
            assertThat(count("SELECT count(*) FROM cfa_durable_content WHERE tenant=? AND digest=?", NAMESPACE, digest))
                .isEqualTo(blobs);
            assertThat(
                    count("SELECT count(*) FROM cfa_durable_material_root WHERE scope_ref=? AND owner_kind='SESSION' "
                            + "AND digest=?", original.sessionRef().scope(), digest))
                .isZero();
            assertThat(count("SELECT count(*) FROM cf_durable_effect")).isZero();
        } finally {
            try (var c = database.getConnection();
                    var q = c.prepareStatement(
                            "INSERT INTO cfa_durable_material_root(scope_ref,owner_kind,owner_id,tenant,digest,schema_"
                            + "id) VALUES(?,'SESSION',?,?,?,'opaque-bytes/v1')")) {
                q.setString(1, original.sessionRef().scope());
                q.setString(2, original.sessionRef().sessionId());
                q.setString(3, NAMESPACE);
                q.setString(4, digest);
                assertThat(q.executeUpdate()).isOne();
            }
        }
        try (var c = database.getConnection()) {
            assertThat(PostgresSessionBindings.read(c, serving.settings(), DOMAIN, original.sessionRef()).bytes())
                .containsExactly(original.bytes());
        }
    }

    private static void assertRegisteredMaterializations(Serving serving, TurnRef turn,
            ManagedV2RegisteredFixture registered) throws Exception {
        var store = new PostgresDurableEvidenceStore(database, NAMESPACE,
                5, serving.settings().materialProtection());
        var documents = new EvidenceDocuments(store);
        int observed = 0;
        try (var c = database.getConnection();
                var q = c.prepareStatement(
                        "SELECT r.request_digest,r.result_digest,r.effect_id,r.run_id,s.configuration_ref FROM cfa_durable_receipt r "
                        + "JOIN cfa_durable_submission s ON s.run_id::text=r.run_id WHERE s.turn_id=? AND r."
                        + "operation='materialize'")) {
            q.setString(1, turn.turnId());
            try (var rows = q.executeQuery()) {
                while (rows.next()) {
                    var observation = documents.read(rows.getString(2),
                            DurableAgentProcessActions.Observation.class);
                    assertThat(observation.materializationRuntimeRef()).isNotNull();
                    var source = JSON.readTree(PostgresSessionMaterials.read(c, serving.settings(),
                            observation.materializationRuntimeRef(), "cfa.materialization-runtime/1"));
                    String configuration = rows.getString(5);
                    assertThat(source.has("configurationRef")).isEqualTo(configuration != null);
                    if (configuration != null) {
                        assertThat(source.path("configurationRef").asString()).isEqualTo("sha256:" + configuration);
                    }
                    assertThat(source.path("requestFrameRef").asString()).isEqualTo("sha256:" + rows.getString(1));
                    assertThat(source.path("effectId").asString()).isEqualTo(rows.getString(3));
                    assertThat(source.path("runId").asString()).isEqualTo(rows.getString(4));
                    assertThat(source.path("descriptorRef").asString()).isEqualTo(registered.measured
                        .descriptor()
                        .digest());
                    assertThat(source.path("compatibilityRef").asString()).isEqualTo(registered.compatibility.digest());
                    var attestation = RuntimeAttestation.read(PostgresSessionMaterials.read(c, serving.settings(),
                                    source.path("attestationRef").asString(), RuntimeAttestation.SCHEMA),
                            source.path("attestationRef").asString());
                    assertThat(attestation.observedAt()).isBeforeOrEqualTo(observation.observedAt());
                    assertThat(
                            count("SELECT count(*) FROM cfa_durable_material_root WHERE scope_ref=? AND owner_"
                                    + "kind='TURN' AND owner_id=? AND digest=?", turn.sessionRef().scope(),
                                    turn.turnId(), observation.materializationRuntimeRef().substring(7)))
                        .isOne();
                    assertOriginalMaterializationConfiguration(serving, turn, registered, rows.getString(1),
                            rows.getString(3), "sha256:" + rows.getString(2), observation, source);
                    observed++;
                }
            }
        }
        assertThat(observed).isGreaterThanOrEqualTo(3);
    }

    /**
     * Real source receipts/admission remain untouched. Only a new malformed association and its
     * TURN root are retained in this dedicated test database, so canonical bytes alone cannot
     * supply or remove the original configuration authority.
     */
    private static void assertOriginalMaterializationConfiguration(Serving serving, TurnRef turn,
            ManagedV2RegisteredFixture registered, String requestRef, String effectId, String observationRef,
            DurableAgentProcessActions.Observation original, JsonNode source) throws Exception {
        var input = new io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation(
                original.frame().agentRunId(), requestRef, "STEP",
                com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan.manual(), Map.of());
        var runtime = registered.assembly.runtime();
        runtime.verifyMaterialization(input, effectId, observationRef, original);
        Map<String, Object> fields = JSON.readValue(JSON.writeValueAsBytes(source), Map.class);
        List<Map<String, Object>> malformed = new ArrayList<>();
        var changedPresence = new LinkedHashMap<>(fields);
        if (changedPresence.remove("configurationRef") == null) {
            changedPresence.put("configurationRef", "sha256:" + "0".repeat(64));
        }
        malformed.add(changedPresence);
        if (fields.containsKey("configurationRef")) {
            var wrongConfiguration = new LinkedHashMap<>(fields);
            assertThat(fields.get("configurationRef")).isNotEqualTo("sha256:" + "0".repeat(64));
            wrongConfiguration.put("configurationRef", "sha256:" + "0".repeat(64));
            malformed.add(wrongConfiguration);
        }
        var obsolete = new LinkedHashMap<>(fields);
        obsolete.put("schema", "cfa.materialization-runtime/2");
        malformed.add(obsolete);
        long receipts = count("SELECT count(*) FROM cfa_durable_receipt");
        for (var candidate : malformed) {
            byte[] bytes = io.github.ohyusu.longo.api.wire.InternalMaterialCodec.encode(candidate, 16_384).bytes();
            String ref;
            try (var c = database.getConnection()) {
                c.setAutoCommit(false);
                ref = PostgresSessionMaterials.retain(c, serving.settings(), turn.sessionRef().scope(), "TURN",
                        turn.turnId(), "cfa.materialization-runtime/1", bytes);
                c.commit();
            }
            var altered = new DurableAgentProcessActions.Observation(original.frame(), original.observedAt(), ref);
            assertThatThrownBy(() -> runtime.verifyMaterialization(input, effectId, observationRef, altered))
                .isInstanceOf(IllegalStateException.class);
        }
        assertThat(count("SELECT count(*) FROM cfa_durable_receipt")).isEqualTo(receipts);
        runtime.verifyMaterialization(input, effectId, observationRef, original);
    }

    @Test
    void exactHumanApprovalExecutesOneNativeRefundAndRestoresOriginalScopeAndReceipts() throws Exception {
        selectDatabases(normalDatabases);
        runScenario(false);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_V2_ACK_TEST_URL", matches = ".+")
    void committedRefundWithLostAcknowledgementStaysUnknownUntilOriginalReceiptReconciliation() throws Exception {
        assertThat(System.getenv("LONGO_MANAGED_V2_ACK_TEST_URL")).isNotEqualTo(System.getenv("LONGO_MANAGED_V2_TEST_URL"));
        selectDatabases(ManagedV2Databases.open("LONGO_MANAGED_V2_ACK_TEST_URL"));
        migrateFreshScenario();
        runScenario(true);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_V2_COMMITTED_KEY_TEST_URL", matches = ".+")
    void changedParametersForCommittedBusinessKeyAreKnownPreparationRejectionWithoutAnotherWrite() throws Exception {
        boundaryDatabase("LONGO_MANAGED_V2_COMMITTED_KEY_TEST_URL");
        runScenario(false, ApprovalBoundary.COMMITTED_KEY_CONFLICT);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_V2_REVISED_PROPOSAL_TEST_URL", matches = ".+")
    void rejectedProposalDoesNotClaimBusinessKeyAgainstALaterPublishedIntent() throws Exception {
        boundaryDatabase("LONGO_MANAGED_V2_REVISED_PROPOSAL_TEST_URL");
        runScenario(false, ApprovalBoundary.REJECT_THEN_REVISED);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_V2_REJECT_TEST_URL", matches = ".+")
    void rejectedApprovalIsAppliedButNeverDispatchesARefund() throws Exception {
        boundaryDatabase("LONGO_MANAGED_V2_REJECT_TEST_URL");
        runScenario(false, ApprovalBoundary.REJECT);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_V2_RACE_TEST_URL", matches = ".+")
    void differentResponseKeysCompeteForOneNativeDecisionAndOneRefund() throws Exception {
        boundaryDatabase("LONGO_MANAGED_V2_RACE_TEST_URL");
        runScenario(false, ApprovalBoundary.DISTINCT_KEYS);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_V2_REVOKE_TEST_URL", matches = ".+")
    void approvedWriteStillChecksCurrentTargetPermissionBeforeMutation() throws Exception {
        boundaryDatabase("LONGO_MANAGED_V2_REVOKE_TEST_URL");
        runScenario(false, ApprovalBoundary.REVOKED_BEFORE_DISPATCH);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_V2_REVOKE_H_TEST_URL", matches = ".+")
    void approvedWriteStillChecksCurrentExecutorPermissionBeforeMutation() throws Exception {
        boundaryDatabase("LONGO_MANAGED_V2_REVOKE_H_TEST_URL");
        runScenario(false, ApprovalBoundary.EXECUTOR_REVOKED_BEFORE_DISPATCH);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_V2_EXPIRE_TEST_URL", matches = ".+")
    void nativeApprovalDeadlineExpiresAndLateApprovalCannotCreateAWrite() throws Exception {
        boundaryDatabase("LONGO_MANAGED_V2_EXPIRE_TEST_URL");
        runScenario(false, ApprovalBoundary.EXPIRED_WITHOUT_RESPONSE);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_V2_CANCEL_WAIT_TEST_URL", matches = ".+")
    void cancellingWhileAwaitingApprovalClosesOriginalWaitWithoutDispatchingAWrite() throws Exception {
        boundaryDatabase("LONGO_MANAGED_V2_CANCEL_WAIT_TEST_URL");
        runScenario(false, ApprovalBoundary.CANCEL_WHILE_WAITING);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_V2_RETENTION_TEST_URL", matches = ".+")
    void consumedNativeOccurrencesPreserveManagedEvidenceAndUnacknowledgedRun() throws Exception {
        boundaryDatabase("LONGO_MANAGED_V2_RETENTION_TEST_URL");
        runScenario(false, ApprovalBoundary.CONSUMED_RETENTION);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_V2_EFFECTS_TEST_URL", matches = ".+")
    void effectEvidenceRequiresCurrentTargetDisclosureAndInvalidatesOldViews() throws Exception {
        boundaryDatabase("LONGO_MANAGED_V2_EFFECTS_TEST_URL");
        runScenario(false, ApprovalBoundary.EFFECT_DISCLOSURE);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_V2_READ_DISCLOSURE_TEST_URL", matches = ".+")
    void readOnlyTargetDataRequiresCurrentDisclosureWithoutAnyWriteProposal() throws Exception {
        boundaryDatabase("LONGO_MANAGED_V2_READ_DISCLOSURE_TEST_URL");
        var target = new PostgresRefundAuthority(databases.targetBroker(), TARGET, ACCOUNT, SOURCE.authorityId(),
                new PostgresRefundAuthority.TargetAccess("orders", "refund-slot", "credentials", "refund-logical",
                        "refund-target"), targetProtection, 10, databases.binding());
        var delayed = new DeferredHost();
        var runtime = new PostgresManagedRefundRuntime(delayed, target);
        var fixture = new ManagedV2Fixture(databases.targetBroker(), TARGET, ACCOUNT, H, runtime);
        var publication = new ManagedV2Publication();
        publication.prepare(fixture);
        var profile = profile(publication.manifest().digest());
        seedTarget(false);
        var key = new BusinessKey(TARGET.authorityId(), TARGET.tenantId(), TARGET.applicationId(), "refund",
                "read-only-request");
        var resource = TargetResource.order(TARGET.authorityId(), TARGET.tenantId(), TARGET.applicationId(), ACCOUNT,
                "orders", "order");
        // READ authority is resource-only and is checked before creating any business request.
        assertReadResourceAuthority(target, resource);
        // This separate request is used only to verify H's recovery access (UNKNOWN, never DENIED).
        var parameters = new RefundParameters("order", 100, ManagedV2Fixture.INITIAL_ORDER_VERSION);
        assertThat(target.createRefundRequest(actor(A), key, resource, parameters).status())
            .isEqualTo(PostgresRefundAuthority.Status.CONFIRMED);
        var semantics = ((PgWriteToolBinding) publication.manifest().toolBindings().get("refund"))
            .businessSemantics()
            .content()
            .digest();
        var originalRequest = new BusinessOperationIdentity(key, new RefundIntent(key, resource, parameters, semantics).digest());
        try (var host = new ManagedV2Host(publication, profile, SOURCE, TARGET, H, ACCOUNT,
                fixture.deployment.runtime().generation())) {
            var published = host.register(fixture);
            var catalog = ManagedReleaseCatalog.of(List.of(published));
            delayed.bind(host);
            TurnRef neverAllowed;
            TurnRef laterRevoked;
            try (var serving = serve(runtime, publication, catalog, profile);
                    var typed = typedClient(serving, "token-a", A)) {
                var disclosureReader = new TrustedOwner(A, principal(A,
                        "owner-a", EnumSet.allOf(SessionPrincipal.Permission.class))
                    .ownerBindingRef(), action -> true);
                String legacyTargetView = target.disclosureViewRef(actor(A)).value().orElseThrow();
                String currentReadPolicyView = runtime.viewRef(disclosureReader);
                assertThat(currentReadPolicyView).isNotEqualTo(legacyTargetView);
                assertThat(runtime.viewRef(disclosureReader)).isEqualTo(currentReadPolicyView);
                neverAllowed = submitReadOnlyTurn(serving, host, "never-disclosed");
                assertReadOnlySource(neverAllowed);
                var originalMaterial = readOnlyToolMaterial(neverAllowed, serving.settings());
                assertThat(new String(originalMaterial.bytes(), StandardCharsets.UTF_8))
                    .contains("refundableMinor", "500", "version", "7");
                try (var handle = typed.session(neverAllowed.sessionRef())) {
                    assertDeniedReadView(handle, neverAllowed);
                    assertThatThrownBy(() -> awaitTyped(handle.content(PublicMaterialRef.of(originalMaterial.digest(),
                                    PublicMaterialRef.Kind.TOOL_RESULT, originalMaterial.bytes().length),
                            ContentReadOptions.of(16_384))))
                        .isInstanceOfSatisfying(ReadFailure.class, failure -> assertReadCode(failure, "NOT_FOUND"));
                }
                assertThat(fixture.readExecutions()).isOne();
                assertThat(target.queryRefund(originalRequest, resource, H).status()).isEqualTo(
                        PostgresRefundAuthority.Status.UNKNOWN);
                var granted =
                        target.setPermission(ADMIN, actor(A), PostgresRefundAuthority.Action.REFUND_DISCLOSE, null, true,
                                0);
                assertThat(granted.status()).isEqualTo(PostgresRefundAuthority.Status.CONFIRMED);
                assertThat(granted.value()).contains(1L);
                laterRevoked = submitReadOnlyTurn(serving, host, "disclosed-then-revoked");
                assertReadOnlySource(laterRevoked);
                try (var handle = typed.session(laterRevoked.sessionRef())) {
                    var prior = awaitTyped(handle.turn(laterRevoked));
                    assertThat(prior.turn().effects().knownApplied()).isOne();
                    var oldEffects = EffectCursor.first(prior);
                    var effectPage = awaitTyped(handle.effects(oldEffects, PageReadLimits.maximum()));
                    assertThat(effectPage.items()).hasSize(1);
                    assertThat(effectPage.items().get(0).effectKind()).isEqualTo(EffectObservation.EffectKind.READ);
                    var evidenceRef = PublicMaterialRef.of(effectPage.items().get(0).evidenceRefs().get(0),
                            PublicMaterialRef.Kind.EFFECT_EVIDENCE);
                    assertThat(awaitTyped(handle.content(evidenceRef, ContentReadOptions.of(16_384))))
                        .isInstanceOf(PublicContent.EffectEvidence.class);
                    var oldOutputs = OutputCursor.first(prior);
                    var outputPage = awaitTyped(handle.outputs(oldOutputs, PageReadLimits.maximum()));
                    assertThat(outputPage.nextPageRef()).isEmpty();
                    assertThat(outputPage.items()).hasSize(3);
                    List<PublicMaterialRef> outputRefs =
                            outputPage.items().stream().map(PublicMaterialRef::from).toList();
                    var originalRead = readOnlyToolMaterial(laterRevoked, serving.settings());
                    assertThat(outputRefs).anySatisfy(ref -> assertThat(ref.digest()).isEqualTo(originalRead.digest()));
                    for (var ref : outputRefs) {
                        awaitTyped(handle.content(ref, ContentReadOptions.of(16_384)));
                    }
                    var oldSnapshot = awaitTyped(handle.snapshot());
                    var oldTurns = SnapshotPageRef.first(oldSnapshot, SnapshotPageRef.Collection.TURNS);
                    awaitTyped(handle.snapshotPage(oldTurns));
                    var revoked =
                            target.setPermission(ADMIN, actor(A), PostgresRefundAuthority.Action.REFUND_DISCLOSE, null,
                                    false, 1);
                    assertThat(revoked.status()).isEqualTo(PostgresRefundAuthority.Status.CONFIRMED);
                    assertThat(revoked.value()).contains(2L);
                    assertThatThrownBy(() -> awaitTyped(handle.effects(oldEffects, PageReadLimits.maximum())))
                        .isInstanceOfSatisfying(ReadFailure.class, failure -> assertReadCode(failure, "VIEW_CHANGED"));
                    assertThatThrownBy(() -> awaitTyped(handle.outputs(oldOutputs, PageReadLimits.maximum())))
                        .isInstanceOfSatisfying(ReadFailure.class, failure -> assertReadCode(failure, "VIEW_CHANGED"));
                    assertThatThrownBy(() -> awaitTyped(handle.snapshotPage(oldTurns)))
                        .isInstanceOfSatisfying(ReadFailure.class, failure -> assertReadCode(failure, "VIEW_CHANGED"));
                    assertThatThrownBy(() -> awaitTyped(handle.content(evidenceRef, ContentReadOptions.of(16_384))))
                        .isInstanceOfSatisfying(ReadFailure.class, failure -> assertReadCode(failure, "NOT_FOUND"));
                    for (var ref : outputRefs) {
                        assertThatThrownBy(() -> awaitTyped(handle.content(ref, ContentReadOptions.of(16_384))))
                            .isInstanceOfSatisfying(ReadFailure.class, failure -> assertReadCode(failure, "NOT_FOUND"));
                    }
                    assertDeniedReadView(handle, laterRevoked);
                    var freshSnapshot = awaitTyped(handle.snapshot());
                    assertThat(
                            awaitTyped(handle.snapshotPage(SnapshotPageRef.first(freshSnapshot,
                                    SnapshotPageRef.Collection.TURNS))))
                        .isInstanceOfSatisfying(SnapshotPage.Turns.class, page -> {
                            assertThat(page.items()).hasSize(1);
                            assertThat(page.items().get(0).outputs().count()).isZero();
                            assertThat(page.items().get(0).effects().knownApplied()).isZero();
                        });
                }
                assertThat(fixture.readExecutions()).isEqualTo(2);
                assertThat(target.authorizeReadDisclosure(resource, H).status()).isEqualTo(
                        PostgresRefundAuthority.Status.CONFIRMED);
                assertThat(target.authorizeReadDisclosure(resource, actor(A)).status())
                    .isEqualTo(PostgresRefundAuthority.Status.DENIED);
                assertThat(target.queryRefund(originalRequest, resource, H).status()).isEqualTo(
                        PostgresRefundAuthority.Status.UNKNOWN);
                assertThat(count("SELECT refundable_minor FROM cfa_refund.orders WHERE order_id='order'")).isEqualTo(
                        500);
                assertThat(count("SELECT version FROM cfa_refund.orders WHERE order_id='order'"))
                    .isEqualTo(ManagedV2Fixture.INITIAL_ORDER_VERSION);
                assertThat(count("SELECT count(*) FROM cfa_refund.refund")).isZero();
                assertThat(count("SELECT count(*) FROM cfa_refund.refund_receipt")).isZero();
                assertThat(count("SELECT count(*) FROM cfa_durable_session_effect_revision WHERE effect_kind='WRITE'")).isZero();
                assertThat(
                        count("SELECT count(*) FROM cfa_durable_material_root WHERE schema_id=?", PreparedCall.SCHEMA)).isZero();
                assertThat(serving.service().readiness().unhealthyDomains()).isZero();
            }
            // Read the same retained Sessions through the internal authority after the serving owner closes.
            // No worker is started; this is not another executor or a replacement source of history.
            var recoveryRuntime = new PostgresManagedRefundRuntime(host, target);
            var recoveryFixture = new ManagedV2Fixture(databases.targetBroker(), TARGET, ACCOUNT, H, recoveryRuntime);
            var recoveryCatalog = ManagedReleaseCatalog.of(List.of(host.register(recoveryFixture)));
            var settings = contractSettings(recoveryRuntime, publication, recoveryCatalog, profile);
            var principal = principal(A, "owner-a", EnumSet.allOf(SessionPrincipal.Permission.class));
            var reader = new TrustedOwner(A, principal.ownerBindingRef(), action -> true);
            try (var application = new PostgresDurableAgentApplication(database, DOMAIN, inboxKey, recoveryCatalog,
                    publication.applicationArtifactDigest(),
                    new PostgresDurableAgentApplication.Settings(100, 32, 16, Duration.ofMillis(20)),
                    config -> config
                        .runtimeMode(ProcessRuntimeMode.INTERPRETED)
                        .worker(
                                new DurableProcessEngineConfig.Worker(false, null, Duration.ofSeconds(3),
                                        Duration.ofMillis(20), Duration.ofMillis(100), 10000, 32, 1, 1, 1)), settings,
                    recoveryRuntime)) {
                for (TurnRef turn : List.of(neverAllowed, laterRevoked)) {
                    var value = application.sessionAuthority().turn(reader, turn);
                    assertThat(value.result()).isEmpty();
                    assertThat(value.sourceResult()).isEmpty();
                    assertThatThrownBy(() -> application.sessionAuthority().history(reader, turn.sessionRef(), 100))
                        .isInstanceOfSatisfying(SessionAuthorityException.class, failure -> assertThat(failure.reason())
                            .isEqualTo(
                                    SessionAuthorityException.Reason.NOT_FOUND));
                }
                assertThat(recoveryFixture.readExecutions()).isZero();
            }
        }
    }

    private static void assertReadResourceAuthority(PostgresRefundAuthority target, TargetResource resource) {
        var executor = target.authorizeReadDisclosure(resource, H);
        assertThat(executor.status()).isEqualTo(PostgresRefundAuthority.Status.CONFIRMED);
        assertThat(executor.value()).contains(true);
        var owner = target.authorizeReadDisclosure(resource, actor(A));
        assertThat(owner.status()).isEqualTo(PostgresRefundAuthority.Status.DENIED);
        assertThat(owner.value()).isEmpty();
        for (TargetResource outside :
                List.of(TargetResource.order("other-authority", resource.tenantId(), resource.applicationId(),
                                resource.accountId(), resource.namespace(), resource.resourceId()),
                        TargetResource.order(resource.targetAuthorityId(), "other-tenant", resource.applicationId(),
                                resource.accountId(), resource.namespace(), resource.resourceId()),
                        TargetResource.order(resource.targetAuthorityId(), resource.tenantId(), "other-application",
                                resource.accountId(), resource.namespace(), resource.resourceId()),
                        TargetResource.order(resource.targetAuthorityId(), resource.tenantId(), resource.applicationId(),
                                "other-account", resource.namespace(), resource.resourceId()),
                        TargetResource.order(resource.targetAuthorityId(), resource.tenantId(), resource.applicationId(),
                                resource.accountId(), "other-namespace", resource.resourceId()))) {
            assertThatThrownBy(() -> target.authorizeReadDisclosure(outside, H)).isInstanceOf(
                    IllegalArgumentException.class);
        }
    }

    private static void assertDeniedReadView(SessionHandle owner, TurnRef turn) throws Exception {
        var current = awaitTyped(owner.turn(turn));
        assertThat(current.turn().progress().state()).isEqualTo(TurnView.Progress.State.TERMINAL);
        assertThat(current.turn().outputs().count()).isZero();
        assertThat(current.turn().effects().coverage()).isEqualTo(TurnView.EffectCollection.Coverage.PARTIAL);
        assertThat(current.turn().effects().knownApplied()).isZero();
        assertThat(awaitTyped(owner.outputs(OutputCursor.first(current), PageReadLimits.maximum())).items()).isEmpty();
        assertThat(awaitTyped(owner.effects(EffectCursor.first(current), PageReadLimits.maximum())).items()).isEmpty();
    }

    private static TurnRef submitReadOnlyTurn(Serving serving, ManagedV2Host host, String suffix) throws Exception {
        var owner = serving.client("token-a", A);
        String parent = JSON.readTree(owner.creationScope().bytes()).path("scope").asString();
        var created = owner.command("read-only-create-" + suffix,
                new CreateSession(parent, A, new CreateRequest(Optional.empty(), Optional.empty(), Optional.empty()),
                        Optional.empty()));
        var session = ((CommandReceipt.SessionCreated) created.result()).sessionRef();
        assertOriginalBinding(serving, session, created);
        var submitted = owner.command("read-only-submit-" + suffix,
                new Submit(session, A,
                        new SubmitRequest(new UserInput(List.of(MessageContent.text(ManagedV2Fixture.READ_ONLY_INPUT)),
                                        Optional.empty()), Optional.empty(), OptionalLong.empty(),
                                Optional.of(now().plusSeconds(300))), Optional.empty()));
        var turn = ((CommandReceipt.TurnAccepted) submitted.result()).turnRef();
        awaitSql("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'", turn.turnId());
        return turn;
    }

    private static void assertReadOnlySource(TurnRef turn) throws Exception {
        assertThat(count("SELECT count(*) FROM cfa_durable_inbox WHERE turn_id=?", turn.turnId())).isZero();
        assertThat(count("SELECT interaction_created_count FROM cfa_durable_submission WHERE turn_id=?", turn.turnId()))
            .isZero();
        assertThat(
                count("SELECT count(*) FROM cfa_durable_receipt r JOIN cfa_durable_submission s ON s.run_id::text=r.run_id "
                        + "WHERE s.turn_id=? AND r.operation='tool'", turn.turnId()))
            .isOne();
        assertThat(
                count("SELECT count(*) FROM cf_durable_effect e JOIN cfa_durable_submission s ON s.run_id=e.run_id "
                        + "WHERE s.turn_id=? AND e.element_id='tool'", turn.turnId()))
            .isOne();
    }

    private static CanonicalMaterial readOnlyToolMaterial(TurnRef turn,
            SessionContractSettings settings) throws Exception {
        var store = new PostgresDurableEvidenceStore(database,
                settings.storageNamespaceRef(), 5, settings.materialProtection());
        var documents = new EvidenceDocuments(store);
        try (var c = database.getConnection();
                var query = c.prepareStatement(
                        "SELECT r.result_digest FROM cfa_durable_receipt r "
                        + "JOIN cfa_durable_submission s ON s.run_id::text=r.run_id "
                        + "WHERE s.turn_id=? AND r.tenant=? AND r.operation='tool'")) {
            query.setString(1, turn.turnId());
            query.setString(2, settings.storageNamespaceRef());
            try (var rows = query.executeQuery()) {
                assertThat(rows.next()).isTrue();
                var observation = documents.read(rows.getString(1),
                        DurableAgentProcessActions.Observation.class);
                var result = AgentObservationCodec.decodeToolResult(observation
                    .frame()
                    .currentToolResult());
                assertThat(result.outcome()).isEqualTo(
                        ToolResult.Outcome.SUCCEEDED);
                assertThat(rows.next()).isFalse();
                return PublicContentCodec.toolResultPayload(result.payload());
            }
        }
    }

    private static void exerciseEffectDisclosure(Serving serving, PostgresRefundAuthority target, PreparedCall prepared,
            PostgresRefundAuthority.Receipt receipt, TurnRef turn) throws Exception {
        try (var typedA = typedClient(serving, "token-a", A);
                var typedB = typedClient(serving, "token-b", B);
                var owner = typedA.session(turn.sessionRef());
                var approver = typedB.session(turn.sessionRef())) {
            var original = awaitTyped(owner.turn(turn));
            assertThat(original.turn().effects().knownApplied()).isEqualTo(2);
            assertThat(original.turn().effects().knownNotApplied()).isZero();
            assertThat(original.turn().effects().unknown()).isZero();
            EffectCursor oldCursor = EffectCursor.first(original);
            var firstPage = awaitTyped(owner.effects(oldCursor, PageReadLimits.maximum()));
            List<EffectObservation> observations = readAllEffects(owner, oldCursor, firstPage);
            assertThat(observations).hasSize(2);
            var reads = observations
                .stream()
                .filter(e -> e.effectKind() == EffectObservation.EffectKind.READ)
                .toList();
            var writes =
                    observations
                .stream()
                .filter(e -> e.effectKind() == EffectObservation.EffectKind.WRITE)
                .toList();
            assertThat(reads).hasSize(1);
            assertThat(writes).hasSize(1);
            EffectObservation read = reads.get(0), write = writes.get(0);
            assertThat(read.operationRef()).isNotEqualTo(write.operationRef());
            for (var observed : observations) {
                assertThat(observed.operationRef().scope()).isEqualTo(turn.sessionRef().scope());
                assertThat(observed.effectKnowledge()).isEqualTo(EffectObservation.EffectKnowledge.APPLIED);
                assertThat(observed.dispatchKnowledge()).isEqualTo(EffectObservation.DispatchKnowledge.ACKNOWLEDGED);
                assertThat(observed.evidenceRefs()).hasSize(1);
                var content = awaitTyped(owner.content(PublicMaterialRef.of(observed.evidenceRefs().get(0),
                                PublicMaterialRef.Kind.EFFECT_EVIDENCE), ContentReadOptions.of(16_384)));
                assertThat(content).isInstanceOf(PublicContent.EffectEvidence.class);
                var evidence = ((PublicContent.EffectEvidence) content).evidence();
                assertThat(evidence.operationRef()).isEqualTo(observed.operationRef());
                assertThat(evidence.effectKind()).isEqualTo(observed.effectKind());
                assertThat(evidence.effectKnowledge()).isEqualTo(observed.effectKnowledge());
                assertThat(evidence.dispatchKnowledge()).isEqualTo(observed.dispatchKnowledge());
                assertThat(evidence.basis())
                    .isEqualTo(
                            observed.effectKind() == EffectObservation.EffectKind.WRITE
                            ? EffectEvidence.Basis.TARGET_RECEIPT
                            : EffectEvidence.Basis.READ_RESULT);
                if (observed.effectKind() == EffectObservation.EffectKind.WRITE) {
                    assertThat(evidence.sourceRefs()).contains(receipt.receipt().digest());
                }
            }
            String evidenceRef = write.evidenceRefs().get(0);
            byte[] publicBytes = serving.client("token-a", A).material(turn.sessionRef().scope(), evidenceRef);
            var exact = ContentMaterials.readEffectEvidence(publicBytes, evidenceRef, publicBytes.length);
            assertThat(exact.evidence().sourceRefs()).contains(receipt.receipt().digest());
            assertThat(new String(publicBytes, StandardCharsets.UTF_8))
                .doesNotContain("\"finalParameters\"", "\"commandTrustRef\"", "\"approvalFactRef\"",
                        "\"dispatchEvidenceRef\"", "\"credential\"");
            // A source digest is a provenance reference, not a capability to read its private source.
            for (String privateRef :
                    List.of(prepared.digest(), receipt.receipt().digest(), receipt.dispatch().digest(),
                            receipt.receipt().approvalFactRef())) {
                assertThatThrownBy(() -> serving.client("token-a", A).material(turn.sessionRef().scope(), privateRef))
                    .isInstanceOfSatisfying(SessionClientException.class, failure -> assertThat(failure.status())
                        .isEqualTo(404));
            }
            assertThatThrownBy(() -> awaitTyped(approver.effects(oldCursor, PageReadLimits.maximum())))
                .isInstanceOfSatisfying(ReadFailure.class, failure -> assertReadCode(failure, "NOT_FOUND"));
            assertThatThrownBy(() -> awaitTyped(approver.content(PublicMaterialRef.of(evidenceRef,
                            PublicMaterialRef.Kind.EFFECT_EVIDENCE), ContentReadOptions.of(16_384))))
                .isInstanceOfSatisfying(ReadFailure.class, failure -> assertReadCode(failure, "NOT_FOUND"));
            OutputCursor oldOutputCursor = OutputCursor.first(original);
            List<PublicMaterialRef> derivedOutputs =
                    refundDerivedOutputs(owner, oldOutputCursor, receipt.receipt().digest());
            // The actual refund ToolResult and its assistant rendering.
            assertThat(derivedOutputs).hasSize(2);
            var oldSnapshot = awaitTyped(owner.snapshot());
            var oldTurns = SnapshotPageRef.first(oldSnapshot, SnapshotPageRef.Collection.TURNS);
            assertThat(awaitTyped(owner.snapshotPage(oldTurns)))
                .isInstanceOfSatisfying(SnapshotPage.Turns.class, page -> assertThat(page
                    .items()
                    .get(0)
                    .effects()
                    .knownApplied())
                    .isEqualTo(2));
            assertThat(awaitTyped(owner.effects(oldCursor, PageReadLimits.maximum()))).isEqualTo(firstPage);
            assertThat(
                    count("SELECT count(DISTINCT operation_id) FROM cfa_durable_session_effect_revision WHERE scope_"
                            + "id=? AND session_id=?", DOMAIN, turn.sessionRef().sessionId()))
                .isEqualTo(2);
            assertThat(
                    count("SELECT count(*) FROM cfa_durable_session_turn_effect WHERE scope_id=? AND session_id=? "
                            + "AND turn_id=?", DOMAIN, turn.sessionRef().sessionId(), turn.turnId()))
                .isEqualTo(2);
            var revoked =
                    target.setPermission(ADMIN, actor(A), PostgresRefundAuthority.Action.REFUND_DISCLOSE, null, false, 1);
            assertThat(revoked.status()).isEqualTo(PostgresRefundAuthority.Status.CONFIRMED);
            assertThat(revoked.value().orElseThrow()).isEqualTo(2L);
            assertThatThrownBy(() -> awaitTyped(owner.effects(oldCursor, PageReadLimits.maximum())))
                .isInstanceOfSatisfying(ReadFailure.class, failure -> assertReadCode(failure, "VIEW_CHANGED"));
            assertThatThrownBy(() -> awaitTyped(owner.snapshotPage(oldTurns)))
                .isInstanceOfSatisfying(ReadFailure.class, failure -> assertReadCode(failure, "VIEW_CHANGED"));
            assertThatThrownBy(() -> awaitTyped(owner.content(PublicMaterialRef.of(evidenceRef,
                            PublicMaterialRef.Kind.EFFECT_EVIDENCE), ContentReadOptions.of(16_384))))
                .isInstanceOfSatisfying(ReadFailure.class, failure -> assertReadCode(failure, "NOT_FOUND"));
            assertThatThrownBy(() -> awaitTyped(owner.outputs(oldOutputCursor, PageReadLimits.maximum())))
                .isInstanceOfSatisfying(ReadFailure.class, failure -> assertReadCode(failure, "VIEW_CHANGED"));
            for (var derived : derivedOutputs) {
                assertThatThrownBy(() -> awaitTyped(owner.content(derived, ContentReadOptions.of(16_384))))
                    .isInstanceOfSatisfying(ReadFailure.class, failure -> assertReadCode(failure, "NOT_FOUND"));
            }
            var current = awaitTyped(owner.turn(turn));
            assertThat(current.readCut().viewRef()).isNotEqualTo(original.readCut().viewRef());
            assertThat(current.turn().effects().coverage()).isEqualTo(TurnView.EffectCollection.Coverage.PARTIAL);
            assertThat(current.turn().effects().knownApplied()).isZero();
            assertThat(current.turn().effects().knownNotApplied()).isZero();
            assertThat(current.turn().effects().unknown()).isZero();
            assertThat(awaitTyped(owner.outputs(OutputCursor.first(current), PageReadLimits.maximum())).items()).isEmpty();
            EffectCursor currentCursor = EffectCursor.first(current);
            var remaining =
                    readAllEffects(owner, currentCursor, awaitTyped(owner.effects(currentCursor, PageReadLimits.maximum())));
            assertThat(remaining).isEmpty();
            var freshSnapshot = awaitTyped(owner.snapshot());
            assertThat(
                    awaitTyped(owner.snapshotPage(SnapshotPageRef.first(freshSnapshot, SnapshotPageRef.Collection.TURNS))))
                .isInstanceOfSatisfying(SnapshotPage.Turns.class, page -> {
                    assertThat(page.items()).hasSize(1);
                    assertThat(page.items().get(0).effects().coverage()).isEqualTo(
                            TurnView.EffectCollection.Coverage.PARTIAL);
                    assertThat(page.items().get(0).effects().knownApplied()).isZero();
                });
            // Current disclosure denial does not revoke H's distinct recovery authority or rewrite the committed result.
            var stillKnown = target.queryRefund(prepared.operation(), prepared.resource(), H);
            assertThat(stillKnown.status()).isEqualTo(PostgresRefundAuthority.Status.CONFIRMED);
            assertThat(stillKnown.value().orElseThrow().receipt().bytes()).containsExactly(receipt.receipt().bytes());
            assertOneRefund();
        }
    }

    private static List<PublicMaterialRef> refundDerivedOutputs(SessionHandle owner, OutputCursor cursor,
            String targetReceiptRef) throws Exception {
        List<PublicMaterialRef> derived = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        while (true) {
            assertThat(visited.add(cursor.token())).isTrue();
            var page = awaitTyped(owner.outputs(cursor, PageReadLimits.maximum()));
            for (var item : page.items()) {
                var ref = PublicMaterialRef.from(item);
                var content = awaitTyped(owner.content(ref, ContentReadOptions.of(16_384)));
                if (content instanceof PublicContent.ToolResult result && result
                            .payload()
                            .structuredJson()
                            .isPresent()
                        && targetReceiptRef.equals(JSON
                            .readTree(result.payload().structuredJson().orElseThrow())
                            .path("receiptRef")
                            .asString())) {
                    derived.add(ref);
                } else if (content instanceof PublicContent.Message message
                        && message
                            .content()
                            .stream()
                            .anyMatch(part -> part instanceof MessageContent.Text text
                                    && text.value().contains(targetReceiptRef))) {
                    derived.add(ref);
                }
            }
            var next = cursor.next(page);
            if (next.isEmpty()) {
                return List.copyOf(derived);
            }
            cursor = next.orElseThrow();
        }
    }

    private static void assertTypedInteractionRejection(Serving serving, InteractionRef interaction,
            io.github.ohyusu.longo.api.session.RespondRequest request, String key, String expectedCode)
            throws Exception {
        try (var client = typedClient(serving, "token-b", B);
                var handle = client.session(interaction.turnRef().sessionRef())) {
            var commandKey = CommandKey.of(key);
            var reply = handle
                .respond(interaction, request, commandKey)
                .toCompletableFuture()
                .get(15, TimeUnit.SECONDS);
            assertThat(reply).isInstanceOf(CommandReply.Rejected.class);
            var rejected = (CommandReply.Rejected<?>) reply;
            assertThat(rejected.error().code()).isEqualTo(expectedCode);
            assertThat(rejected.error().admissionKnowledge())
                .isEqualTo(
                        ErrorInfo.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT);
            assertThat(rejected.lookupRef())
                .isEqualTo(CommandLookupRef.of(interaction
                            .turnRef()
                            .sessionRef()
                            .scope(), commandKey));
        }
    }

    private static AgentClient typedClient(Serving serving, String token, IntentActor actor) {
        return AgentClient.open(ClientOptions.of(serving.uri(), () -> token, actor.issuerId(), actor.subjectId(),
                ClientOptions.ActorKind.valueOf(actor.kind().name()), Duration.ofSeconds(15), 1_048_576, 1_048_576));
    }

    private static List<EffectObservation> readAllEffects(SessionHandle owner, EffectCursor cursor, EffectPage page)
            throws Exception {
        List<EffectObservation> items = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        while (true) {
            assertThat(visited.add(cursor.token())).isTrue();
            items.addAll(page.items());
            var next = cursor.next(page);
            if (next.isEmpty()) {
                return List.copyOf(items);
            }
            cursor = next.orElseThrow();
            page = awaitTyped(owner.effects(cursor, PageReadLimits.maximum()));
        }
    }

    private record UnknownEffectSnapshot(EffectCursor cursor, EffectPage firstPage, List<EffectObservation> items,
            EffectObservation write, byte[] pageBytes, byte[] evidenceBytes) {
        UnknownEffectSnapshot {
            items = List.copyOf(items);
            pageBytes = pageBytes.clone();
            evidenceBytes = evidenceBytes.clone();
        }

        @Override
        public byte[] pageBytes() {
            return pageBytes.clone();
        }

        @Override
        public byte[] evidenceBytes() {
            return evidenceBytes.clone();
        }
    }

    private static UnknownEffectSnapshot captureUnknownEffect(Serving serving, TurnRef turn) throws Exception {
        try (var client = typedClient(serving, "token-a", A);
                var owner = client.session(turn.sessionRef())) {
            var current = awaitTyped(owner.turn(turn));
            assertThat(current.turn().effects().knownApplied()).isOne();
            assertThat(current.turn().effects().knownNotApplied()).isZero();
            assertThat(current.turn().effects().unknown()).isOne();
            assertThat(current.turn().effects().pending()).isZero();
            EffectCursor cursor = EffectCursor.first(current);
            EffectPage first = awaitTyped(owner.effects(cursor, PageReadLimits.maximum()));
            List<EffectObservation> items = readAllEffects(owner, cursor, first);
            assertThat(items).hasSize(2);
            var writes = items
                .stream()
                .filter(v -> v.effectKind() == EffectObservation.EffectKind.WRITE)
                .toList();
            assertThat(writes).hasSize(1);
            EffectObservation write = writes.get(0);
            assertThat(write.effectKnowledge()).isEqualTo(EffectObservation.EffectKnowledge.UNKNOWN);
            // A RECONCILE query is not another in-flight business dispatch.
            assertThat(write.dispatchKnowledge()).isEqualTo(EffectObservation.DispatchKnowledge.MAY_HAVE_DISPATCHED);
            assertThat(write.evidenceRefs()).hasSize(1);
            byte[] bytes = serving
                .client("token-a", A)
                .material(turn.sessionRef().scope(), write.evidenceRefs().get(0));
            var evidence =
                    ContentMaterials.readEffectEvidence(bytes, write.evidenceRefs().get(0), bytes.length).evidence();
            assertThat(evidence.operationRef()).isEqualTo(write.operationRef());
            assertThat(evidence.effectKnowledge()).isEqualTo(EffectObservation.EffectKnowledge.UNKNOWN);
            assertThat(evidence.basis()).isEqualTo(EffectEvidence.Basis.NATIVE_DISPATCH);
            // SessionClient preserves the exact HTTP body, including whitespace and escapes.
            byte[] pageBytes = serving.client("token-a", A).effects(turn, cursor.token()).bytes();
            assertNoOrdinaryEffectSnapshotRows(turn, cursor.token());
            return new UnknownEffectSnapshot(cursor, first, items, write, pageBytes, bytes);
        }
    }

    private static void assertRecoveredEffect(Serving serving, TurnRef turn, UnknownEffectSnapshot before,
            String originalReceiptRef) throws Exception {
        try (var client = typedClient(serving, "token-a", A);
                var owner = client.session(turn.sessionRef())) {
            var current = awaitTyped(owner.turn(turn));
            assertThat(current.turn().effects().knownApplied()).isEqualTo(2);
            assertThat(current.turn().effects().unknown()).isZero();
            assertThat(current.turn().effects().pending()).isZero();
            EffectCursor cursor = EffectCursor.first(current);
            var first = awaitTyped(owner.effects(cursor, PageReadLimits.maximum()));
            var writes = readAllEffects(owner, cursor, first)
                .stream()
                .filter(v -> v.effectKind() == EffectObservation.EffectKind.WRITE)
                .toList();
            assertThat(writes).hasSize(1);
            var write = writes.get(0);
            assertThat(write.operationRef()).isEqualTo(before.write().operationRef());
            assertThat(write.revision()).isGreaterThan(before.write().revision());
            assertThat(write.effectKnowledge()).isEqualTo(EffectObservation.EffectKnowledge.APPLIED);
            assertThat(write.dispatchKnowledge()).isEqualTo(EffectObservation.DispatchKnowledge.ACKNOWLEDGED);
            var proof = awaitTyped(owner.content(PublicMaterialRef.of(write.evidenceRefs().get(0),
                            PublicMaterialRef.Kind.EFFECT_EVIDENCE), ContentReadOptions.of(16_384)));
            assertThat(proof).isInstanceOf(PublicContent.EffectEvidence.class);
            assertThat(((PublicContent.EffectEvidence) proof).evidence().basis()).isEqualTo(
                    EffectEvidence.Basis.TARGET_RECEIPT);
            assertThat(((PublicContent.EffectEvidence) proof).evidence().sourceRefs()).contains(originalReceiptRef);
            // Recovering knowledge appends a new cut; it cannot rewrite an original collection or proof.
            var oldPage = awaitTyped(owner.effects(before.cursor(), PageReadLimits.maximum()));
            assertThat(oldPage).isEqualTo(before.firstPage());
            assertThat(readAllEffects(owner, before.cursor(), oldPage)).isEqualTo(before.items());
            assertThat(serving.client("token-a", A).effects(turn, before.cursor().token()).bytes())
                .containsExactly(before.pageBytes());
            assertNoOrdinaryEffectSnapshotRows(turn, before.cursor().token());
            assertNoOrdinaryEffectSnapshotRows(turn, cursor.token());
            assertThat(serving
                .client("token-a", A)
                .material(turn.sessionRef().scope(), before.write().evidenceRefs().get(0)))
                .containsExactly(before.evidenceBytes());
            assertThat(awaitTyped(owner.turn(turn)).readCut().revision()).isEqualTo(current.readCut().revision());
        }
    }

    private static void assertNoOrdinaryEffectSnapshotRows(TurnRef turn, String collectionRef) throws Exception {
        assertThat(count("SELECT count(*) FROM cfa_session_output_snapshot WHERE scope_id=? AND session_id=? "
                + "AND turn_id=? AND collection_kind='EFFECTS' AND parent_snapshot_ref IS NULL", DOMAIN,
                turn.sessionRef().sessionId(), turn.turnId())).isZero();
        assertThat(count("SELECT count(*) FROM cfa_session_effect_item WHERE snapshot_ref=?", collectionRef)).isZero();
    }

    private static void assertReadCode(ReadFailure failure, String code) {
        assertThat(failure.reason()).isEqualTo(ReadFailure.Reason.AUTHORITY_ERROR);
        assertThat(failure.errorDeclaration().orElseThrow().code()).isEqualTo(code);
    }

    private static <T> T awaitTyped(CompletionStage<T> stage) throws Exception {
        try {
            return stage.toCompletableFuture().get(20, TimeUnit.SECONDS);
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof Exception cause) {
                throw cause;
            }
            throw new AssertionError(failure.getCause());
        }
    }

    private static void boundaryDatabase(String variable) throws Exception {
        String selected = System.getenv(variable);
        for (String other :
                List.of("LONGO_MANAGED_V2_TEST_URL", "LONGO_MANAGED_V2_ACK_TEST_URL", "LONGO_MANAGED_V2_REJECT_TEST_URL",
                        "LONGO_MANAGED_V2_RACE_TEST_URL", "LONGO_MANAGED_V2_REVOKE_TEST_URL",
                        "LONGO_MANAGED_V2_REVOKE_H_TEST_URL", "LONGO_MANAGED_V2_CRASH_TEST_URL",
                        "LONGO_MANAGED_V2_EXPIRE_TEST_URL", "LONGO_MANAGED_V2_CANCEL_WAIT_TEST_URL",
                        "LONGO_MANAGED_V2_EFFECTS_TEST_URL", "LONGO_MANAGED_V2_COMMITTED_KEY_TEST_URL",
                        "LONGO_MANAGED_V2_REVISED_PROPOSAL_TEST_URL", "LONGO_MANAGED_V2_READ_DISCLOSURE_TEST_URL",
                        "LONGO_MANAGED_V2_REGISTERED_TEST_URL", "LONGO_MANAGED_V2_REGISTERED_CONFIGURED_TEST_URL",
                        "LONGO_MANAGED_V2_RETENTION_TEST_URL")) {
            if (!other.equals(variable) && System.getenv(other) != null) {
                assertThat(selected).as("each scenario has its own dedicated database").isNotEqualTo(System.getenv(
                        other));
            }
        }
        selectDatabases(ManagedV2Databases.open(variable));
        migrateFreshScenario();
    }

    private enum ApprovalBoundary {
        STANDARD,
        REJECT,
        DISTINCT_KEYS,
        REVOKED_BEFORE_DISPATCH,
        EXECUTOR_REVOKED_BEFORE_DISPATCH,
        EXPIRED_WITHOUT_RESPONSE,
        CANCEL_WHILE_WAITING,
        EFFECT_DISCLOSURE,
        CONSUMED_RETENTION,
        COMMITTED_KEY_CONFLICT,
        REJECT_THEN_REVISED
    }

    private void runScenario(boolean loseCommitAck) throws Exception {
        runScenario(loseCommitAck, ApprovalBoundary.STANDARD);
    }

    private void runScenario(boolean loseCommitAck, ApprovalBoundary boundary) throws Exception {
        var faults = new TargetCommitAckFault();
        var target = new PostgresRefundAuthority(loseCommitAck
                ? faults.wrap(databases.targetBroker())
                : databases.targetBroker(), TARGET, ACCOUNT, SOURCE.authorityId(),
                new PostgresRefundAuthority.TargetAccess("orders", "refund-slot", "credentials", "refund-logical",
                        "refund-target"), targetProtection, 10, databases.binding());
        var delayed = new DeferredHost();
        var enteredDispatch = new CountDownLatch(1);
        var allowDispatch = new CountDownLatch(1);
        boolean revokeBeforeDispatch = boundary == ApprovalBoundary.REVOKED_BEFORE_DISPATCH
                || boundary == ApprovalBoundary.EXECUTOR_REVOKED_BEFORE_DISPATCH;
        if (revokeBeforeDispatch) {
            delayed.beforeDispatch = () -> {
                enteredDispatch.countDown();
                try {
                    if (!allowDispatch.await(15, TimeUnit.SECONDS)) {
                        throw new AssertionError("Target permission test did not release the owned dispatch");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("Target permission test dispatch interrupted", interrupted);
                }
            };
        }
        var firstRuntime = new PostgresManagedRefundRuntime(delayed, target);
        var fixture = new ManagedV2Fixture(databases.targetBroker(), TARGET, ACCOUNT, H, firstRuntime,
                boundary == ApprovalBoundary.EXPIRED_WITHOUT_RESPONSE ? Duration.ofSeconds(8) : Duration.ofSeconds(120));
        var publication = new ManagedV2Publication();
        publication.prepare(fixture);
        var profile = profile(publication.manifest().digest());
        seedTarget();
        if (boundary == ApprovalBoundary.EFFECT_DISCLOSURE || boundary == ApprovalBoundary.CONSUMED_RETENTION) {
            var granted =
                    target.setPermission(ADMIN, actor(A), PostgresRefundAuthority.Action.REFUND_DISCLOSE, null, true, 0);
            assertThat(granted.status()).isEqualTo(PostgresRefundAuthority.Status.CONFIRMED);
            assertThat(granted.value().orElseThrow()).isEqualTo(1L);
        }
        BusinessKey requestKey = new BusinessKey(TARGET.authorityId(), TARGET.tenantId(), TARGET.applicationId(),
                "refund", "original-request");
        TargetResource resource = TargetResource.order(TARGET.authorityId(), TARGET.tenantId(), TARGET.applicationId(),
                ACCOUNT, "orders", "order");
        assertThat(target
            .createRefundRequest(actor(A), requestKey, resource,
                    new RefundParameters("order", 100, ManagedV2Fixture.INITIAL_ORDER_VERSION))
            .status())
            .isEqualTo(PostgresRefundAuthority.Status.CONFIRMED);
        try (var host = new ManagedV2Host(publication, profile, SOURCE, TARGET, H, ACCOUNT,
                fixture.deployment.runtime().generation())) {
            var published = host.register(fixture);
            var catalog = ManagedReleaseCatalog.of(List.of(published));
            delayed.bind(host);
            ManagedV2PublicationAssertions.missingFirstPartyDependencyIsRejected(publication, fixture);
            ManagedV2PublicationAssertions.fixedRefundSchemasAreRequired(publication, fixture);
            SessionRef session;
            TurnRef turn;
            InteractionRef interaction;
            Respond originalResponse;
            CommandReceipt accepted;
            String responseKey = "original-response";
            PreparedCall prepared;
            byte[] originalTargetReceipt;
            ConsumedRetentionEvidence retentionEvidence = null;
            ConsumedRetentionCleanup retentionCleanup = null;
            try (var serving = serve(firstRuntime, publication, catalog, profile);
                    var acknowledgementFault = faults;
                    AutoCloseable dispatchRelease = allowDispatch::countDown) {
                SessionClient a = serving.client("token-a", A), b = serving.client("token-b", B), unrelated =
                        serving.client("token-c", C);
                String parent = JSON.readTree(a.creationScope().bytes()).path("scope").asString();
                var createInput = new CreateSession(parent, A,
                        new CreateRequest(Optional.empty(), Optional.empty(), Optional.empty()), Optional.empty());
                CommandReceipt created = boundary == ApprovalBoundary.STANDARD && !loseCommitAck
                        ? concurrentSameKey(a, "original-create", createInput)
                        : a.command("original-create", createInput);
                session = ((CommandReceipt.SessionCreated) created.result()).sessionRef();
                assertOriginalBinding(serving, session, created);
                if (boundary == ApprovalBoundary.STANDARD && !loseCommitAck) {
                    assertCreateReplayAndRejectedPreparation(serving, a, delayed, createInput, created);
                }
                Submit input = new Submit(session, A,
                        new SubmitRequest(new UserInput(List.of(MessageContent.text(
                                                "Refund the original request exactly")),
                                        Optional.of(Map.of("refundRequestId", requestKey.businessKey()))),
                                Optional.empty(), OptionalLong.empty(), Optional.of(now().plusSeconds(300))),
                        Optional.empty());
                CommandReceipt submitted = a.command("original-submit", input);
                turn = ((CommandReceipt.TurnAccepted) submitted.result()).turnRef();
                interaction = awaitInteraction(turn);
                grants.add(interaction);
                // Keep the approver's pending revision before other reads can cross the approval deadline.
                var view = ObservationReader
                    .interaction(get(serving.uri(), "token-b", session.scope(), path(interaction)).body())
                    .interaction();
                assertThat(view.state()).isEqualTo(InteractionView.State.PENDING);
                WaitingSnapshot waiting = assertOwnerSeesWaiting(a, turn, interaction);
                assertThat(fixture.readExecutions()).isOne();
                var readObservation = JSON.readTree(fixture.readObservation());
                assertThat(readObservation.path("refundableMinor").asString()).isEqualTo("500");
                assertThat(readObservation.path("version").asString()).isEqualTo(Long.toString(
                        ManagedV2Fixture.INITIAL_ORDER_VERSION));
                assertThat(
                        count("SELECT count(*) FROM cfa_durable_receipt r JOIN cfa_durable_submission s ON s.run_id::"
                                + "text=r.run_id WHERE s.turn_id=? AND r.operation='tool'", turn.turnId()))
                    .isOne();
                assertThat(count("SELECT count(*) FROM cfa_refund.refund")).isZero();
                if (boundary == ApprovalBoundary.EXPIRED_WITHOUT_RESPONSE
                        || boundary == ApprovalBoundary.CANCEL_WHILE_WAITING) {
                    exerciseClosedWait(boundary, serving, fixture, a, b, turn, interaction, view, waiting);
                    return;
                }
                byte[] display = b.material(session.scope(), view.preparedCallViewRef());
                var exactDisplay =
                        ContentMaterials
                    .readPreparedCallView(display, view.preparedCallViewRef(), display.length)
                    .view();
                assertThat(exactDisplay.preparedCallRef()).isEqualTo(view.preparedCallRef());
                assertThat(exactDisplay.interactionRef()).isEqualTo(interaction);
                assertThat(JSON.readTree(display).path("finalParameters").path("amountMinor").asString()).isEqualTo("100");
                assertThat(JSON.readTree(display).path("finalParameters").path("expectedOrderVersion").asString())
                    .isEqualTo(readObservation.path("version").asString());
                assertThat(JSON.readTree(display).path("finalParameters").path("currency").asString())
                    .isEqualTo(readObservation.path("currency").asString());
                assertThat(JSON.readTree(display).path("finalParameters").path("orderId").asString())
                    .isEqualTo(readObservation.path("orderId").asString());
                assertThatThrownBy(() -> b.turn(turn))
                    .isInstanceOfSatisfying(SessionClientException.class, e -> assertThat(e.status()).isEqualTo(404));
                assertThat(get(serving.uri(), "token-c", session.scope(), path(interaction)).statusCode()).isEqualTo(
                        404);
                assertThatThrownBy(() -> unrelated.material(session.scope(), view.preparedCallViewRef()))
                    .isInstanceOfSatisfying(SessionClientException.class, e -> assertThat(e.status()).isEqualTo(404));
                assertThatThrownBy(() -> b.material(session.scope(), view.preparedCallRef()))
                    .isInstanceOfSatisfying(SessionClientException.class, e -> assertThat(e.status()).isEqualTo(404));
                assertThatThrownBy(() -> b.command("wrong-prepared-call",
                        new Respond(interaction, B,
                                new RespondRequest(view.revision(), new Approve("sha256:" + "0".repeat(64))),
                                Optional.empty())))
                    .isInstanceOfSatisfying(SessionClientException.class, e -> {
                        assertThat(e.status()).isEqualTo(409);
                        assertThat(e.errorDeclaration().orElseThrow().error().code()).isEqualTo(
                                "INTERACTION_PREPARED_CALL_MISMATCH");
                        assertThat(e.errorDeclaration().orElseThrow().error().admissionKnowledge())
                            .isEqualTo(
                                    ErrorInfo.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT);
                    });
                assertTypedInteractionRejection(serving, interaction,
                        io.github.ohyusu.longo.api.session.RespondRequest.approve(view.revision(),
                                "sha256:" + "0".repeat(64)), "typed-wrong-prepared-call",
                        "INTERACTION_PREPARED_CALL_MISMATCH");
                assertThatThrownBy(() -> b.command("wrong-open-revision",
                        new Respond(interaction, B,
                                new RespondRequest(view.revision() + 1, new Approve(view.preparedCallRef())),
                                Optional.empty())))
                    .isInstanceOfSatisfying(SessionClientException.class, e -> {
                        assertThat(e.status()).isEqualTo(409);
                        assertThat(e.errorDeclaration().orElseThrow().error().code()).isEqualTo(
                                "INTERACTION_REVISION_CONFLICT");
                    });
                assertTypedInteractionRejection(serving, interaction,
                        io.github.ohyusu.longo.api.session.RespondRequest.approve(view.revision() + 1,
                                view.preparedCallRef()), "typed-wrong-open-revision", "INTERACTION_REVISION_CONFLICT");
                assertThat(count("SELECT count(*) FROM cfa_durable_command WHERE kind='RESPOND'")).isZero();
                boolean rejectFirst =
                        boundary == ApprovalBoundary.REJECT || boundary == ApprovalBoundary.REJECT_THEN_REVISED;
                originalResponse = new Respond(interaction, B,
                        new RespondRequest(view.revision(),
                                rejectFirst ? new Reject("declined-by-approver") : new Approve(view.preparedCallRef())),
                        Optional.empty());
                if (boundary == ApprovalBoundary.DISTINCT_KEYS) {
                    var winner = concurrentDifferentKeys(b, originalResponse);
                    responseKey = winner.key();
                    accepted = winner.receipt();
                } else {
                    accepted = concurrentSameKey(b, responseKey, originalResponse);
                }
                if (revokeBeforeDispatch) {
                    assertThat(enteredDispatch.await(15, TimeUnit.SECONDS))
                        .as("real native dispatch reached the trusted Host boundary")
                        .isTrue();
                    assertThat(count("SELECT count(*) FROM cfa_refund.approval_registry")).isOne();
                    var revoked = boundary == ApprovalBoundary.REVOKED_BEFORE_DISPATCH
                            ? target.setPermission(ADMIN, actor(B), PostgresRefundAuthority.Action.REFUND_APPROVE, 1000L,
                                    false, 0)
                            : target.setPermission(ADMIN, H, PostgresRefundAuthority.Action.TARGET_EXECUTE, null, false,
                                    0);
                    assertThat(revoked.status()).isEqualTo(PostgresRefundAuthority.Status.CONFIRMED);
                    assertThat(revoked.value()).contains(1L);
                    allowDispatch.countDown();
                }
                if (rejectFirst || revokeBeforeDispatch) {
                    awaitSql("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'",
                            turn.turnId());
                    awaitSql("SELECT count(*) FROM cfa_durable_command WHERE kind='RESPOND' AND application='APPLIED'");
                    assertThat(count("SELECT count(*) FROM cfa_refund.refund")).isZero();
                    assertThat(count("SELECT count(*) FROM cfa_refund.refund_receipt")).isZero();
                    assertThat(count("SELECT refundable_minor FROM cfa_refund.orders WHERE order_id='order'")).isEqualTo(
                            500);
                    assertThat(count("SELECT version FROM cfa_refund.orders WHERE order_id='order'"))
                        .isEqualTo(ManagedV2Fixture.INITIAL_ORDER_VERSION);
                    assertThat(count("SELECT count(*) FROM cf_durable_effect WHERE element_id='tool'")).isEqualTo(
                            rejectFirst ? 1 : 2);
                    assertThat(
                            count(
                                    "SELECT count(*) FROM cf_durable_effect WHERE unknown_since IS NOT NULL " + "OR review_required_at IS NOT NULL"))
                        .isZero();
                    assertThat(count("SELECT count(*) FROM cfa_refund.approval_registry")).isEqualTo(
                            rejectFirst ? 0 : 1);
                    assertThat(count("SELECT count(*) FROM cfa_durable_command WHERE kind='RESPOND'")).isOne();
                    assertThat(CommandReceiptCodec.encode(b.command(responseKey, originalResponse)).bytes())
                        .containsExactly(CommandReceiptCodec.encode(accepted).bytes());
                    if (revokeBeforeDispatch) {
                        assertKnownFailureOutput(a, turn);
                        assertTerminalAfterWaiting(a, turn, waiting);
                        assertThatThrownBy(() -> a.snapshotPage(turn.sessionRef(), waiting.snapshotRef(),
                                waiting.pageRef()))
                            .isInstanceOfSatisfying(SessionClientException.class, changed -> {
                                assertThat(changed.status()).isEqualTo(409);
                                assertThat(changed.errorDeclaration().orElseThrow().error().code()).isEqualTo(
                                        "VIEW_CHANGED");
                            });
                    } else {
                        assertTerminalPreservesWaitingSnapshot(a, turn, waiting);
                    }
                    // A rejected proposal or a denied target attempt does not seal the entire business operation.
                    assertThat(
                            count("SELECT count(*) FROM cfa_durable_session_turn_effect t "
                                    + "JOIN cfa_durable_session_effect_revision e USING(scope_id,session_id,operation_id) "
                                    + "WHERE t.turn_id=? AND e.effect_kind='WRITE' AND e.effect_knowledge='NOT_APPLIED'",
                                    turn.turnId()))
                        .isZero();
                    assertThat(
                            count("SELECT count(*) FROM cfa_durable_session_turn_effect t "
                                    + "JOIN cfa_durable_session_effect_revision e USING(scope_id,session_id,operation_id) "
                                    + "WHERE t.turn_id=? AND e.effect_kind='WRITE' AND e.effect_knowledge='UNKNOWN'",
                                    turn.turnId()))
                        .isPositive();
                    assertThat(serving.service().readiness().unhealthyDomains()).isZero();
                    if (boundary == ApprovalBoundary.REJECT_THEN_REVISED) {
                        exerciseRevisedProposal(serving, fixture, target, turn, view.preparedCallRef());
                    }
                    return;
                }
                byte[] committedBeforeRecovery = null;
                UnknownEffectSnapshot unknownEffects = null;
                if (loseCommitAck) {
                    faults.awaitUnavailableObservation();
                    // unknown_since is retained during a running RECONCILE; RUNNING is not a known target outcome.
                    awaitSql("SELECT count(*) FROM cf_durable_effect e JOIN cfa_durable_submission s ON s.run_id=e."
                            + "run_id WHERE s.turn_id=? AND e.effect_id::text=? AND e.element_id='tool' AND e.unknown_"
                            + "since IS NOT NULL AND e.review_required_at IS NULL AND (e.status='UNKNOWN' OR (e."
                            + "status='RUNNING' AND e.running_operation='RECONCILE')) AND e.reconcile_attempts>=1",
                            turn.turnId(), faults.effectId());
                    assertThat(faults.lostAcks).hasValue(1);
                    assertThat(faults.unavailableReconciliations.get()).isPositive();
                    assertThat(
                            count("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'",
                                    turn.turnId()))
                        .isZero();
                    assertThat(
                            count("SELECT count(*) FROM cf_durable_effect e JOIN cfa_durable_submission s ON s.run_"
                                    + "id=e.run_id WHERE s.turn_id=? AND e.effect_id::text=? AND e.element_id='tool' AND e."
                                    + "dispatch_attempts=1 AND e.unknown_since IS NOT NULL", turn.turnId(),
                                    faults.effectId()))
                        .isOne();
                    assertThat(
                            count("SELECT count(*) FROM cfa_durable_receipt r JOIN cf_durable_effect e ON r.run_id=e."
                                    + "run_id::text AND r.effect_id=e.effect_id::text JOIN cfa_durable_submission s ON s.run_"
                                    + "id=e.run_id WHERE s.turn_id=? AND e.effect_id::text=? AND r.operation='tool'",
                                    turn.turnId(), faults.effectId()))
                        .isZero();
                    assertOneRefund();
                    try (var c = database.getConnection()) {
                        prepared = PreparedCall.read(PostgresSessionMaterials.read(c, serving.settings(),
                                        view.preparedCallRef(), PreparedCall.SCHEMA), view.preparedCallRef());
                    }
                    // Independent authorized read observes the committed original while the runtime query is unavailable.
                    var observer = new PostgresRefundAuthority(databases.targetBroker(), TARGET, ACCOUNT,
                            SOURCE.authorityId(),
                            new PostgresRefundAuthority.TargetAccess("orders", "refund-slot", "credentials",
                                    "refund-logical", "refund-target"), targetProtection, 10, databases.binding());
                    var actual = observer.queryRefund(prepared.operation(), resource, H);
                    assertThat(actual.status()).isEqualTo(PostgresRefundAuthority.Status.CONFIRMED);
                    assertThat(actual.value().orElseThrow().dispatch().executionAuthority().effectId()).isEqualTo(faults.effectId());
                    assertThat(actual.value().orElseThrow().dispatch().executionAuthority().runRef().runId()).isEqualTo(faults.runId());
                    assertThat(prepared.source().occurrenceRef().runRef().runId()).isEqualTo(faults.runId());
                    committedBeforeRecovery = actual.value().orElseThrow().receipt().bytes();
                    unknownEffects = captureUnknownEffect(serving, turn);
                    faults.allowReconciliation();
                }
                awaitSql("SELECT count(*) FROM cfa_durable_inbox WHERE interaction_id=? AND approval_fact_ref IS "
                        + "NOT NULL", interaction.interactionId());
                awaitSql("SELECT count(*) FROM cfa_refund.refund_receipt");
                awaitSql("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'",
                        turn.turnId());
                assertTerminalPreservesWaitingSnapshot(a, turn, waiting);
                var oracle = new ManagedInteractionOracle(database, serving.settings());
                oracle.nativeResultRetainsItsOwnTime(interaction, false);
                try (var c = database.getConnection()) {
                    prepared = PreparedCall.read(PostgresSessionMaterials.read(c, serving.settings(),
                                    view.preparedCallRef(), PreparedCall.SCHEMA), view.preparedCallRef());
                }
                assertThat(prepared.operation().identity()).isEqualTo(requestKey);
                var receipt = target.queryRefund(prepared.operation(), resource, H);
                assertThat(receipt.status()).isEqualTo(PostgresRefundAuthority.Status.CONFIRMED);
                originalTargetReceipt = receipt.value().orElseThrow().receipt().bytes();
                if (loseCommitAck) {
                    assertThat(originalTargetReceipt).containsExactly(committedBeforeRecovery);
                    assertThat(faults.lostAcks).hasValue(1);
                    assertThat(faults.refundUpdates).hasValue(1);
                    assertThat(faults.successfulReconciliations.get()).isPositive();
                    assertThat(
                            count("SELECT count(*) FROM cf_durable_effect e JOIN cfa_durable_submission s ON s.run_"
                                    + "id=e.run_id WHERE s.turn_id=? AND e.effect_id::text=? AND e.element_id='tool' AND e."
                                    + "status='COMPLETED' AND e.dispatch_attempts=1 AND e.reconcile_attempts>=2",
                                    turn.turnId(), faults.effectId()))
                        .isOne();
                    assertThat(
                            count("SELECT count(*) FROM cfa_durable_receipt WHERE run_id=? AND effect_id=? AND "
                                    + "operation='tool'", faults.runId(), faults.effectId()))
                        .isOne();
                    assertRecoveredToolOutput(a, turn, receipt.value().orElseThrow().receipt().digest());
                    assertRecoveredEffect(serving, turn, Objects.requireNonNull(unknownEffects),
                            receipt.value().orElseThrow().receipt().digest());
                }
                assertOneRefund();
                if (boundary == ApprovalBoundary.CONSUMED_RETENTION) {
                    retentionEvidence = captureConsumedRetention(serving, turn, receipt.value().orElseThrow());
                }
                if (boundary == ApprovalBoundary.EFFECT_DISCLOSURE) {
                    exerciseEffectDisclosure(serving, target, prepared, receipt.value().orElseThrow(), turn);
                }
                if (boundary == ApprovalBoundary.COMMITTED_KEY_CONFLICT) {
                    exerciseCommittedKeyConflict(serving, fixture, target, prepared, originalTargetReceipt);
                }
                assertThat(CommandReceiptCodec.encode(b.command(responseKey, originalResponse)).bytes())
                    .containsExactly(CommandReceiptCodec.encode(accepted).bytes());
                assertThatThrownBy(() -> b.command("new-key-same-target",
                        new Respond(interaction, B,
                                new RespondRequest(view.revision() + 1, new Approve(view.preparedCallRef())),
                                Optional.empty())))
                    .isInstanceOfSatisfying(SessionClientException.class, e -> {
                        assertThat(e.status()).isEqualTo(409);
                        assertThat(e.errorDeclaration().orElseThrow().error().code()).isEqualTo(
                                "INTERACTION_ALREADY_DECIDED");
                    });
                assertTypedInteractionRejection(serving, interaction,
                        io.github.ohyusu.longo.api.session.RespondRequest.approve(view.revision() + 1,
                                view.preparedCallRef()), "typed-new-key-same-target", "INTERACTION_ALREADY_DECIDED");
                assertThat(JSON.readTree(b.command(session, responseKey).bytes()).toString()).contains("APPLIED");
                assertThat(serving.service().readiness().unhealthyDomains()).isZero();
            }
            if (boundary == ApprovalBoundary.CONSUMED_RETENTION) {
                retentionCleanup = purgeConsumedRetention(turn, Objects.requireNonNull(retentionEvidence));
            }
            // Host retains the exact frozen Session/runtime records; a new service builds a new bound runtime.
            var nextRuntime = new PostgresManagedRefundRuntime(host, target);
            var nextFixture = new ManagedV2Fixture(databases.targetBroker(), TARGET, ACCOUNT, H, nextRuntime);
            assertThat(nextFixture.deployment.runtime().generation()).isEqualTo(host.runtimeGeneration());
            var nextCatalog = ManagedReleaseCatalog.of(List.of(host.register(nextFixture)));
            try (var restarted = serve(nextRuntime, publication, nextCatalog, profile)) {
                var b = restarted.client("token-b", B);
                assertThat(CommandReceiptCodec.encode(b.command(responseKey, originalResponse)).bytes())
                    .containsExactly(CommandReceiptCodec.encode(accepted).bytes());
                assertThat(JSON.readTree(b.command(session, responseKey).bytes()).toString()).contains("APPLIED");
                var recovered = target.queryRefund(prepared.operation(), resource, H);
                assertThat(recovered.status()).isEqualTo(PostgresRefundAuthority.Status.CONFIRMED);
                assertThat(recovered.value().orElseThrow().receipt().bytes()).containsExactly(originalTargetReceipt);
                assertOneRefund();
                assertThat(
                        count("SELECT count(*) FROM cfa_durable_admission WHERE scope_id=? AND session_id=?", DOMAIN,
                                session.sessionId()))
                    .isEqualTo(boundary == ApprovalBoundary.COMMITTED_KEY_CONFLICT ? 2 : 1);
                assertThat(fixture.readExecutions()).isEqualTo(
                        boundary == ApprovalBoundary.COMMITTED_KEY_CONFLICT ? 2 : 1);
                assertThat(nextFixture.readExecutions()).isZero();
                if (boundary == ApprovalBoundary.CONSUMED_RETENTION) {
                    var original = Objects.requireNonNull(retentionEvidence);
                    assertThat(retentionProjection(restarted, turn)).isEqualTo(original.projection());
                    assertThat(retainedToolReceipts(original.runId())).isEqualTo(original.toolReceipts());
                    assertThat(count("SELECT count(*) FROM cf_durable_effect_attempt WHERE run_id=?",
                            UUID.fromString(original.runId()))).isEqualTo(original.nativeAttempts());
                    assertThat(count("SELECT count(*) FROM cf_durable_effect WHERE run_id=? AND element_id='tool'",
                            UUID.fromString(original.runId()))).isZero();
                    exerciseEffectDisclosure(restarted, target, prepared, recovered.value().orElseThrow(), turn);
                    assertOneRefund();
                    var cleanup = Objects.requireNonNull(retentionCleanup);
                    System.out.println("LONGO_RETENTION_EVIDENCE " + JSON.writeValueAsString(Map.of(
                            "runId", original.runId(), "toolEffectId", original.toolEffectId(),
                            "removedNativeOccurrences", cleanup.occurrences(), "removedTerminalRows", cleanup.terminalRows(),
                            "retainedToolReceipts", original.toolReceipts().size(), "nativeAttempts", original.nativeAttempts(),
                            "knownAppliedAfterReopen", original.projection().observations().size(),
                            "refunds", 1, "freshRuntimeReadExecutions", nextFixture.readExecutions())));
                }
            }
        }
    }

    private record RetentionProjection(List<EffectObservation> observations, Map<String, String> publicEvidence) {}

    private record ConsumedRetentionEvidence(String runId, String toolEffectId, long nativeAttempts,
            Map<String, String> toolReceipts, RetentionProjection projection) {}

    private record ConsumedRetentionCleanup(int occurrences, int terminalRows) {}

    private static ConsumedRetentionEvidence captureConsumedRetention(Serving serving, TurnRef turn,
            PostgresRefundAuthority.Receipt receipt) throws Exception {
        String run = receipt.dispatch().executionAuthority().runRef().runId();
        String effect = receipt.dispatch().executionAuthority().effectId();
        Map<String, String> receipts = retainedToolReceipts(run);
        assertThat(receipts).hasSize(2).containsKey(effect);
        return new ConsumedRetentionEvidence(run, effect,
                count("SELECT count(*) FROM cf_durable_effect_attempt WHERE run_id=?", UUID.fromString(run)),
                receipts, retentionProjection(serving, turn));
    }

    private static Map<String, String> retainedToolReceipts(String run) throws Exception {
        Map<String, String> receipts = new TreeMap<>();
        try (var connection = database.getConnection();
                var query = connection.prepareStatement(
                        "SELECT effect_id,request_digest,result_digest FROM cfa_durable_receipt "
                        + "WHERE tenant=? AND run_id=? AND operation='tool' ORDER BY effect_id")) {
            query.setQueryTimeout(10);
            bind(query, NAMESPACE, run);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    assertThat(receipts.put(rows.getString(1), rows.getString(2) + ":" + rows.getString(3))).isNull();
                }
            }
        }
        return Map.copyOf(receipts);
    }

    private static RetentionProjection retentionProjection(Serving serving, TurnRef turn) throws Exception {
        try (var typed = typedClient(serving, "token-a", A);
                var owner = typed.session(turn.sessionRef())) {
            var current = awaitTyped(owner.turn(turn));
            assertThat(current.turn().effects().knownApplied()).isEqualTo(2);
            assertThat(current.turn().effects().knownNotApplied()).isZero();
            assertThat(current.turn().effects().unknown()).isZero();
            assertThat(current.turn().effects().pending()).isZero();
            EffectCursor cursor = EffectCursor.first(current);
            var observations = readAllEffects(owner, cursor, awaitTyped(owner.effects(cursor, PageReadLimits.maximum())));
            assertThat(observations).hasSize(2);
            Map<String, String> evidence = new TreeMap<>();
            for (var observation : observations) {
                assertThat(observation.effectKnowledge()).isEqualTo(EffectObservation.EffectKnowledge.APPLIED);
                assertThat(observation.dispatchKnowledge()).isEqualTo(EffectObservation.DispatchKnowledge.ACKNOWLEDGED);
                assertThat(observation.evidenceRefs()).hasSize(1);
                String ref = observation.evidenceRefs().get(0);
                byte[] bytes = serving.client("token-a", A).material(turn.sessionRef().scope(), ref);
                assertThat(ContentMaterials.readEffectEvidence(bytes, ref, bytes.length).evidence().operationRef())
                    .isEqualTo(observation.operationRef());
                assertThat(evidence.put(ref, Base64.getEncoder().encodeToString(bytes))).isNull();
            }
            return new RetentionProjection(List.copyOf(observations), Map.copyOf(evidence));
        }
    }

    private static ConsumedRetentionCleanup purgeConsumedRetention(TurnRef turn,
            ConsumedRetentionEvidence original) throws Exception {
        UUID run = UUID.fromString(original.runId());
        assertThat(count("SELECT count(*) FROM cf_durable_effect WHERE run_id=? AND effect_id=? "
                + "AND element_id='tool' AND status='COMPLETED' AND consumed_at IS NOT NULL",
                run, UUID.fromString(original.toolEffectId()))).isOne();
        assertThat(count("SELECT count(*) FROM cf_durable_wait WHERE run_id=? AND consumed_at IS NOT NULL", run))
            .isPositive();
        long rootsBefore = count("SELECT count(*) FROM cfa_durable_material_root "
                + "WHERE scope_ref=? AND owner_kind='TURN' AND owner_id=?", turn.sessionRef().scope(), turn.turnId());
        assertThat(rootsBefore).isPositive();
        var store = new PostgresDurableStore(database);
        int occurrences = store.purgeConsumedOccurrences(Duration.ZERO, 1000);
        assertThat(occurrences).as("public maintenance must actually remove native occurrences").isPositive();
        assertThat(count("SELECT count(*) FROM cf_durable_effect WHERE run_id=? AND element_id='tool'", run)).isZero();
        assertThat(count("SELECT count(*) FROM cf_durable_wait WHERE run_id=?", run)).isZero();
        assertThat(retainedToolReceipts(original.runId())).isEqualTo(original.toolReceipts());
        assertThat(count("SELECT count(*) FROM cf_durable_effect_attempt WHERE run_id=?", run))
            .isEqualTo(original.nativeAttempts());
        assertThat(count("SELECT count(*) FROM cfa_durable_material_root WHERE scope_ref=? AND owner_kind='TURN' AND owner_id=?",
                turn.sessionRef().scope(), turn.turnId())).isEqualTo(rootsBefore);
        assertOnlyRetentionAcknowledgementBlocksRunPurge(run);
        int terminalRows = store.purgeTerminalRunRows(Duration.ZERO, 1000);
        assertThat(terminalRows).as("unacknowledged publication must prevent entering native Run purge").isZero();
        assertOnlyRetentionAcknowledgementBlocksRunPurge(run);
        return new ConsumedRetentionCleanup(occurrences, terminalRows);
    }

    private static void assertOnlyRetentionAcknowledgementBlocksRunPurge(UUID run) throws Exception {
        assertThat(count("SELECT count(*) FROM cf_durable_run r WHERE r.run_id=? AND r.status='SUCCEEDED' "
                + "AND r.completed_at<=clock_timestamp() AND r.purging_started_at IS NULL "
                + "AND r.emission_required AND r.final_emission_seq IS NOT NULL AND r.emission_ack_seq IS NULL "
                + "AND NOT EXISTS(SELECT 1 FROM cf_durable_effect e WHERE e.run_id=r.run_id "
                + "AND e.status IN('PENDING','RUNNING','UNKNOWN')) "
                + "AND NOT EXISTS(SELECT 1 FROM cf_durable_outbox o WHERE o.run_id=r.run_id "
                + "AND o.status IN('PENDING','DELIVERING'))", run))
            .as("all terminal purge eligibility conditions except the original publication ACK must hold")
            .isOne();
    }

    private void exerciseRevisedProposal(Serving serving, ManagedV2Fixture fixture, PostgresRefundAuthority target,
            TurnRef rejectedTurn, String rejectedPreparedRef) throws Exception {
        var owner = serving.client("token-a", A);
        var approver = serving.client("token-b", B);
        SessionRef session = rejectedTurn.sessionRef();
        PreparedCall rejected;
        try (var c = database.getConnection()) {
            rejected = PreparedCall.read(PostgresSessionMaterials.read(c, serving.settings(), rejectedPreparedRef,
                            PreparedCall.SCHEMA), rejectedPreparedRef);
        }
        assertThat(count("SELECT count(*) FROM cfa_refund.refund_receipt")).isZero();
        assertThat(count("SELECT count(*) FROM cfa_refund.approval_registry")).isZero();
        try (var client = typedClient(serving, "token-a", A);
                var handle = client.session(session)) {
            var prior = awaitTyped(handle.turn(rejectedTurn));
            EffectCursor priorCursor = EffectCursor.first(prior);
            EffectPage priorPage = awaitTyped(handle.effects(priorCursor, PageReadLimits.maximum()));
            var priorItems = readAllEffects(handle, priorCursor, priorPage);
            var priorWrite = onlyWrite(priorItems);
            assertThat(priorWrite.effectKnowledge()).isEqualTo(EffectObservation.EffectKnowledge.UNKNOWN);
            assertThat(priorWrite.dispatchKnowledge()).isEqualTo(EffectObservation.DispatchKnowledge.NOT_DISPATCHED);
            byte[] priorEvidence = owner.material(session.scope(), priorWrite.evidenceRefs().get(0));
            byte[] priorPageBytes = owner.effects(rejectedTurn, priorPage.collectionRef()).bytes();
            var input = new Submit(session, A,
                    new SubmitRequest(new UserInput(List.of(MessageContent.text(ManagedV2Fixture.REVISED_REFUND_INPUT)),
                                    Optional.of(Map.of("refundRequestId", rejected
                                        .operation()
                                        .identity()
                                        .businessKey()))), Optional.empty(), OptionalLong.empty(),
                            Optional.of(now().plusSeconds(300))), Optional.empty());
            var admitted = owner.command("revised-proposal-submit", input);
            TurnRef revisedTurn = ((CommandReceipt.TurnAccepted) admitted.result()).turnRef();
            assertThat(revisedTurn).isNotEqualTo(rejectedTurn);
            InteractionRef interaction = awaitInteraction(revisedTurn);
            grants.add(interaction);
            var pending = ObservationReader
                .interaction(get(serving.uri(), "token-b", session.scope(), path(interaction)).body())
                .interaction();
            byte[] viewBytes = approver.material(session.scope(), pending.preparedCallViewRef());
            var publicView =
                    ContentMaterials
                .readPreparedCallView(viewBytes, pending.preparedCallViewRef(), viewBytes.length)
                .view();
            assertThat(publicView.interactionRef()).isEqualTo(interaction);
            PreparedCall revised;
            try (var c = database.getConnection()) {
                revised = PreparedCall.read(PostgresSessionMaterials.read(c, serving.settings(),
                                pending.preparedCallRef(), PreparedCall.SCHEMA), pending.preparedCallRef());
            }
            assertThat(revised.source().turnRef()).isEqualTo(revisedTurn);
            assertThat(revised.digest()).isNotEqualTo(rejected.digest());
            assertThat(revised.source().toolBindingId()).isEqualTo(ManagedV2Fixture.REVISED_REFUND_TOOL);
            assertThat(rejected.source().toolBindingId()).isEqualTo("refund");
            assertThat(revised.operation().identity()).isEqualTo(rejected.operation().identity());
            assertThat(revised.operation().intentRef()).isNotEqualTo(rejected.operation().intentRef());
            assertThat(revised.finalParameters()).isEqualTo(rejected.finalParameters());
            assertThat(revised.resource()).isEqualTo(rejected.resource());
            assertThat(revised.source().releaseRef()).isEqualTo(rejected.source().releaseRef());
            assertThat(fixture.readExecutions()).isEqualTo(2);
            assertThat(JSON.readTree(fixture.readObservation()).path("version").asString()).isEqualTo("7");
            // With P2 genuinely WAITING, observing two equally uncertain proposals must not produce
            // a fresh business revision merely by switching the canonical UNKNOWN back and forth.
            awaitTyped(handle.turn(rejectedTurn));
            var waiting = awaitTyped(handle.turn(revisedTurn));
            assertThat(waiting.turn().progress().state()).isEqualTo(TurnView.Progress.State.WAITING);
            awaitTyped(handle.snapshot());
            long stableRevision = count("SELECT revision FROM cfa_durable_session_head WHERE scope_id=? AND session_"
                    + "id=?", DOMAIN, session.sessionId());
            long stableEvents = count("SELECT count(*) FROM cfa_durable_session_revision_fact WHERE scope_id=? AND "
                    + "session_id=? AND kind='EFFECT_OBSERVED'", DOMAIN, session.sessionId());
            for (int i = 0; i < 3; i++) {
                awaitTyped(handle.turn(rejectedTurn));
                assertThat(awaitTyped(handle.turn(revisedTurn)).turn().progress().state()).isEqualTo(
                        TurnView.Progress.State.WAITING);
                awaitTyped(handle.snapshot());
                assertThat(
                        count("SELECT revision FROM cfa_durable_session_head WHERE scope_id=? AND session_id=?", DOMAIN,
                                session.sessionId()))
                    .isEqualTo(stableRevision);
                assertThat(
                        count("SELECT count(*) FROM cfa_durable_session_revision_fact WHERE scope_id=? AND session_"
                                + "id=? AND kind='EFFECT_OBSERVED'", DOMAIN, session.sessionId()))
                    .isEqualTo(stableEvents);
                assertThat(owner.effects(rejectedTurn, priorPage.collectionRef()).bytes()).containsExactly(
                        priorPageBytes);
                assertThat(owner.material(session.scope(), priorWrite.evidenceRefs().get(0))).containsExactly(
                        priorEvidence);
            }
            var response = new Respond(interaction, B,
                    new RespondRequest(pending.revision(), new Approve(revised.digest())), Optional.empty());
            CommandReceipt accepted = approver.command("revised-proposal-approve", response);
            awaitSql("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'",
                    revisedTurn.turnId());
            awaitSql("SELECT count(*) FROM cfa_durable_command WHERE command_id=? AND application='APPLIED'",
                    accepted.commandRef().commandId());
            var receipt = target.queryRefund(revised.operation(), revised.resource(), H);
            assertThat(receipt.status()).isEqualTo(PostgresRefundAuthority.Status.CONFIRMED);
            var committed = receipt.value().orElseThrow();
            assertThat(committed.receipt().preparedCallRef()).isEqualTo(revised.digest());
            assertThat(committed.receipt().operation()).isEqualTo(revised.operation());
            assertRecoveredToolOutput(owner, revisedTurn, committed.receipt().digest());
            assertOneRefund(2);
            assertThat(count("SELECT count(*) FROM cfa_refund.refund_request")).isOne();
            assertThat(count("SELECT amount_minor FROM cfa_refund.refund_request")).isEqualTo(100);
            assertThat(count("SELECT expected_order_version FROM cfa_refund.refund_request"))
                .isEqualTo(ManagedV2Fixture.INITIAL_ORDER_VERSION);
            assertThat(count("SELECT count(*) FROM cfa_refund.approval_registry")).isOne();
            assertThat(
                    count(
                            "SELECT count(*) FROM cf_durable_effect WHERE unknown_since IS NOT NULL OR review_required_at IS NOT NULL"))
                .isZero();
            for (TurnRef turn : List.of(rejectedTurn, revisedTurn)) {
                var current = awaitTyped(handle.turn(turn));
                assertThat(current.turn().progress().state()).isEqualTo(TurnView.Progress.State.TERMINAL);
                EffectCursor cursor = EffectCursor.first(current);
                var page = awaitTyped(handle.effects(cursor, PageReadLimits.maximum()));
                var write = onlyWrite(readAllEffects(handle, cursor, page));
                assertThat(write.operationRef()).isEqualTo(priorWrite.operationRef());
                assertThat(write.effectKnowledge()).isEqualTo(EffectObservation.EffectKnowledge.APPLIED);
                assertThat(write.dispatchKnowledge()).isEqualTo(EffectObservation.DispatchKnowledge.ACKNOWLEDGED);
                var evidence = awaitTyped(handle.content(PublicMaterialRef.of(write.evidenceRefs().get(0),
                                PublicMaterialRef.Kind.EFFECT_EVIDENCE), ContentReadOptions.of(16_384)));
                assertThat(evidence).isInstanceOf(PublicContent.EffectEvidence.class);
                var value = ((PublicContent.EffectEvidence) evidence).evidence();
                assertThat(value.basis()).isEqualTo(EffectEvidence.Basis.TARGET_RECEIPT);
                assertThat(value.sourceRefs()).contains(committed.receipt().digest());
            }
            var oldPage = awaitTyped(handle.effects(priorCursor, PageReadLimits.maximum()));
            assertThat(oldPage).isEqualTo(priorPage);
            assertThat(readAllEffects(handle, priorCursor, oldPage)).isEqualTo(priorItems);
            assertThat(owner.material(session.scope(), priorWrite.evidenceRefs().get(0))).containsExactly(priorEvidence);
            assertThat(
                    count("SELECT count(DISTINCT operation_id) FROM cfa_durable_session_effect_revision "
                            + "WHERE session_id=? AND effect_kind='WRITE'", session.sessionId()))
                .isOne();
            assertThat(
                    count("SELECT count(DISTINCT prepared_ref) FROM cfa_durable_session_turn_effect "
                            + "WHERE session_id=? AND operation_id=?", session.sessionId(),
                            priorWrite.operationRef().operationId()))
                .isEqualTo(2);
            assertThat(CommandReceiptCodec.encode(approver.command("revised-proposal-approve", response)).bytes())
                .containsExactly(CommandReceiptCodec.encode(accepted).bytes());
            assertThat(serving.service().readiness().unhealthyDomains()).isZero();
        }
    }

    private static EffectObservation onlyWrite(List<EffectObservation> observations) {
        var writes =
                observations
            .stream()
            .filter(value -> value.effectKind() == EffectObservation.EffectKind.WRITE)
            .toList();
        assertThat(writes).hasSize(1);
        return writes.get(0);
    }

    private static void exerciseCommittedKeyConflict(Serving serving, ManagedV2Fixture fixture,
            PostgresRefundAuthority target, PreparedCall original, byte[] originalReceipt) throws Exception {
        var owner = serving.client("token-a", A);
        SessionRef session = original.source().turnRef().sessionRef();
        var input = new Submit(session, A,
                new SubmitRequest(new UserInput(List.of(MessageContent.text(ManagedV2Fixture.CHANGED_REFUND_INPUT)),
                                Optional.of(Map.of("refundRequestId", original.operation().identity().businessKey()))),
                        Optional.empty(), OptionalLong.empty(), Optional.of(now().plusSeconds(300))), Optional.empty());
        var accepted = owner.command("changed-original-request-submit", input);
        TurnRef changed = ((CommandReceipt.TurnAccepted) accepted.result()).turnRef();
        assertThat(changed).isNotEqualTo(original.source().turnRef());
        awaitSql("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'", changed.turnId());
        var terminal = ObservationReader.turn(owner.turn(changed)).turn();
        assertThat(terminal.progress().state()).isEqualTo(TurnView.Progress.State.TERMINAL);
        assertThat(terminal.progress().termination().orElseThrow().reason().name()).isEqualTo("FAILED");
        assertThat(terminal.progress().interactionRefs()).isEmpty();
        assertThat(fixture.readExecutions()).isEqualTo(2);
        var actualRead = JSON.readTree(fixture.readObservation());
        assertThat(actualRead.path("version").asString()).isEqualTo("8");
        assertThat(actualRead.path("refundableMinor").asString()).isEqualTo("400");
        var refused = target.checkRefundRequest(actor(A), original.operation().identity(), original.resource(),
                new RefundParameters("order", 200, ManagedV2Fixture.INITIAL_ORDER_VERSION + 1));
        assertThat(refused.status()).isEqualTo(PostgresRefundAuthority.Status.CONFLICT);
        assertThat(count("SELECT count(*) FROM cfa_durable_inbox WHERE turn_id=?", changed.turnId())).isZero();
        assertThat(
                count("SELECT interaction_created_count FROM cfa_durable_submission WHERE turn_id=?", changed.turnId()))
            .isZero();
        assertThat(
                count("SELECT count(*) FROM cf_durable_effect e JOIN cfa_durable_submission s ON s.run_id=e.run_id "
                        + "WHERE s.turn_id=? AND e.element_id='tool'", changed.turnId()))
            .isOne();
        assertThat(
                count("SELECT count(*) FROM cf_durable_effect e JOIN cfa_durable_submission s ON s.run_id=e.run_id "
                        + "WHERE s.turn_id=? AND (e.unknown_since IS NOT NULL OR e.review_required_at IS NOT NULL)",
                        changed.turnId()))
            .isZero();
        assertKnownPreparationConflict(changed, serving.settings());
        var originalNow = target.queryRefund(original.operation(), original.resource(), H);
        assertThat(originalNow.status()).isEqualTo(PostgresRefundAuthority.Status.CONFIRMED);
        assertThat(originalNow.value().orElseThrow().receipt().bytes()).containsExactly(originalReceipt);
        assertThat(CommandReceiptCodec.encode(owner.command("changed-original-request-submit", input)).bytes())
            .containsExactly(CommandReceiptCodec.encode(accepted).bytes());
        assertOneRefund();
        assertThat(count("SELECT count(*) FROM cfa_refund.refund_request")).isOne();
        assertThat(count("SELECT amount_minor FROM cfa_refund.refund_request")).isEqualTo(100);
        assertThat(count("SELECT expected_order_version FROM cfa_refund.refund_request"))
            .isEqualTo(ManagedV2Fixture.INITIAL_ORDER_VERSION);
        assertThat(serving.service().readiness().unhealthyDomains()).isZero();
    }

    private static void assertKnownPreparationConflict(TurnRef turn, SessionContractSettings settings) throws Exception {
        var store = new PostgresDurableEvidenceStore(database,
                settings.storageNamespaceRef(), 5, settings.materialProtection());
        var documents = new EvidenceDocuments(store);
        int terminalObservations = 0;
        try (var c = database.getConnection();
                var query = c.prepareStatement(
                        "SELECT r.result_digest FROM cfa_durable_receipt r "
                        + "JOIN cfa_durable_submission s ON s.run_id::text=r.run_id "
                        + "WHERE s.turn_id=? AND r.tenant=? AND r.operation='admission'")) {
            query.setString(1, turn.turnId());
            query.setString(2, settings.storageNamespaceRef());
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    var observation = documents.read(rows.getString(1),
                            DurableAgentProcessActions.Observation.class);
                    if (!observation.frame().outcome().terminal()) {
                        continue;
                    }
                    terminalObservations++;
                    assertThat(observation.frame().outcome().termination().name()).isEqualTo("REJECTED");
                    assertThat(observation.frame().outcome().reasonCode()).isEqualTo("tool-preparation.conflict");
                    assertThat(observation.frame().toolApprovalRequest()).isEmpty();
                }
            }
        }
        assertThat(terminalObservations).as("one native persisted known admission rejection").isOne();
    }

    private void exerciseClosedWait(ApprovalBoundary boundary, Serving serving, ManagedV2Fixture fixture,
            SessionClient owner, SessionClient approver, TurnRef turn, InteractionRef interaction,
            InteractionView pending, WaitingSnapshot waiting) throws Exception {
        if (boundary == ApprovalBoundary.CANCEL_WHILE_WAITING) {
            assertThat(pending.deadline()).isAfter(now());
            String key = "cancel-original-wait";
            var input = new CancelTurn(turn, A, Optional.empty());
            CommandReceipt accepted = owner.command(key, input);
            // An actual control-authority ACK is distinct from the later public Turn terminal barrier.
            awaitSql("SELECT count(*) FROM cfa_durable_command WHERE command_id=? AND application='APPLIED' "
                    + "AND ack_basis='CANCEL_CALL_ACK' AND ack_delivery_no>=1", accepted.commandRef().commandId());
            assertThat(CommandReceiptCodec.encode(owner.command(key, input)).bytes())
                .containsExactly(CommandReceiptCodec.encode(accepted).bytes());
            assertThat(JSON.readTree(owner.command(turn.sessionRef(), key).bytes()).toString()).contains(
                    "CONTROL_AUTHORITY_ACK");
            assertThat(
                    count("SELECT count(*) FROM cfa_durable_command c JOIN cfa_durable_submission s "
                            + "ON c.delivery_run_id=s.run_id WHERE c.command_id=? AND s.turn_id=?",
                            accepted.commandRef().commandId(), turn.turnId()))
                .isOne();
        } else {
            // Natural clock passage and the real CF Wait produce the original expiry receipt. No SQL clock mutation.
            awaitSql("SELECT count(*) FROM cfa_durable_inbox WHERE interaction_id=? "
                    + "AND interaction_state='CLOSED' AND close_basis='EXPIRED_WITH_PROOF'", interaction.interactionId());
            assertExpiredWaitEvidence(interaction, pending.deadline(), serving.settings());
        }
        awaitSql("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'", turn.turnId());
        assertTerminalPreservesWaitingSnapshot(owner, turn, waiting);
        var terminal = ObservationReader.turn(owner.turn(turn)).turn();
        if (boundary == ApprovalBoundary.CANCEL_WHILE_WAITING) {
            assertThat(terminal.progress().termination().orElseThrow().reason().name()).isEqualTo("CANCELLED");
            assertThat(
                    count("SELECT count(*) FROM cf_durable_run r JOIN cfa_durable_submission s "
                            + "ON r.run_id=s.run_id WHERE s.turn_id=? AND r.status='CANCELLED'", turn.turnId()))
                .isOne();
            assertThat(
                    count("SELECT count(*) FROM cfa_durable_inbox WHERE interaction_id=? AND interaction_state='CLOSED' "
                            + "AND close_basis='TARGET_CLOSED_KNOWLEDGE_UNKNOWN' AND close_evidence_ref IS NOT NULL",
                            interaction.interactionId()))
                .isOne();
        }
        var closed = ObservationReader
            .interaction(get(serving.uri(), "token-b", turn.sessionRef().scope(), path(interaction)).body())
            .interaction();
        assertThat(closed.state())
            .isEqualTo(
                    boundary == ApprovalBoundary.CANCEL_WHILE_WAITING ? InteractionView.State.SUPERSEDED : InteractionView.State.EXPIRED);
        assertThat(closed.deadline()).isEqualTo(pending.deadline());
        assertThat(closed.preparedCallRef()).isEqualTo(pending.preparedCallRef());
        assertThat(closed.responseCommandRef()).isEmpty();
        // The closed target wins over the stale original revision; rejected late commands consume no admission.
        var late = new Respond(interaction, B,
                new RespondRequest(pending.revision(), new Approve(pending.preparedCallRef())), Optional.empty());
        assertThatThrownBy(() -> approver.command("late-original-approval", late))
            .isInstanceOfSatisfying(SessionClientException.class, failure -> {
                assertThat(failure.status()).isEqualTo(409);
                assertThat(failure.errorDeclaration().orElseThrow().error().code()).isEqualTo("TARGET_TERMINAL");
                assertThat(failure.errorDeclaration().orElseThrow().error().admissionKnowledge())
                    .isEqualTo(
                            ErrorInfo.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT);
            });
        assertThat(count("SELECT count(*) FROM cfa_durable_command WHERE kind='RESPOND'")).isZero();
        assertThat(
                count("SELECT count(*) FROM cfa_durable_inbox WHERE interaction_id=? AND (decided_response_command_id IS NOT NULL "
                        + "OR response_adoption_observed_at IS NOT NULL OR approval_fact_ref IS NOT NULL)",
                        interaction.interactionId()))
            .isZero();
        assertThat(count("SELECT count(*) FROM cfa_refund.approval_registry")).isZero();
        assertThat(count("SELECT count(*) FROM cfa_refund.refund")).isZero();
        assertThat(count("SELECT count(*) FROM cfa_refund.refund_receipt")).isZero();
        assertThat(count("SELECT refundable_minor FROM cfa_refund.orders WHERE order_id='order'")).isEqualTo(500);
        assertThat(count("SELECT version FROM cfa_refund.orders WHERE order_id='order'"))
            .isEqualTo(ManagedV2Fixture.INITIAL_ORDER_VERSION);
        assertThat(fixture.readExecutions()).isOne();
        assertThat(count("SELECT count(*) FROM cf_durable_effect WHERE element_id='tool'")).isOne();
        assertThat(count("SELECT count(*) FROM cfa_durable_admission")).isOne();
        assertThat(count("SELECT count(*) FROM cfa_durable_receipt WHERE operation='tool'")).isOne();
        assertThat(serving.service().readiness().unhealthyDomains()).isZero();
        retainWaitBoundaryOracle(boundary, turn, interaction, pending, closed);
    }

    private static void assertExpiredWaitEvidence(InteractionRef target, Instant deadline,
            SessionContractSettings settings) throws Exception {
        String originalRef;String requestRef;Instant observedAt;
        try (var connection = database.getConnection();
                var query = connection.prepareStatement(
                        "SELECT i.request_ref,i.close_evidence_ref,r.result_digest FROM cfa_durable_inbox i "
                        + "JOIN cfa_durable_receipt r ON r.tenant=i.tenant AND r.run_id=i.binding_run_id::text "
                        + "AND r.operation='approval' AND r.request_digest=i.request_ref WHERE i.interaction_id=?")) {
            query.setString(1, target.interactionId());
            try (var rows = query.executeQuery()) {
                assertThat(rows.next()).isTrue();
                originalRef = "sha256:" + rows.getString("result_digest");
                requestRef=rows.getString("request_ref");
                var preclusion = JSON.readTree(PostgresSessionMaterials.read(connection, settings,
                        "sha256:" + rows.getString("close_evidence_ref"), "cfa.interaction-preclusion/1"));
                assertThat(preclusion.path("resolution").asString()).isEqualTo("EXPIRED");
                assertThat(preclusion.path("originalObservationRef").asString()).isEqualTo(originalRef);
                assertThat(preclusion.path("requestId").asString()).isEqualTo(requestRef);
                observedAt=Instant.parse(preclusion.path("observedAt").asString());
                assertThat(rows.next()).isFalse();
            }
        }
        var store = new PostgresDurableEvidenceStore(database,
                settings.storageNamespaceRef(), 5, settings.materialProtection());
        var original = new EvidenceDocuments(store)
            .read(originalRef.substring(7),
                    DurableAgentProcessActions.ApprovalObservation.class);
        assertThat(original.waitObservation().outcome().name()).isEqualTo("TIMED_OUT");
        assertThat(original.waitObservation().requestId()).isEqualTo(requestRef);
        assertThat(original.waitObservation().observedAt()).isEqualTo(observedAt);
        var request=new EvidenceDocuments(store).read(requestRef,io.github.ohyusu.longo.durable.protocol.DurableAgentFrame.class);
        assertThat(Instant.parse(request.toolApprovalRequest().get("deadline").toString())).isEqualTo(deadline);
        assertThat(original.decision().outcome().name()).isEqualTo("EXPIRED");
    }

    private static void retainWaitBoundaryOracle(ApprovalBoundary boundary, TurnRef turn, InteractionRef interaction,
            InteractionView pending, InteractionView closed) throws Exception {
        String directory = System.getenv("LONGO_MANAGED_TEST_EVIDENCE");
        if (directory == null) {
            return;
        }
        Map<String, Object> oracle = new LinkedHashMap<>();
        oracle.put("scope", "INTEGRATION_TEST_ONLY");
        oracle.put("boundary", boundary.name());
        oracle.put("turnId", turn.turnId());
        oracle.put("interactionId", interaction.interactionId());
        oracle.put("originalPreparedCallRef", pending.preparedCallRef());
        oracle.put("originalDeadline", pending.deadline().toString());
        oracle.put("closedState", closed.state().name());
        oracle.put("responseCount", count("SELECT count(*) FROM cfa_durable_command WHERE kind='RESPOND'"));
        oracle.put("refundCount", count("SELECT count(*) FROM cfa_refund.refund"));
        oracle.put("targetReceiptCount", count("SELECT count(*) FROM cfa_refund.refund_receipt"));
        oracle.put("approvalFactCount",
                count("SELECT count(*) FROM cfa_durable_inbox WHERE approval_fact_ref IS NOT NULL"));
        oracle.put("toolEffectCount", count("SELECT count(*) FROM cf_durable_effect WHERE element_id='tool'"));
        oracle.put("remainingMinor", count("SELECT refundable_minor FROM cfa_refund.orders WHERE order_id='order'"));
        oracle.put("orderVersion", count("SELECT version FROM cfa_refund.orders WHERE order_id='order'"));
        Path destination = Files.createDirectories(Path.of(directory));
        Files.write(destination.resolve("v2-" + boundary.name().toLowerCase(Locale.ROOT) + "-oracle.json"),
                JSON.writeValueAsBytes(oracle));
    }

    private Serving serve(PostgresManagedRefundRuntime runtime, ManagedV2Publication publication,
            ManagedReleaseCatalog catalog, EffectiveProfile profile) throws Exception {
        return serve(runtime, publication, catalog, profile, true);
    }

    private Serving serve(PostgresManagedRefundRuntime runtime, ManagedV2Publication publication,
            ManagedReleaseCatalog catalog, EffectiveProfile profile, boolean workersEnabled) throws Exception {
        var settings = contractSettings(runtime, publication, catalog, profile);
        var domain = ManagedDomain.of(DomainKey.of(SOURCE.tenantId(), SOURCE.applicationId()), DOMAIN, database,
                inboxKey, catalog, publication.applicationArtifactDigest(),
                new PostgresDurableAgentApplication.Settings(100, 32, 16, Duration.ofMillis(20)), settings,
                config -> config
                    .runtimeMode(ProcessRuntimeMode.INTERPRETED)
                    .stopPolicy(ProcessStopPolicy.boundedDrain(Duration.ofSeconds(2), "managed-v2-test"))
                    .worker(
                            new DurableProcessEngineConfig.Worker(workersEnabled, null, Duration.ofSeconds(3),
                                    Duration.ofMillis(20), Duration.ofMillis(100), 10000, 32, 1, 1, 1)), runtime);
        var service = ManagedAgentService.assemble(List.of(domain), 1);
        try {
            service.start();
            var http = new SessionHttpServer(service,
                    token -> switch (token) {
                        case "token-a" -> Optional.of(
                                principal(A, "owner-a", EnumSet.allOf(SessionPrincipal.Permission.class)));
                        case "token-b" -> Optional.of(
                                principal(B, "owner-b",
                                        EnumSet.of(SessionPrincipal.Permission.READ, SessionPrincipal.Permission.RESPOND)));
                        case "token-c" -> Optional.of(
                                principal(C, "owner-c",
                                        EnumSet.of(SessionPrincipal.Permission.READ, SessionPrincipal.Permission.RESPOND)));
                        default -> Optional.empty();
                    }, new InetSocketAddress("127.0.0.1", 0), 16, 64);
            return new Serving(service, http, settings);
        } catch (Exception | Error failure) {
            try {
                service.close();
            } catch (RuntimeException | Error cleanup) {
                if (cleanup != failure) failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private SessionContractSettings contractSettings(PostgresManagedRefundRuntime runtime,
            ManagedV2Publication publication, ManagedReleaseCatalog catalog, EffectiveProfile profile) {
        return new SessionContractSettings(profile, publication.manifest().digest(), NAMESPACE, 2, 8, 8, catalog,
                (actor, owner, action) -> actor.equals(A),
                (actor, interaction, action) -> actor.equals(B) && grants.contains(interaction), runtime,
                Optional.of(sourceProtection), runtime, runtime);
    }

    private static SessionPrincipal principal(IntentActor actor, String owner,
            Set<SessionPrincipal.Permission> permissions) {
        return new SessionPrincipal(SOURCE.tenantId(), SOURCE.applicationId(), actor,
                "sha256:" + EvidenceDigests.sha256(owner.getBytes(StandardCharsets.UTF_8)), permissions);
    }

    private static ActorRef actor(IntentActor value) {
        return new ActorRef(value.issuerId(), value.subjectId(), ActorRef.Kind.valueOf(value.kind().name()));
    }

    private static MaterialProtection protection(String namespace, ScopeContext scope, int marker) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) marker);
        var key =
                new MaterialEnvelope.KeyMaterial("fixture-key-authority", "key-" + marker,
                        new SecretKeySpec(bytes, "AES"));
        return new MaterialProtection(new MaterialEnvelope.StorageIdentity(namespace, scope), key,
                MaterialEnvelope.KeyRing.of(key));
    }

    private static String path(InteractionRef target) {
        return "/v1/sessions/" + target.turnRef().sessionRef().sessionId() + "/turns/" + target.turnRef().turnId()
                + "/interactions/" + target.interactionId();
    }

    private static HttpResponse<byte[]> get(URI endpoint, String token, String scope, String path) throws Exception {
        return HttpClient
            .newHttpClient()
            .send(HttpRequest
                        .newBuilder(endpoint.resolve(path))
                        .timeout(Duration.ofSeconds(10))
                        .header("Authorization", "Bearer " + token)
                        .header("CFA-Command-Scope", scope)
                        .GET()
                        .build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static CommandReceipt concurrentSameKey(SessionClient client, String key,
            CommandIntentInput request) throws Exception {
        var start = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(8);
        try {
            var futures = IntStream
                .range(0, 8)
                .mapToObj(i -> workers.submit(() -> {
                    start.await();
                    return client.command(key, request);
                }))
                .toList();
            start.countDown();
            CommandReceipt original = futures.get(0).get(20, TimeUnit.SECONDS);
            for (var future : futures) {
                assertThat(CommandReceiptCodec.encode(future.get(20, TimeUnit.SECONDS)).bytes())
                    .containsExactly(CommandReceiptCodec.encode(original).bytes());
            }
            return original;
        } finally {
            start.countDown();
            workers.shutdownNow();
        }
    }

    private static SessionBinding assertOriginalBinding(Serving serving, SessionRef session, CommandReceipt created)
            throws Exception {
        SessionBinding binding;
        try (var c = database.getConnection()) {
            binding = PostgresSessionBindings.read(c, serving.settings(), DOMAIN, session);
        }
        assertThat(binding.sessionRef()).isEqualTo(session);
        assertThat(binding.boundAt()).isEqualTo(created.acceptedAt());
        assertThat(binding.effectiveProfileDigest()).isEqualTo(created.effectiveProfile().digest());
        assertThat(
                count("SELECT count(*) FROM cfa_durable_session_head WHERE scope_id=? AND session_id=? AND "
                        + "session_binding_ref=?", DOMAIN, session.sessionId(), binding.digest().substring(7)))
            .isOne();
        assertThat(
                count("SELECT count(*) FROM cfa_durable_material_root WHERE scope_ref=? AND owner_kind='SESSION' "
                        + "AND owner_id=? AND digest=? AND schema_id=?", session.scope(), session.sessionId(),
                        binding.digest().substring(7), SessionBinding.SCHEMA))
            .isOne();
        return binding;
    }

    private static void assertCreateReplayAndRejectedPreparation(Serving serving, SessionClient client,
            DeferredHost host, CreateSession request, CommandReceipt created) throws Exception {
        SessionRef session = ((CommandReceipt.SessionCreated) created.result()).sessionRef();
        byte[] original = assertOriginalBinding(serving, session, created).bytes();
        long sessions = count("SELECT count(*) FROM cfa_durable_session_head");
        long roots = count("SELECT count(*) FROM cfa_durable_material_root");
        long creates = count("SELECT accepted_create_count FROM cfa_durable_parent_scope WHERE parent_scope_ref=?",
                request.parentScope());
        assertThat(sessions).isOne();
        assertThat(creates).isOne();
        try {
            for (int failure = 1; failure <= 3; failure++) {
                host.bindingFailure = failure;
                int before = host.bindingPreparations.get();
                assertThat(CommandReceiptCodec.encode(client.command("original-create", request)).bytes())
                    .containsExactly(CommandReceiptCodec.encode(created).bytes());
                assertThat(host.bindingPreparations.get()).isEqualTo(before);
                assertThatThrownBy(() -> client.command("unresolved-create-" + host.bindingFailure, request))
                    .isInstanceOfSatisfying(SessionClientException.class, error -> assertThat(error
                        .errorDeclaration()
                        .orElseThrow()
                        .error()
                        .code())
                        .isEqualTo("MATERIAL_UNAVAILABLE"));
                assertThat(count("SELECT count(*) FROM cfa_durable_session_head")).isEqualTo(sessions);
                assertThat(count("SELECT count(*) FROM cfa_durable_material_root")).isEqualTo(roots);
                assertThat(
                        count("SELECT accepted_create_count FROM cfa_durable_parent_scope WHERE parent_scope_ref=?",
                                request.parentScope()))
                    .isEqualTo(creates);
                assertThat(assertOriginalBinding(serving, session, created).bytes()).containsExactly(original);
            }
        } finally {
            host.bindingFailure = 0;
        }
        // Even trusted source SQL cannot relabel an accepted Session's immutable binding.
        try (var c = database.getConnection();
                var update = c.prepareStatement(
                        "UPDATE cfa_durable_session_head SET session_binding_ref=NULL WHERE scope_id=? AND session_id=?")) {
            c.setAutoCommit(false);
            update.setString(1, DOMAIN);
            update.setString(2, session.sessionId());
            try {
                assertThatThrownBy(update::executeUpdate)
                    .isInstanceOfSatisfying(SQLException.class, error -> assertThat(error.getSQLState())
                        .isEqualTo("P0001"));
            } finally {
                c.rollback();
            }
        }
    }

    private record WaitingSnapshot(String snapshotRef, String pageRef, byte[] page, long turnRevision) {}

    private static WaitingSnapshot assertOwnerSeesWaiting(SessionClient owner, TurnRef turn, InteractionRef interaction)
            throws Exception {
        var current = ObservationReader.turn(owner.turn(turn)).turn();
        assertThat(current.progress().state())
            .isEqualTo(TurnView.Progress.State.WAITING);
        assertThat(current.progress().interactionRefs()).containsExactly(interaction);
        assertThat(current.revision())
            .isGreaterThanOrEqualTo(
                    count("SELECT revision FROM cfa_durable_inbox WHERE interaction_id=?", interaction.interactionId()));
        JsonNode manifest = JSON.readTree(owner.snapshot(turn.sessionRef()).bytes());
        String snapshot = manifest.path("snapshotRef").asString();
        String pageRef = manifest.path("collections").path("turns").path("firstPageRef").asString();
        byte[] page = owner.snapshotPage(turn.sessionRef(), snapshot, pageRef).bytes();
        ObservationReader.snapshotPage(page);
        JsonNode item = JSON.readTree(page).path("items").get(0);
        assertThat(item.path("turnRef").path("turnId").asString()).isEqualTo(turn.turnId());
        assertThat(item.path("progress").path("state").asString()).isEqualTo("WAITING");
        assertThat(item.path("progress").path("interactionRefs").size()).isOne();
        assertThat(item.path("progress").path("interactionRefs").get(0).path("interactionId").asString())
            .isEqualTo(interaction.interactionId());
        return new WaitingSnapshot(snapshot, pageRef, page, current.revision());
    }

    private static void assertTerminalPreservesWaitingSnapshot(SessionClient owner, TurnRef turn, WaitingSnapshot prior)
            throws Exception {
        assertTerminalAfterWaiting(owner, turn, prior);
        assertThat(owner.snapshotPage(turn.sessionRef(), prior.snapshotRef(), prior.pageRef()).bytes())
            .containsExactly(prior.page());
    }

    private static void assertTerminalAfterWaiting(SessionClient owner, TurnRef turn, WaitingSnapshot prior)
            throws Exception {
        var current = ObservationReader.turn(owner.turn(turn)).turn();
        assertThat(current.progress().state())
            .isEqualTo(TurnView.Progress.State.TERMINAL);
        assertThat(current.progress().interactionRefs()).isEmpty();
        assertThat(current.revision()).isGreaterThan(prior.turnRevision());
    }

    private record WinningResponse(String key, CommandReceipt receipt) {}

    private static WinningResponse concurrentDifferentKeys(SessionClient client, Respond request) throws Exception {
        var start = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(8);
        List<WinningResponse> accepted = new ArrayList<>();
        try {
            var futures = IntStream
                .range(0, 8)
                .mapToObj(i -> workers.submit(() -> {
                    String key = "competing-response-" + i;
                    start.await();
                    try {
                        return new WinningResponse(key, client.command(key, request));
                    } catch (SessionClientException rejected) {
                        assertThat(rejected.status()).isEqualTo(409);
                        assertThat(rejected.errorDeclaration().orElseThrow().error().code()).isEqualTo(
                                "INTERACTION_ALREADY_DECIDED");
                        assertThatThrownBy(() -> client.command(request.target().turnRef().sessionRef(), key))
                            .isInstanceOfSatisfying(SessionClientException.class, absent -> assertThat(absent.status())
                                .isEqualTo(404));
                        return null;
                    }
                }))
                .toList();
            start.countDown();
            for (var future : futures) {
                WinningResponse result = future.get(20, TimeUnit.SECONDS);
                if (result != null) {
                    accepted.add(result);
                }
            }
        } finally {
            start.countDown();
            workers.shutdownNow();
            assertThat(workers.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(accepted).hasSize(1);
        return accepted.get(0);
    }

    private static void assertKnownFailureOutput(SessionClient client, TurnRef turn) throws Exception {
        var page = ObservationReader.outputs(client.outputs(turn));
        boolean explained = false;
        var seen = new HashSet<String>();
        while (true) {
            for (var item : page.items()) {
                byte[] bytes = client.material(turn.sessionRef().scope(), item.contentRef());
                if (JSON.readTree(bytes).toString().contains("Refund not executed:")) {
                    explained = true;
                }
                if (item.kind() == OutputRef.Kind.TOOL_RESULT) {
                    var payload = ContentMaterials.readToolResultPayload(bytes, item.contentRef(), item.byteLength());
                    assertThat(payload.payload().structuredJson().orElse("")).doesNotContain("receiptRef");
                }
            }
            if (page.nextPageRef().isEmpty()) {
                break;
            }
            String next = page.nextPageRef().orElseThrow();
            assertThat(seen.add(next)).isTrue();
            page = ObservationReader.outputs(client.outputs(turn, next));
        }
        assertThat(explained).as("known denial is delivered without a successful refund receipt").isTrue();
    }

    private static InteractionRef awaitInteraction(TurnRef turn) throws Exception {
        long until = System.nanoTime() + Duration.ofSeconds(45).toNanos();
        try (var connection = database.getConnection();
                var observation = connection.prepareStatement("""
                        SELECT (SELECT interaction_id FROM cfa_durable_inbox
                                WHERE turn_id = ? AND interaction_id IS NOT NULL
                                ORDER BY interaction_ordinal LIMIT 1),
                               EXISTS (SELECT 1 FROM cf_durable_effect e
                                       JOIN cfa_durable_submission s ON s.run_id = e.run_id
                                       WHERE s.turn_id = ? AND e.review_required_at IS NOT NULL)
                        """)) {
            observation.setString(1, turn.turnId());
            observation.setString(2, turn.turnId());
            while (true) {
                try (var row = observation.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    String interactionId = row.getString(1);
                    if (interactionId != null) {
                        return InteractionRef.of(turn, interactionId);
                    }
                    assertThat(row.getBoolean(2)).as("Native Effect requires review before Interaction creation")
                        .isFalse();
                }
                assertThat(System.nanoTime()).as("Timed out waiting for the submitted Turn's Interaction")
                    .isLessThan(until);
                Thread.sleep(20);
            }
        }
    }

    private static void awaitSql(String sql, Object... args) throws Exception {
        long until = System.nanoTime() + Duration.ofSeconds(45).toNanos();
        while (true) {
            // Keep the successful observation; a second read may see the next valid state.
            if (count(sql, args) > 0) {
                return;
            }
            assertThat(System.nanoTime()).as("Timed out: " + sql).isLessThan(until);
            Thread.sleep(20);
        }
    }

    private static long count(String sql, Object... args) throws Exception {
        DataSource oracle = sql.contains("cfa_refund.") ? databases.targetAdmin() : database;
        try (var c = oracle.getConnection();
                var s = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                s.setObject(i + 1, args[i]);
            }
            try (var r = s.executeQuery()) {
                assertThat(r.next()).isTrue();
                return r.getLong(1);
            }
        }
    }

    private static Instant now() throws Exception {
        try (var c = database.getConnection();
                var s = c.createStatement();
                var r = s.executeQuery("SELECT clock_timestamp()")) {
            r.next();
            return r.getTimestamp(1).toInstant().truncatedTo(ChronoUnit.MICROS);
        }
    }

    private static void seedTarget() throws Exception {
        seedTarget(true);
    }

    private static void seedTarget(boolean ownerDisclosure) throws Exception {
        try (var c = databases.targetAdmin().getConnection()) {
            try (var s = c.prepareStatement("INSERT INTO cfa_refund.security_guard VALUES(?,?,?,0)")) {
                bind(s, TARGET.authorityId(), TARGET.tenantId(), TARGET.applicationId());
                s.executeUpdate();
            }
            for (var grant :
                    List.of(new Grant(H, "REFUND_DISCLOSE", null), new Grant(H, "TARGET_EXECUTE", null),
                            new Grant(H, "TARGET_RECONCILE", null), new Grant(H, "TARGET_REGISTER_APPROVAL", null),
                            new Grant(ADMIN, "TARGET_ADMIN", null), new Grant(actor(A), "REFUND_REQUEST", 1000L),
                            new Grant(actor(A), "REFUND_DISCLOSE", null), new Grant(actor(B), "REFUND_APPROVE", 1000L))) {
                if (!ownerDisclosure && grant.actor().equals(actor(A)) && grant.action().equals("REFUND_DISCLOSE")) {
                    continue;
                }
                try (var s =
                        c.prepareStatement("INSERT INTO cfa_refund.permission_grant VALUES(?,?,?,?,?,?,?,?,?,?,true)")) {
                    bind(s, TARGET.authorityId(), TARGET.tenantId(), TARGET.applicationId(), grant.actor().issuerId(),
                            grant.actor().subjectId(), grant.actor().kind().name(), grant.action(), ACCOUNT, "CNY",
                            grant.limit());
                    s.executeUpdate();
                }
            }
            try (var s = c.prepareStatement("INSERT INTO cfa_refund.orders VALUES(?,?,?,?,?,'CNY',500,?)")) {
                bind(s, TARGET.authorityId(), TARGET.tenantId(), TARGET.applicationId(), ACCOUNT, "order",
                        ManagedV2Fixture.INITIAL_ORDER_VERSION);
                s.executeUpdate();
            }
        }
    }

    private static void assertOneRefund() throws Exception {
        assertOneRefund(1);
    }

    private static void assertOneRefund(int responses) throws Exception {
        assertThat(count("SELECT count(*) FROM cfa_refund.refund")).isOne();
        assertThat(count("SELECT count(*) FROM cfa_refund.refund_receipt")).isOne();
        assertThat(count("SELECT refundable_minor FROM cfa_refund.orders WHERE order_id='order'")).isEqualTo(400);
        assertThat(count("SELECT version FROM cfa_refund.orders WHERE order_id='order'"))
            .isEqualTo(ManagedV2Fixture.INITIAL_ORDER_VERSION + 1);
        assertThat(count("SELECT count(*) FROM cfa_durable_command WHERE kind='RESPOND'")).isEqualTo(responses);
    }

    private static void bind(PreparedStatement s, Object... args) throws Exception {
        for (int i = 0; i < args.length; i++) {
            s.setObject(i + 1, args[i]);
        }
    }

    private static EffectiveProfile profile(String release) throws Exception {
        Map<String, Object> value;
        try (var in =
                ManagedV2ConsumerConformanceTest.class.getResourceAsStream("/managed-v2/profile-template.value.json")) {
            if (in == null) {
                throw new IllegalStateException("Missing strong profile fixture");
            }
            value = JSON.readValue(in.readAllBytes(), Map.class);
        }
        var execution = (Map<String, Object>) value.get("execution");
        execution.put("transactionDomainRef", "managed-v2-transaction");
        execution.put("qualificationRef",
                "sha256:"
                + EvidenceDigests.sha256(ManagedV2Publication.canonical(Map.of("kind",
                                "INTEGRATION_CONFORMANCE_INPUT_NOT_PRODUCTION_QUALIFICATION", "releaseRef", release,
                                "javaRuntime", System.getProperty("java.runtime.version")))));
        byte[] bytes = ManagedV2Publication.canonical(value);
        return ProfileReaderV1.readEffective(ManagedV2Publication.canonical(Map.of("value", value, "digest",
                        "sha256:" + EvidenceDigests.sha256(bytes))), 1_048_576);
    }

    /**
     * Same real-connection proxy pattern as TargetOnlyPostgresRefundAuthorityTest, restricted to the actual refund commit.
     */
    private static final class TargetCommitAckFault implements AutoCloseable {
        final AtomicBoolean failNextRefundCommit =
                new AtomicBoolean(true);
        final AtomicBoolean queryUnavailable =
                new AtomicBoolean();
        final AtomicInteger lostAcks = new AtomicInteger();
        final AtomicInteger refundUpdates = new AtomicInteger();
        final AtomicInteger unavailableReconciliations =
                new AtomicInteger();
        final AtomicInteger successfulReconciliations =
                new AtomicInteger();
        boolean holdFirstQueryUntilKilled;
        final CountDownLatch unavailableObserved = new CountDownLatch(1);
        final CountDownLatch reconciliationAllowed = new CountDownLatch(1);
        final AtomicReference<String> lostAckEffect =
                new AtomicReference<>();
        final AtomicReference<String> lostAckRun =
                new AtomicReference<>();

        String effectId() {
            return Objects.requireNonNull(lostAckEffect.get(), "Actual lost-ACK Effect not observed");
        }

        String runId() {
            return Objects.requireNonNull(lostAckRun.get(), "Actual lost-ACK Run not observed");
        }

        void awaitUnavailableObservation() throws InterruptedException {
            assertThat(unavailableObserved.await(45, TimeUnit.SECONDS)).as("Observed original receipt query while unavailable").isTrue();
        }

        void allowReconciliation() {
            queryUnavailable.set(false);
            reconciliationAllowed.countDown();
        }

        @Override
        public void close() {
            allowReconciliation();
        }

        DataSource wrap(DataSource source) {
            return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (
                                                                                                                                                       proxy,
                                                                                                                                                       method,
                                                                                                                                                       args
                                                                                                                                               ) -> {
                Object result = invoke(source, method, args);
                return method.getName().equals("getConnection") ? connection((Connection) result) : result;
            });
        }

        private Connection connection(Connection nativeConnection) {
            var refundMutation = new AtomicBoolean();
            return (Connection) Proxy.newProxyInstance(Connection.class
                .getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                Object result = invoke(nativeConnection, method, args);
                if (method.getName().equals("commit") && refundMutation.get()
                        && failNextRefundCommit.compareAndSet(true, false)) {
                    // The database really committed. Throw only after the native commit returned successfully.
                    var actual = EffectInvocation
                        .current()
                        .orElseThrow();
                    if (!actual.operation().equals("DISPATCH")) {
                        throw new AssertionError("Lost ACK must belong to the actual write dispatch");
                    }
                    lostAckRun.set(actual.runId());
                    lostAckEffect.set(actual.effectId());
                    queryUnavailable.set(true);
                    lostAcks.incrementAndGet();
                    throw new SQLException("injected target commit acknowledgement loss");
                }
                if (method.getName().equals("prepareStatement") && args[0] instanceof String sql) {
                    var statement = (PreparedStatement) result;
                    boolean mutation = sql.startsWith("UPDATE cfa_refund.refund_receipt SET state='COMMITTED'");
                    boolean receiptRead = sql.startsWith(
                            "SELECT account_id,resource_id,resource_namespace,intent_ref,state,receipt_ref,receipt_bytes,");
                    if (mutation || receiptRead) {
                        return Proxy.newProxyInstance(PreparedStatement.class
                            .getClassLoader(), new Class<?>[] {PreparedStatement.class}, (p, action, arguments) -> {
                            var actual = EffectInvocation.current();
                            boolean reconcile = receiptRead && actual.isPresent()
                                    && actual.orElseThrow().operation().equals("RECONCILE")
                                    && actual.orElseThrow().effectId().equals(lostAckEffect.get())
                                    && actual.orElseThrow().runId().equals(lostAckRun.get());
                            if (action.getName().equals("executeQuery") && reconcile && queryUnavailable.get()) {
                                if (unavailableReconciliations.compareAndSet(0, 1)) {
                                    unavailableObserved.countDown();
                                    if (!holdFirstQueryUntilKilled) {
                                        throw new SQLException("injected original receipt observation unavailable");
                                    }
                                }
                                // One failed observation is sufficient. Hold later queries so test scheduling cannot
                                // exhaust the real finite reconciliation budget before the independent observer runs.
                                if (!reconciliationAllowed.await(45, TimeUnit.SECONDS)) {
                                    throw new SQLException("test reconciliation gate timed out");
                                }
                            }
                            Object value = invoke(statement, action, arguments);
                            if (mutation && action.getName().equals("executeUpdate") && ((Integer) value) > 0) {
                                refundMutation.set(true);
                                refundUpdates.incrementAndGet();
                            }
                            if (action.getName().equals("executeQuery") && reconcile) {
                                successfulReconciliations.incrementAndGet();
                            }
                            return value;
                        });
                    }
                }
                return result;
            });
        }

        private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
            try {
                return method.invoke(target, args);
            } catch (InvocationTargetException failure) {
                throw failure.getCause();
            }
        }
    }

    private static void assertRecoveredToolOutput(SessionClient client, TurnRef turn, String originalReceiptRef)
            throws Exception {
        var page = ObservationReader.outputs(client.outputs(turn));
        int results = 0;
        var pages = new HashSet<String>();
        while (true) {
            for (var item : page.items()) {
                if (item.kind() == OutputRef.Kind.TOOL_RESULT) {
                    byte[] bytes = client.material(turn.sessionRef().scope(), item.contentRef());
                    var exact = ContentMaterials.readToolResultPayload(bytes, item.contentRef(), item.byteLength());
                    if (exact.payload().structuredJson().isPresent()) {
                        JsonNode output = JSON.readTree(exact.payload().structuredJson().orElseThrow());
                        if (output.has("receiptRef")) {
                            assertThat(output.path("receiptRef").asString()).isEqualTo(originalReceiptRef);
                            results++;
                        }
                    }
                }
            }
            if (page.nextPageRef().isEmpty()) {
                break;
            }
            String next = page.nextPageRef().orElseThrow();
            assertThat(pages.add(next)).isTrue();
            page = ObservationReader.outputs(client.outputs(turn, next));
        }
        assertThat(results).isOne();
    }

    /**
     * Separate-process entrypoint used only by the crash controller.
     */
    public static final class CrashProbe {
        public static void main(String[] args) throws Exception {
            if (args.length != 2 || !Set.of("prepare", "recover", "prepare-wait", "cancel-wait").contains(args[0])) {
                throw new IllegalArgumentException("Expected a crash fixture phase and an owned fixture directory");
            }
            Path directory = Path.of(args[1]).toRealPath();
            selectDatabases(ManagedV2Databases.open(args[0].endsWith("-wait")
                    ? "LONGO_MANAGED_V2_CANCEL_CRASH_TEST_URL" : "LONGO_MANAGED_V2_CRASH_TEST_URL"));
            try {
                new ManagedV2ConsumerConformanceTest().runCrashStage(args[0], directory);
            } finally {
                Files.writeString(directory.resolve(args[0] + "-closed"), "orderly-exit");
            }
        }
    }

    private void runCrashStage(String mode, Path directory) throws Exception {
        boolean preparing = mode.startsWith("prepare");
        boolean cancelWaiting = mode.endsWith("-wait");
        if (preparing) {
            migrateFreshScenario();
            seedTarget();
        }
        var faults = new TargetCommitAckFault();
        faults.holdFirstQueryUntilKilled = true;
        var target = new PostgresRefundAuthority(preparing && !cancelWaiting
                ? faults.wrap(databases.targetBroker())
                : databases.targetBroker(), TARGET, ACCOUNT, SOURCE.authorityId(),
                new PostgresRefundAuthority.TargetAccess("orders", "refund-slot", "credentials", "refund-logical",
                        "refund-target"), targetProtection, 10, databases.binding());
        var delayed = new DeferredHost();
        var runtime = new PostgresManagedRefundRuntime(delayed, target);
        var fixture = cancelWaiting
                ? new ManagedV2Fixture(databases.targetBroker(), TARGET, ACCOUNT, H, runtime, Duration.ofMinutes(10))
                : new ManagedV2Fixture(databases.targetBroker(), TARGET, ACCOUNT, H, runtime);
        var publication = new ManagedV2Publication();
        publication.prepare(fixture);
        var effective = profile(publication.manifest().digest());
        var resource = TargetResource.order(TARGET.authorityId(), TARGET.tenantId(), TARGET.applicationId(), ACCOUNT,
                "orders", "order");
        var originalKey = new BusinessKey(TARGET.authorityId(), TARGET.tenantId(), TARGET.applicationId(), "refund",
                "crash-original-request");
        try (var host = new ManagedV2Host(publication, effective, SOURCE, TARGET, H, ACCOUNT,
                fixture.deployment.runtime().generation(), directory);
                var ignored = faults) {
            var published = host.register(fixture);
            var catalog = ManagedReleaseCatalog.of(List.of(published));
            delayed.bind(host);
            if (preparing) {
                assertThat(target
                    .createRefundRequest(actor(A), originalKey, resource,
                            new RefundParameters("order", 100, ManagedV2Fixture.INITIAL_ORDER_VERSION))
                    .status())
                    .isEqualTo(PostgresRefundAuthority.Status.CONFIRMED);
                try (var serving = serve(runtime, publication, catalog, effective)) {
                    var a = serving.client("token-a", A);
                    var b = serving.client("token-b", B);
                    String parent = JSON.readTree(a.creationScope().bytes()).path("scope").asString();
                    var created = a.command("crash-create",
                            new CreateSession(parent, A,
                                    new CreateRequest(Optional.empty(), Optional.empty(), Optional.empty()),
                                    Optional.empty()));
                    SessionRef session = ((CommandReceipt.SessionCreated) created.result()).sessionRef();
                    assertOriginalBinding(serving, session, created);
                    Instant deadline = now().plusSeconds(600);
                    var submitted = a.command("crash-submit", crashSubmit(session, originalKey.businessKey(), deadline));
                    TurnRef turn = ((CommandReceipt.TurnAccepted) submitted.result()).turnRef();
                    InteractionRef interaction = awaitInteraction(turn);
                    grants.add(interaction);
                    var read = get(serving.uri(), "token-b", session.scope(), path(interaction));
                    assertThat(read.statusCode()).as("Reading original pending approval (%s)",
                            JSON.readTree(read.body()).path("error").path("code").asString("")).isEqualTo(200);
                    var view = ObservationReader.interaction(read.body()).interaction();
                    if (cancelWaiting) {
                        WaitingSnapshot waiting = assertOwnerSeesWaiting(a, turn, interaction);
                        SessionBinding frozen = assertOriginalBinding(serving, session, created);
                        writeFixture(directory.resolve("session-binding.material"), frozen.bytes());
                        writeFixture(directory.resolve("create.receipt"), CommandReceiptCodec.encode(created).bytes());
                        writeFixture(directory.resolve("submit.receipt"), CommandReceiptCodec.encode(submitted).bytes());
                        writeFixture(directory.resolve("waiting-page.json"), waiting.page());
                        String runId;
                        String waitId;
                        try (var connection = database.getConnection();
                                var query = connection.prepareStatement(
                                        "SELECT binding_run_id::text,source_wait_id::text FROM cfa_durable_inbox "
                                        + "WHERE interaction_id=? AND interaction_state='OPEN'")) {
                            query.setString(1, interaction.interactionId());
                            try (var row = query.executeQuery()) {
                                assertThat(row.next()).isTrue();
                                runId = row.getString(1);
                                waitId = row.getString(2);
                                assertThat(row.next()).isFalse();
                            }
                        }
                        var state = Map.ofEntries(Map.entry("schema", "cfa.test.managed-v2-wait-crash/1"),
                                Map.entry("releaseRef", published.releaseRef()), Map.entry("parent", parent),
                                Map.entry("scope", session.scope()), Map.entry("sessionId", session.sessionId()),
                                Map.entry("turnId", turn.turnId()), Map.entry("interactionId", interaction.interactionId()),
                                Map.entry("revision", Long.toString(view.revision())),
                                Map.entry("preparedCallRef", view.preparedCallRef()), Map.entry("runId", runId),
                                Map.entry("waitId", waitId), Map.entry("startupRef", host.startupAttestation().digest()),
                                Map.entry("sessionBindingRef", frozen.digest()),
                                Map.entry("deadline", WireScalars.microInstant(deadline)),
                                Map.entry("approvalDeadline", WireScalars.microInstant(view.deadline())),
                                Map.entry("snapshotRef", waiting.snapshotRef()), Map.entry("pageRef", waiting.pageRef()),
                                Map.entry("turnRevision", Long.toString(waiting.turnRevision())),
                                Map.entry("pid", Long.toString(ProcessHandle.current().pid())));
                        assertThat(fixture.readExecutions()).isOne();
                        writeFixture(directory.resolve("checkpoint.json"), JSON.writeValueAsBytes(state));
                        System.out.println("MANAGED_V2_WAIT_READY");
                        System.out.flush();
                        if (!new CountDownLatch(1).await(90, TimeUnit.SECONDS)) {
                            throw new AssertionError("Crash controller did not kill its waiting service JVM");
                        }
                        return;
                    }
                    var response = new Respond(interaction, B,
                            new RespondRequest(view.revision(), new Approve(view.preparedCallRef())), Optional.empty());
                    var accepted = b.command("crash-response", response);
                    faults.awaitUnavailableObservation();
                    awaitSql("SELECT count(*) FROM cf_durable_effect WHERE run_id::text=? AND effect_id::text=? "
                            + "AND unknown_since IS NOT NULL AND dispatch_attempts=1 AND review_required_at IS NULL",
                            faults.runId(), faults.effectId());
                    assertThat(
                            count("SELECT count(*) FROM cfa_durable_receipt WHERE run_id=? AND effect_id=? "
                                    + "AND operation='tool'", faults.runId(), faults.effectId()))
                        .isZero();
                    assertOneRefund();
                    PreparedCall prepared;
                    try (var c = database.getConnection()) {
                        prepared = PreparedCall.read(PostgresSessionMaterials.read(c, serving.settings(),
                                        view.preparedCallRef(), PreparedCall.SCHEMA), view.preparedCallRef());
                    }
                    var observer = new PostgresRefundAuthority(databases.targetBroker(), TARGET, ACCOUNT,
                            SOURCE.authorityId(),
                            new PostgresRefundAuthority.TargetAccess("orders", "refund-slot", "credentials",
                                    "refund-logical", "refund-target"), targetProtection, 10, databases.binding());
                    var committed = observer.queryRefund(prepared.operation(), resource, H).value().orElseThrow();
                    assertThat(fixture.readExecutions()).isOne();
                    assertThat(faults.lostAcks).hasValue(1);
                    SessionBinding frozenBinding = assertOriginalBinding(serving, session, created);
                    writeFixture(directory.resolve("session-binding.material"), frozenBinding.bytes());
                    writeFixture(directory.resolve("create.receipt"), CommandReceiptCodec.encode(created).bytes());
                    writeFixture(directory.resolve("submit.receipt"), CommandReceiptCodec.encode(submitted).bytes());
                    writeFixture(directory.resolve("response.receipt"), CommandReceiptCodec.encode(accepted).bytes());
                    writeFixture(directory.resolve("target.receipt"), committed.receipt().bytes());
                    var state = Map.ofEntries(Map.entry("schema", "cfa.test.managed-v2-crash/1"),
                            Map.entry("releaseRef", published.releaseRef()), Map.entry("parent", parent),
                            Map.entry("scope", session.scope()), Map.entry("sessionId", session.sessionId()),
                            Map.entry("turnId", turn.turnId()), Map.entry("interactionId", interaction.interactionId()),
                            Map.entry("revision", Long.toString(view.revision())),
                            Map.entry("preparedCallRef", prepared.digest()), Map.entry("runId", faults.runId()),
                            Map.entry("effectId", faults.effectId()),
                            Map.entry("startupRef", host.startupAttestation().digest()),
                            Map.entry("sessionBindingRef", frozenBinding.digest()),
                            Map.entry("deadline",
                                    WireScalars.microInstant(deadline)),
                            Map.entry("pid", Long.toString(ProcessHandle.current().pid())),
                            Map.entry("receiptRef", committed.receipt().digest()));
                    writeFixture(directory.resolve("checkpoint.json"), JSON.writeValueAsBytes(state));
                    System.out.println("MANAGED_V2_UNKNOWN_READY");
                    System.out.flush();
                    if (!new CountDownLatch(1).await(90, TimeUnit.SECONDS)) {
                        throw new AssertionError("Crash controller did not kill its owned service JVM");
                    }
                }
            } else {
                var state = JSON.readTree(Files.readAllBytes(directory.resolve("checkpoint.json")));
                assertThat(state.path("schema").asString()).isEqualTo(cancelWaiting
                        ? "cfa.test.managed-v2-wait-crash/1" : "cfa.test.managed-v2-crash/1");
                assertThat(published.releaseRef()).isEqualTo(state.path("releaseRef").asString());
                assertThat(host.startupAttestation().digest()).isNotEqualTo(state.path("startupRef").asString());
                assertThat(Long.toString(ProcessHandle.current().pid())).isNotEqualTo(state.path("pid").asString());
                // No Host Session/Step map is restored. Only production retained CAS facts may establish old identity.
                delayed.bindingFailure = 1;
                var session = SessionRef.of(state.path("scope").asString(), state.path("sessionId").asString());
                var turn = TurnRef.of(session, state.path("turnId").asString());
                var interaction = InteractionRef.of(turn, state.path("interactionId").asString());
                grants.add(interaction);
                long revokedRevision = cancelWaiting ? 0 : revokeRecoveryAccess(target);
                String run = state.path("runId").asString(), effect = state.path("effectId").asString();
                long previousQueries = cancelWaiting ? 0 : count(
                        "SELECT reconcile_attempts FROM cf_durable_effect WHERE run_id::text=? AND effect_id::text=?",
                        run, effect);
                try (var serving = serve(runtime, publication, catalog, effective)) {
                    if (!cancelWaiting) {
                        // Observe a completed, still-unknown reconciliation from this service before restoring access.
                        awaitSql("SELECT count(*) FROM cf_durable_effect WHERE run_id::text=? AND effect_id::text=? "
                                + "AND status='UNKNOWN' AND dispatch_attempts=1 AND reconcile_attempts>? "
                                + "AND review_required_at IS NULL", run, effect, previousQueries);
                        verifyDeniedReceipt(target, serving.settings(), state, resource);
                        assertThat(target.setPermission(ADMIN, H, PostgresRefundAuthority.Action.TARGET_RECONCILE,
                                null, true, revokedRevision).value()).contains(revokedRevision + 1);
                        awaitSql("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'",
                                turn.turnId());
                    }
                    var a = serving.client("token-a", A);
                    var b = serving.client("token-b", B);
                    var create = a.command("crash-create",
                            new CreateSession(state.path("parent").asString(), A,
                                    new CreateRequest(Optional.empty(), Optional.empty(), Optional.empty()),
                                    Optional.empty()));
                    var submit = a.command("crash-submit",
                            crashSubmit(session, originalKey.businessKey(),
                                    Instant.parse(state.path("deadline").asString())));
                    assertThat(CommandReceiptCodec.encode(create).bytes())
                        .containsExactly(Files.readAllBytes(directory.resolve("create.receipt")));
                    SessionBinding originalBinding = assertOriginalBinding(serving, session, create);
                    assertThat(originalBinding.digest()).isEqualTo(state.path("sessionBindingRef").asString());
                    assertThat(originalBinding.bytes())
                        .containsExactly(Files.readAllBytes(directory.resolve("session-binding.material")));
                    assertThat(delayed.bindingPreparations.get()).isZero();
                    assertThat(CommandReceiptCodec.encode(submit).bytes())
                        .containsExactly(Files.readAllBytes(directory.resolve("submit.receipt")));
                    if (cancelWaiting) {
                        cancelRecoveredWait(directory, state, serving, fixture, a, b, turn, interaction, host);
                        return;
                    }
                    var response = b.command("crash-response",
                            new Respond(interaction, B,
                                    new RespondRequest(Long.parseLong(state.path("revision").asString()),
                                            new Approve(state.path("preparedCallRef").asString())), Optional.empty()));
                    assertThat(CommandReceiptCodec.encode(response).bytes())
                        .containsExactly(Files.readAllBytes(directory.resolve("response.receipt")));
                    awaitSql("SELECT count(*) FROM cf_durable_effect WHERE run_id::text=? AND effect_id::text=? "
                            + "AND status='COMPLETED' AND dispatch_attempts=1 AND reconcile_attempts>=2",
                            state.path("runId").asString(), state.path("effectId").asString());
                    PreparedCall prepared;
                    try (var c = database.getConnection()) {
                        String ref = state.path("preparedCallRef").asString();
                        prepared = PreparedCall.read(PostgresSessionMaterials.read(c, serving.settings(), ref,
                                        PreparedCall.SCHEMA), ref);
                    }
                    var recovered = target.queryRefund(prepared.operation(), resource, H).value().orElseThrow();
                    assertThat(recovered.receipt().bytes())
                        .containsExactly(Files.readAllBytes(directory.resolve("target.receipt")));
                    assertThat(recovered.receipt().digest()).isEqualTo(state.path("receiptRef").asString());
                    assertRecoveredToolOutput(a, turn, recovered.receipt().digest());
                    assertOneRefund();
                    assertThat(fixture.readExecutions()).isZero();
                    assertThat(serving.service().readiness().unhealthyDomains()).isZero();
                    writeFixture(directory.resolve("recovered.json"),
                            JSON.writeValueAsBytes(Map.of("status", "PASSED", "pid",
                                    Long.toString(ProcessHandle.current().pid()), "receiptRef",
                                    recovered.receipt().digest(), "startupRef", host.startupAttestation().digest())));
                    System.out.println("MANAGED_V2_NEW_JVM_RECOVERY_PASSED");
                }
            }
        }
    }

    private static long revokeRecoveryAccess(PostgresRefundAuthority target) throws Exception {
        // A target administrator withdraws both grants while the original service is down.
        long revision = count("SELECT security_revision FROM cfa_refund.security_guard");
        assertThat(target.setPermission(ADMIN, H, PostgresRefundAuthority.Action.TARGET_EXECUTE, null, false, revision)
                .value()).contains(revision + 1);
        assertThat(target.setPermission(ADMIN, H, PostgresRefundAuthority.Action.TARGET_RECONCILE, null, false, revision + 1)
                .value()).contains(revision + 2);
        return revision + 2;
    }

    private static void verifyDeniedReceipt(PostgresRefundAuthority target, SessionContractSettings settings,
            JsonNode state, TargetResource resource) throws Exception {
        String ref = state.path("preparedCallRef").asString();
        PreparedCall prepared;
        try (var connection = database.getConnection()) {
            prepared = PreparedCall.read(PostgresSessionMaterials.read(connection, settings, ref, PreparedCall.SCHEMA), ref);
        }
        var denied = target.queryRefund(prepared.operation(), resource, H);
        assertThat(denied.status()).isEqualTo(PostgresRefundAuthority.Status.DENIED);
        assertThat(denied.value()).isEmpty();
        String run = state.path("runId").asString(), effect = state.path("effectId").asString();
        assertThat(count("SELECT count(*) FROM cf_durable_effect WHERE run_id::text=? AND effect_id::text=? "
                + "AND unknown_since IS NOT NULL AND dispatch_attempts=1", run, effect)).isOne();
        assertThat(count("SELECT count(*) FROM cfa_durable_receipt WHERE run_id=? AND effect_id=? AND operation='tool'",
                run, effect)).isZero();
        assertThat(count("SELECT count(*) FROM cfa_refund.refund")).isOne();
        System.out.println("MANAGED_V2_RECOVERY_QUERY_DENIED_NO_SOURCE_RECEIPT");
    }

    private void cancelRecoveredWait(Path directory, JsonNode state, Serving serving, ManagedV2Fixture fixture,
            SessionClient owner, SessionClient approver, TurnRef turn, InteractionRef interaction,
            ManagedV2Host host) throws Exception {
        var pending = ObservationReader
            .interaction(get(serving.uri(), "token-b", turn.sessionRef().scope(), path(interaction)).body())
            .interaction();
        assertThat(pending.state()).isEqualTo(InteractionView.State.PENDING);
        assertThat(pending.preparedCallRef()).isEqualTo(state.path("preparedCallRef").asString());
        assertThat(pending.deadline()).isEqualTo(Instant.parse(state.path("approvalDeadline").asString()));
        var waiting = new WaitingSnapshot(state.path("snapshotRef").asString(), state.path("pageRef").asString(),
                Files.readAllBytes(directory.resolve("waiting-page.json")), state.path("turnRevision").asLong());
        var input = new CancelTurn(turn, A, Optional.empty());
        var cancelled = owner.command("cancel-original-crashed-wait", input);
        awaitSql("SELECT count(*) FROM cfa_durable_command WHERE command_id=? AND application='APPLIED' "
                + "AND ack_basis='CANCEL_CALL_ACK' AND ack_delivery_no>=1", cancelled.commandRef().commandId());
        awaitSql("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'", turn.turnId());
        assertThat(CommandReceiptCodec.encode(owner.command("cancel-original-crashed-wait", input)).bytes())
            .containsExactly(CommandReceiptCodec.encode(cancelled).bytes());
        assertTerminalPreservesWaitingSnapshot(owner, turn, waiting);
        assertThat(ObservationReader.turn(owner.turn(turn)).turn().progress().termination().orElseThrow().reason().name())
            .isEqualTo("CANCELLED");
        var closed = ObservationReader
            .interaction(get(serving.uri(), "token-b", turn.sessionRef().scope(), path(interaction)).body())
            .interaction();
        assertThat(closed.state()).isEqualTo(InteractionView.State.SUPERSEDED);
        assertThat(closed.preparedCallRef()).isEqualTo(pending.preparedCallRef());
        assertThat(closed.deadline()).isEqualTo(pending.deadline());
        assertThat(closed.responseCommandRef()).isEmpty();
        assertThatThrownBy(() -> approver.command("late-crashed-wait-approval",
                new Respond(interaction, B,
                        new RespondRequest(state.path("revision").asLong(), new Approve(pending.preparedCallRef())),
                        Optional.empty())))
            .isInstanceOfSatisfying(SessionClientException.class, failure -> {
                assertThat(failure.status()).isEqualTo(409);
                assertThat(failure.errorDeclaration().orElseThrow().error().code()).isEqualTo("TARGET_TERMINAL");
                assertThat(failure.errorDeclaration().orElseThrow().error().admissionKnowledge())
                    .isEqualTo(ErrorInfo.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT);
            });
        assertThat(fixture.readExecutions()).as("recovery must not re-execute the original read tool").isZero();
        assertThat(serving.service().readiness().unhealthyDomains()).isZero();
        writeFixture(directory.resolve("cancel.receipt"), CommandReceiptCodec.encode(cancelled).bytes());
        writeFixture(directory.resolve("recovered.json"),
                JSON.writeValueAsBytes(Map.of("status", "PASSED", "pid", Long.toString(ProcessHandle.current().pid()),
                        "startupRef", host.startupAttestation().digest(), "cancelCommandId",
                        cancelled.commandRef().commandId(), "runId", state.path("runId").asString(),
                        "waitId", state.path("waitId").asString(), "preparedCallRef", pending.preparedCallRef(),
                        "closedState", closed.state().name())));
        System.out.println("MANAGED_V2_WAIT_CANCEL_RECOVERY_PASSED");
    }

    private static Submit crashSubmit(SessionRef session, String request, Instant deadline) {
        return new Submit(session, A,
                new SubmitRequest(new UserInput(List.of(MessageContent.text("Refund the original request exactly")),
                                Optional.of(Map.of("refundRequestId", request))), Optional.empty(), OptionalLong.empty(),
                        Optional.of(deadline)), Optional.empty());
    }

    private static void writeFixture(Path destination, byte[] bytes) throws IOException {
        Files.write(destination, bytes, StandardOpenOption.CREATE_NEW);
    }

    private static final class DeferredHost
            implements ManagedRefundHost {
        private ManagedV2Host bound;
        private Runnable beforeDispatch = () -> {};
        private volatile int bindingFailure;
        private final AtomicInteger bindingPreparations =
                new AtomicInteger();

        synchronized void bind(ManagedV2Host host) {
            if (bound != null) {
                throw new IllegalStateException("Fixture host already bound");
            }
            bound = Objects.requireNonNull(host);
        }

        private synchronized ManagedV2Host host() {
            if (bound == null) {
                throw new IllegalStateException("Fixture host not bound");
            }
            return bound;
        }

        public ScopeContext sourceScope() {
            return SOURCE;
        }

        public SecurityAuthority securityAuthority() {
            return new SecurityAuthority("integration-test-iam", "managed-v2");
        }

        public ActorRef executor() {
            return H;
        }

        public Set<String> releaseRefs() {
            return host().releaseRefs();
        }

        public List<ToolLink> tools(String releaseRef) {
            host().publication(releaseRef);
            return List.of(new ToolLink(ManagedV2Fixture.READ_TOOL,
                            ContributionIdentity.of("harness.agent:"
                                    + "managed-v2-fixture", "1"), ManagedV2Fixture.classDigest(),
                            ManagedV2Fixture.READ_TOOL),
                    new ToolLink("refund",
                            ContributionIdentity.of("harness.agent:"
                                    + "managed-v2-fixture", "1"), ManagedV2Fixture.classDigest(), "refund", "orders",
                            "refund"),
                    new ToolLink(ManagedV2Fixture.REVISED_REFUND_TOOL,
                            ContributionIdentity.of("harness.agent:"
                                    + "managed-v2-fixture", "1"), ManagedV2Fixture.classDigest(),
                            ManagedV2Fixture.REVISED_REFUND_TOOL, "orders", "refund"));
        }

        public List<ModelLink> models(String releaseRef) {
            host().publication(releaseRef);
            return List.of(
                    new ModelLink(ContributionIdentity.of("harness.agent-"
                                    + "model:managed-v2-fixture", "1"), "managed-v2-test-model",
                            ManagedV2Fixture.classDigest(), "managed-v2-test-model"));
        }

        public ReleaseManifest publication(String ref) {
            return host().publication(ref);
        }

        public Optional<TargetResource> readTarget(
                ReadDisclosureSource source,
                ResourceBinding frozenResource) {
            return host().readTarget(source, frozenResource);
        }

        public SessionBindingResolver.Prepared prepareSession(TrustedOwner owner, ReleaseManifest release,
                String definitionDigest, EffectiveProfile effectiveProfile) {
            bindingPreparations.incrementAndGet();
            if (bindingFailure == 1) {
                throw new IllegalStateException("Fixture binding authority unavailable");
            }
            var prepared = host().prepareSession(owner, release, definitionDigest, effectiveProfile);
            if (bindingFailure == 2) {
                return SessionBindingResolver.Prepared.closed(release, prepared.executionRegistration(),
                        definitionDigest, effectiveProfile, prepared.resourceBindings(), prepared.modelBindings(),
                        prepared.resolvedDefaults(),
                        prepared
                            .blocks()
                            .stream()
                            .filter(b -> !b.digest().equals(prepared.resolvedDefaults().content().digest()))
                            .toList());
            }
            if (bindingFailure == 3) {
                return SessionBindingResolver.Prepared.closed(release, prepared.executionRegistration(), "a".repeat(64),
                        effectiveProfile, prepared.resourceBindings(), prepared.modelBindings(),
                        prepared.resolvedDefaults(), prepared.blocks());
            }
            return prepared;
        }

        public void verifySessionBinding(SessionBinding frozen, ExecutionRegistration registration) {
            host().verifySessionBinding(frozen, registration);
        }

        public RuntimeEvidence materializationRuntime(ReleaseManifest release, DurableStepEvidence actualStep,
                EffectInvocation actual) {
            return host().materializationRuntime(release, actualStep, actual);
        }

        public DispatchInputs dispatch(PreparedCall original,
                EffectInvocation actual) {
            beforeDispatch.run();
            return host().dispatch(original, actual);
        }

        public byte[] content(String ref, String schema) {
            return host().content(ref, schema);
        }

        public InputStream openArtifact(String ref) {
            return host().openArtifact(ref);
        }

        public void retainArtifact(String ref, long length, TurnRef owner) {
            host().retainArtifact(ref, length, owner);
        }
    }

    private record Grant(ActorRef actor, String action, Long limit) {}

    private record Serving(ManagedAgentService service, SessionHttpServer http, SessionContractSettings settings)
            implements AutoCloseable {
        URI uri() {
            return http.uri();
        }

        SessionClient client(String token, IntentActor actor) {
            return new SessionClient(uri(), () -> token, actor, Duration.ofSeconds(15));
        }

        public void close() {
            Throwable failure = null;
            try {
                http.close();
            } catch (RuntimeException | Error cleanup) {
                failure = cleanup;
            }
            try {
                service.close();
            } catch (RuntimeException | Error cleanup) {
                if (failure == null) failure = cleanup;
                else if (cleanup != failure) failure.addSuppressed(cleanup);
            }
            if (failure instanceof RuntimeException runtime) throw runtime;
            if (failure instanceof Error error) throw error;
        }
    }
}
