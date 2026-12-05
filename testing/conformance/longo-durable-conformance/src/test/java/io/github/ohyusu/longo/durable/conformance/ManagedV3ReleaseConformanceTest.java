package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingIdentity;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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
import io.github.ohyusu.longo.durable.business.PostgresRefundAuthority;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentApplication;
import io.github.ohyusu.longo.durable.postgres.PostgresSessionMaterials;
import io.github.ohyusu.longo.durable.postgres.PostgresSessionBindings;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.http.SessionPrincipal;
import io.github.ohyusu.longo.http.SessionHttpServer;
import io.github.ohyusu.longo.protocol.decode.ContentMaterials;
import io.github.ohyusu.longo.protocol.decode.ObservationReader;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.service.*;
import com.alibaba.compileflow.durable.api.run.ProcessStopPolicy;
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
import java.util.concurrent.TimeUnit;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import java.nio.file.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Real two-endpoint, two-process Release routing oracle. Integration qualification only.
 */
@Execution(ExecutionMode.SAME_THREAD)
class ManagedV3ReleaseConformanceTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String DOMAIN = "managed-v3-execution", NAMESPACE = "managed-v3-materials", ACCOUNT = "account";
    private static final ScopeContext SOURCE = new ScopeContext("managed-v3-cfa", "tenant-v3", "refund-app");
    private static final ScopeContext TARGET = new ScopeContext("managed-v3-target", "tenant-v3", "refund-app");
    private static final IntentActor A = new IntentActor("fixture-iam", "submitter-a", ActorKind.HUMAN);
    private static final IntentActor B = new IntentActor("fixture-iam", "approver-b", ActorKind.HUMAN);
    private static final ActorRef H = new ActorRef("fixture-iam", "executor-h", ActorRef.Kind.SERVICE);
    private static final ActorRef ADMIN = new ActorRef("fixture-iam", "target-admin", ActorRef.Kind.SERVICE);
    private static DataSource database;
    private static ManagedV2Databases databases;
    private static final MaterialProtection SOURCE_PROTECTION = protection(NAMESPACE, SOURCE, 11);
    private static final MaterialProtection TARGET_PROTECTION = protection("managed-v3-target-materials", TARGET, 12);
    private static final byte[] INBOX_KEY = HexFormat
        .of()
        .parseHex(EvidenceDigests.sha256("managed-v3-inbox".getBytes(StandardCharsets.UTF_8)));
    private static final Set<InteractionRef> grants = ConcurrentHashMap.newKeySet();
    @TempDir
    Path temporary;

    @Test
    @EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_V3_TEST_URL", matches = ".+")
    void originalReleaseWaitSurvivesNewJvmAndNewDefaultRoutesOnlyNewSessions() throws Exception {
        Path directory = Files.createDirectory(temporary.resolve("original-records"));
        Path prepareLog = temporary.resolve("prepare.log"), recoverLog = temporary.resolve("recover.log");
        databases = ManagedV2Databases.open("LONGO_MANAGED_V3_TEST_URL");
        database = databases.source();
        Process first = null, second = null;
        Throwable failure = null;
        try (var endpoint1 = new ManagedV3HttpModel.Endpoint("R1");
                var endpoint2 = new ManagedV3HttpModel.Endpoint("R2")) {
            first = launch("prepare", directory, prepareLog, endpoint1.uri(), endpoint2.uri());
            awaitCheckpoint(first, directory.resolve("checkpoint.json"), prepareLog);
            JsonNode original = JSON.readTree(Files.readAllBytes(directory.resolve("checkpoint.json")));
            assertThat(first.pid()).isEqualTo(Long.parseLong(original.path("pid").asText()));
            assertThat(first.isAlive()).isTrue();
            assertThat(endpoint1.requests).hasValue(2);
            assertThat(endpoint2.requests).hasValue(0);
            assertThat(endpoint1.failures).isEmpty();
            assertThat(endpoint2.failures).isEmpty();
            assertThat(
                    count("SELECT count(*) FROM cfa_durable_inbox WHERE turn_id=? AND interaction_state='OPEN'",
                            original.path("turnId").asText()))
                .isOne();
            assertThat(count("SELECT count(*) FROM cfa_refund.refund")).isZero();
            assertThat(count("SELECT count(*) FROM cfa_refund.refund_receipt")).isZero();
            first.destroyForcibly();
            assertThat(first.waitFor(10, TimeUnit.SECONDS)).isTrue();
            assertThat(first.exitValue()).isNotZero();
            assertThat(Files.exists(directory.resolve("prepare-closed"))).isFalse();
            second = launch("recover", directory, recoverLog, endpoint1.uri(), endpoint2.uri());
            assertThat(second.pid()).isNotEqualTo(first.pid());
            assertThat(second.waitFor(180, TimeUnit.SECONDS)).as("bounded two-Release new-JVM recovery").isTrue();
            assertThat(second.exitValue()).withFailMessage("Recovery failed: %s", boundedLog(recoverLog)).isZero();
            JsonNode recovered = JSON.readTree(Files.readAllBytes(directory.resolve("recovered.json")));
            assertThat(recovered.path("release1").asText()).isEqualTo(original.path("release1").asText());
            assertThat(recovered.path("registration1").asText()).isEqualTo(original.path("registration1").asText());
            assertThat(recovered.path("definition1").asText()).isEqualTo(original.path("definition1").asText());
            assertThat(recovered.path("release2").asText()).isNotEqualTo(original.path("release1").asText());
            assertThat(recovered.path("registration2").asText()).isNotEqualTo(original.path("registration1").asText());
            assertThat(recovered.path("definition2").asText()).isNotEqualTo(original.path("definition1").asText());
            assertThat(endpoint1.requests).hasValue(5);
            assertThat(endpoint2.requests).hasValue(2);
            assertThat(endpoint1.failures).isEmpty();
            assertThat(endpoint2.failures).isEmpty();
            assertBusiness();
            assertThat(count("SELECT count(*) FROM cfa_durable_session_head")).isEqualTo(2);
            assertThat(count("SELECT count(*) FROM cfa_durable_submission WHERE state='TERMINAL'")).isEqualTo(3);
            assertThat(count("SELECT count(*) FROM cfa_durable_command WHERE kind='RESPOND' AND application='APPLIED'")).isOne();
            assertThat(
                    count(
                            "SELECT count(*) FROM cfa_durable_admission a JOIN cfa_durable_session_head h ON h.scope_"
                            + "id=a.scope_id AND h.session_id=a.session_id JOIN cf_durable_run r ON r.run_id=a.run_id "
                            + "WHERE r.execution_requirement_ref=h.execution_requirement_ref"))
                .isEqualTo(3);
            retainEvidence(directory,
                    Map.of("scope", "INTEGRATION_TEST_ONLY", "original", original, "recovered", recovered,
                            "httpR1Entries", endpoint1.requests.get(), "httpR2Entries", endpoint2.requests.get(),
                            "httpR1Requests", List.copyOf(endpoint1.observedRequests), "httpR2Requests",
                            List.copyOf(endpoint2.observedRequests), "refundCount",
                            count("SELECT count(*) FROM cfa_refund.refund")));
        } catch (Exception | Error primary) {
            failure = primary;
            throw primary;
        } finally {
            cleanup(first, second, prepareLog, recoverLog, "prepare", "recover", failure);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_V3_UNKNOWN_TEST_URL", matches = ".+")
    void unknownOriginalReleaseWriteReconcilesAfterNewJvmAndNewDefaultWithoutRedispatch() throws Exception {
        Path directory = Files.createDirectory(temporary.resolve("unknown-original-records"));
        Path prepareLog = temporary.resolve("unknown-prepare.log"), recoverLog =
                temporary.resolve("unknown-recover.log");
        databases = ManagedV2Databases.open("LONGO_MANAGED_V3_UNKNOWN_TEST_URL");
        database = databases.source();
        Process first = null, second = null;
        Throwable failure = null;
        try (var endpoint1 = new ManagedV3HttpModel.Endpoint("R1");
                var endpoint2 = new ManagedV3HttpModel.Endpoint("R2")) {
            first = launch("unknown-prepare", directory, prepareLog, endpoint1.uri(), endpoint2.uri());
            awaitUnknownCheckpoint(first, directory.resolve("checkpoint.json"), prepareLog);
            JsonNode original = JSON.readTree(Files.readAllBytes(directory.resolve("checkpoint.json")));
            assertThat(first.pid()).isEqualTo(Long.parseLong(original.path("pid").asText()));
            assertThat(first.isAlive()).isTrue();
            assertThat(endpoint1.requests).hasValue(2);
            assertThat(endpoint2.requests).hasValue(0);
            assertThat(original.path("literalUnknownObserved").asBoolean()).isTrue();
            assertNativeUnknown(original);
            assertThat(
                    count("SELECT count(*) FROM cfa_durable_receipt WHERE run_id=? AND effect_id=? AND operation='tool'",
                            original.path("runId").asText(), original.path("effectId").asText()))
                .isZero();
            assertBusiness();
            assertTargetOriginal(original);
            byte[] receipt = Files.readAllBytes(directory.resolve("target.receipt"));
            first.destroyForcibly();
            assertThat(first.waitFor(10, TimeUnit.SECONDS)).isTrue();
            assertThat(first.exitValue()).isNotZero();
            assertThat(Files.exists(directory.resolve("unknown-prepare-closed"))).isFalse();
            assertNativeUnknown(original);
            assertBusiness();
            assertTargetOriginal(original);
            second = launch("unknown-recover", directory, recoverLog, endpoint1.uri(), endpoint2.uri());
            assertThat(second.pid()).isNotEqualTo(first.pid());
            assertThat(second.waitFor(180, TimeUnit.SECONDS)).as("bounded original UNKNOWN recovery under R2 default").isTrue();
            assertThat(second.exitValue()).withFailMessage("UNKNOWN recovery failed: %s", boundedLog(recoverLog)).isZero();
            JsonNode recovered = JSON.readTree(Files.readAllBytes(directory.resolve("recovered.json")));
            for (String exact :
                    List.of("release1", "registration1", "definition1", "requirement1", "preparedCallRef",
                            "approvalFactRef", "dispatchRef", "receiptRef", "runId", "effectId")) {
                assertThat(recovered.path(exact).asText()).as(exact).isEqualTo(original.path(exact).asText());
            }
            assertThat(recovered.path("release2").asText()).isNotEqualTo(original.path("release1").asText());
            assertThat(recovered.path("registration2").asText()).isNotEqualTo(original.path("registration1").asText());
            assertThat(recovered.path("definition2").asText()).isNotEqualTo(original.path("definition1").asText());
            assertThat(recovered.path("refundUpdates").asInt()).isZero();
            assertThat(recovered.path("lostAcks").asInt()).isZero();
            assertThat(recovered.path("originalSuccessfulReconciliations").asInt()).isPositive();
            assertThat(Files.readAllBytes(directory.resolve("target.receipt"))).containsExactly(receipt);
            assertThat(endpoint1.requests).hasValue(3);
            assertThat(endpoint2.requests).hasValue(2);
            assertThat(endpoint1.failures).isEmpty();
            assertThat(endpoint2.failures).isEmpty();
            assertThat(
                    count("SELECT count(*) FROM cf_durable_effect WHERE run_id::text=? AND effect_id::text=? AND "
                            + "status='COMPLETED' AND unknown_since IS NULL AND dispatch_attempts=1 AND reconcile_"
                            + "attempts>=2", original.path("runId").asText(), original.path("effectId").asText()))
                .isOne();
            assertThat(
                    count("SELECT count(*) FROM cfa_durable_receipt WHERE run_id=? AND effect_id=? AND operation='tool'",
                            original.path("runId").asText(), original.path("effectId").asText()))
                .isOne();
            assertThat(count("SELECT count(*) FROM cfa_durable_submission WHERE state='TERMINAL'")).isEqualTo(2);
            assertThat(count("SELECT count(*) FROM cfa_durable_session_head")).isEqualTo(2);
            assertThat(count("SELECT count(*) FROM cfa_durable_command WHERE kind='RESPOND' AND application='APPLIED'")).isOne();
            assertThat(
                    count(
                            "SELECT count(*) FROM cfa_durable_admission a JOIN cfa_durable_session_head h ON h.scope_"
                            + "id=a.scope_id AND h.session_id=a.session_id JOIN cf_durable_run r ON r.run_id=a.run_id "
                            + "WHERE r.execution_requirement_ref=h.execution_requirement_ref"))
                .isEqualTo(2);
            assertBusiness();
            assertTargetOriginal(original);
            retainUnknownEvidence(directory,
                    Map.of("scope", "INTEGRATION_TEST_ONLY", "original", original, "recovered", recovered,
                            "httpR1Entries", endpoint1.requests.get(), "httpR2Entries", endpoint2.requests.get(),
                            "httpR1Requests", List.copyOf(endpoint1.observedRequests), "httpR2Requests",
                            List.copyOf(endpoint2.observedRequests), "nativeDispatchAttempts",
                            count("SELECT dispatch_attempts FROM cf_durable_effect WHERE run_id::text=? AND effect_"
                                    + "id::text=?", original.path("runId").asText(), original
                                        .path("effectId")
                                        .asText()), "nativeReconcileAttempts",
                            count("SELECT reconcile_attempts FROM cf_durable_effect WHERE run_id::text=? AND effect_"
                                    + "id::text=?", original.path("runId").asText(), original
                                        .path("effectId")
                                        .asText())));
        } catch (Exception | Error primary) {
            failure = primary;
            throw primary;
        } finally {
            cleanup(first, second, prepareLog, recoverLog, "unknown-prepare", "unknown-recover", failure);
        }
    }

    private static void assertNativeUnknown(JsonNode original) throws Exception {
        // A running RECONCILE retains UNKNOWN business knowledge; it is never a new DISPATCH.
        assertThat(
                count("SELECT count(*) FROM cf_durable_effect WHERE run_id::text=? AND effect_id::text=? AND "
                        + "unknown_since IS NOT NULL AND dispatch_attempts=1 AND review_required_at IS NULL AND "
                        + "(status='UNKNOWN' OR (status='RUNNING' AND running_operation='RECONCILE'))",
                        original.path("runId").asText(), original.path("effectId").asText()))
            .isOne();
    }

    private static void assertTargetOriginal(JsonNode state) throws Exception {
        assertThat(
                count("SELECT count(*) FROM cfa_refund.refund_receipt WHERE business_key='v3-unknown-original-"
                        + "request' AND state='COMMITTED' AND prepared_ref=? AND approval_ref=? AND dispatch_ref=? "
                        + "AND receipt_ref=?", state.path("preparedCallRef").asText(),
                        state.path("approvalFactRef").asText(), state.path("dispatchRef").asText(),
                        state.path("receiptRef").asText()))
            .isOne();
    }

    private static void awaitUnknownCheckpoint(Process child, Path checkpoint, Path log) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(180).toNanos();
        while (System.nanoTime() < deadline) {
            if (Files.exists(checkpoint) && boundedLog(log).contains("MANAGED_V3_UNKNOWN_READY")) {
                return;
            }
            assertThat(child.isAlive()).withFailMessage("UNKNOWN preparation failed: %s", boundedLog(log)).isTrue();
            Thread.sleep(25);
        }
        throw new AssertionError("UNKNOWN checkpoint timed out: " + boundedLog(log));
    }

    private static void retainUnknownEvidence(Path directory, Map<String, ?> oracle) throws Exception {
        String destination = System.getenv("LONGO_MANAGED_TEST_EVIDENCE");
        if (destination == null) {
            return;
        }
        Path target = Files.createDirectories(Path.of(destination));
        Files.write(target.resolve("v3-unknown-routing-oracle.json"), JSON.writeValueAsBytes(oracle),
                StandardOpenOption.CREATE_NEW);
        for (String file :
                List.of("checkpoint.json", "recovered.json", "create.receipt", "submit.receipt", "response.receipt",
                        "target.receipt", "target.dispatch", "target.result", "original.prepared", "original.approval",
                        "session.binding", "execution.registration", "execution.requirement")) {
            Files.copy(directory.resolve(file), target.resolve("v3-unknown-" + file));
        }
    }

    public static final class Probe {
        public static void main(String[] args) throws Exception {
            if (args.length != 4
                    || !Set.of("prepare", "recover", "unknown-prepare", "unknown-recover").contains(args[0])) {
                throw new IllegalArgumentException("Exact owned V3 stage required");
            }
            Path directory = Path.of(args[1]).toRealPath();
            boolean unknown = args[0].startsWith("unknown-");
            databases = ManagedV2Databases.open(unknown ? "LONGO_MANAGED_V3_UNKNOWN_TEST_URL" : "LONGO_MANAGED_V3_TEST_URL");
            database = databases.source();
            try {
                if (unknown) {
                    runUnknownStage(args[0], directory, URI.create(args[2]), URI.create(args[3]));
                } else {
                    runStage(args[0], directory, URI.create(args[2]), URI.create(args[3]));
                }
            } finally {
                Files.writeString(directory.resolve(args[0] + "-closed"), "orderly-exit", StandardOpenOption.CREATE_NEW);
            }
        }
    }

    private static void runStage(String mode, Path directory, URI endpoint1, URI endpoint2) throws Exception {
        boolean preparing = mode.equals("prepare");
        if (preparing) {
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
            assertThat(count("SELECT count(*) FROM cfa_durable_command")).isZero();
            seedTarget();
        }
        var target = new PostgresRefundAuthority(databases.targetBroker(), TARGET, ACCOUNT, SOURCE.authorityId(),
                new PostgresRefundAuthority.TargetAccess("orders", "refund-slot", "credentials", "refund-logical",
                        "refund-target"), TARGET_PROTECTION, 10, databases.binding());
        BusinessKey key = new BusinessKey(TARGET.authorityId(), TARGET.tenantId(), TARGET.applicationId(), "refund",
                "v3-original-request");
        TargetResource resource = TargetResource.order(TARGET.authorityId(), TARGET.tenantId(), TARGET.applicationId(),
                ACCOUNT, "orders", "order");
        if (preparing) {
            assertThat(target
                .createRefundRequest(actor(A), key, resource,
                        new RefundParameters("order", 100, ManagedV2Fixture.INITIAL_ORDER_VERSION))
                .status())
                .isEqualTo(PostgresRefundAuthority.Status.CONFIRMED);
        }
        var registered = new ManagedV3RegisteredFixture(databases.targetBroker(), target, SOURCE, TARGET, ACCOUNT, H,
                directory, endpoint1, endpoint2, !preparing);
        String release1 = registered.publication1.manifest().digest();
        String defaultRelease = preparing ? release1 : registered.publication2.manifest().digest();
        var x1 = registered.first.deployment.executionRegistration().orElseThrow();
        var b1 = DurableAgentBindingIdentity
            .create(registered.first.deployment)
            .digest();
        assertThat(x1.modelBindings().get("managed-v2-test-model").endpointUri()).isEqualTo(endpoint1.toString());
        // Domain Profile qualification is fixed independently of the default Release and each R's runtime qualification.
        try (var serving = serve(registered, defaultRelease, profile(release1))) {
            var a = serving.client("token-a", A);
            var b = serving.client("token-b", B);
            if (preparing) {
                String parent = JSON.readTree(a.creationScope().bytes()).path("scope").asText();
                var created = a.command("v3-create-original", create(parent));
                SessionRef session = ((CommandReceipt.SessionCreated) created.result()).sessionRef();
                var retained = original(serving, session);
                assertThat(retained.registration()).isEqualTo(x1);
                assertThat(retained.definitionDigest()).isEqualTo(b1);
                assertThat(retained.binding().effectiveProfileDigest()).isEqualTo(created.effectiveProfile().digest());
                assertOriginalRoots(serving, retained);
                Instant deadline = now().plusSeconds(600);
                var submitted = a.command("v3-submit-original", submit(session, key.businessKey(), deadline, false));
                TurnRef turn = ((CommandReceipt.TurnAccepted) submitted.result()).turnRef();
                InteractionRef interaction = awaitInteraction(turn);
                grants.add(interaction);
                var view = ObservationReader
                    .interaction(get(serving.uri(), "token-b", session.scope(), path(interaction)).body())
                    .interaction();
                assertThat(registered.first.readExecutions()).isOne();
                assertLegacyControlRejected(session);
                write(directory.resolve("create.receipt"), CommandReceiptCodec.encode(created).bytes());
                write(directory.resolve("submit.receipt"), CommandReceiptCodec.encode(submitted).bytes());
                write(directory.resolve("session.binding"), retained.binding().bytes());
                write(directory.resolve("execution.registration"), retained.registration().bytes());
                write(directory.resolve("execution.requirement"), retained.requirement().bytes());
                var state = Map.ofEntries(Map.entry("schema", "cfa.test.managed-v3-release/1"),
                        Map.entry("pid", Long.toString(ProcessHandle.current().pid())), Map.entry("parent", parent),
                        Map.entry("scope", session.scope()), Map.entry("sessionId", session.sessionId()),
                        Map.entry("turnId", turn.turnId()), Map.entry("interactionId", interaction.interactionId()),
                        Map.entry("revision", Long.toString(view.revision())),
                        Map.entry("preparedCallRef", view.preparedCallRef()),
                        Map.entry("deadline", WireScalars.microInstant(deadline)),
                        Map.entry("release1", release1), Map.entry("registration1", x1.digest()),
                        Map.entry("definition1", b1), Map.entry("requirement1", retained.requirement().digest()));
                write(directory.resolve("checkpoint.json"), JSON.writeValueAsBytes(state));
                System.out.println("MANAGED_V3_WAIT_READY");
                System.out.flush();
                if (!new CountDownLatch(1).await(180, TimeUnit.SECONDS)) {
                    throw new AssertionError("Parent failed to kill owned worker JVM");
                }
            } else {
                JsonNode state = JSON.readTree(Files.readAllBytes(directory.resolve("checkpoint.json")));
                assertThat(release1).isEqualTo(state.path("release1").asText());
                assertThat(x1.digest()).isEqualTo(state.path("registration1").asText());
                assertThat(b1).isEqualTo(state.path("definition1").asText());
                assertThat(defaultRelease).isNotEqualTo(release1);
                assertThat(Long.toString(ProcessHandle.current().pid())).isNotEqualTo(state.path("pid").asText());
                var x2 = registered.second.deployment.executionRegistration().orElseThrow();
                var b2 = DurableAgentBindingIdentity
                    .create(registered.second.deployment)
                    .digest();
                assertThat(x1.modelRoutes()).isEqualTo(x2.modelRoutes());
                assertThat(x1.toolRoutes()).isEqualTo(x2.toolRoutes());
                assertThat(x2.modelBindings().get("managed-v2-test-model").endpointUri()).isEqualTo(endpoint2.toString());
                assertThat(x1.resolvedDefaults()).isNotEqualTo(x2.resolvedDefaults());
                var session = SessionRef.of(state.path("scope").asText(), state.path("sessionId").asText());
                var turn = TurnRef.of(session, state.path("turnId").asText());
                var interaction = InteractionRef.of(turn, state.path("interactionId").asText());
                grants.add(interaction);
                var replayCreate = a.command("v3-create-original", create(state.path("parent").asText()));
                assertThat(CommandReceiptCodec.encode(replayCreate).bytes())
                    .containsExactly(Files.readAllBytes(directory.resolve("create.receipt")));
                var replaySubmit = a.command("v3-submit-original",
                        submit(session, key.businessKey(), Instant.parse(state.path("deadline").asText()), false));
                assertThat(CommandReceiptCodec.encode(replaySubmit).bytes())
                    .containsExactly(Files.readAllBytes(directory.resolve("submit.receipt")));
                assertOriginalBytes(serving, session, directory);
                var response = new Respond(interaction, B,
                        new RespondRequest(Long.parseLong(state.path("revision").asText()),
                                new Approve(state.path("preparedCallRef").asText())), Optional.empty());
                var approved = b.command("v3-response-original", response);
                awaitSql("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'",
                        turn.turnId());
                PreparedCall prepared;
                try (var c = database.getConnection()) {
                    String ref = state.path("preparedCallRef").asText();
                    prepared = PreparedCall.read(PostgresSessionMaterials.read(c, serving.settings(), ref,
                                    PreparedCall.SCHEMA), ref);
                }
                assertThat(prepared.source().releaseRef()).isEqualTo(release1);
                var receipt = target.queryRefund(prepared.operation(), resource, H).value().orElseThrow();
                assertThat(receipt.receipt().preparedCallRef()).isEqualTo(prepared.digest());
                assertThat(
                        count("SELECT count(*) FROM cfa_refund.refund_receipt WHERE business_key=? AND "
                                + "state='COMMITTED' AND prepared_ref=? AND receipt_ref=?", key.businessKey(),
                                prepared.digest(), receipt.receipt().digest()))
                    .isOne();
                assertThat(receipt.dispatch().releaseRef()).isEqualTo(release1);
                assertThat(receipt.dispatch().sessionBindingRef()).isEqualTo(original(serving, session)
                    .binding()
                    .digest());
                assertThat(receipt.dispatch().credentialResolution().resolvedAt()).isAfterOrEqualTo(approved.acceptedAt());
                assertRecoveredToolOutput(a, turn, receipt.receipt().digest());
                assertThat(CommandReceiptCodec.encode(b.command("v3-response-original", response)).bytes())
                    .containsExactly(CommandReceiptCodec.encode(approved).bytes());
                TurnRef later = readOnly(a, session, "v3-original-later-turn");
                var newCreated = a.command("v3-create-new", create(state.path("parent").asText()));
                SessionRef session2 = ((CommandReceipt.SessionCreated) newCreated.result()).sessionRef();
                var original2 = original(serving, session2);
                assertThat(original2.registration()).isEqualTo(x2);
                assertThat(original2.definitionDigest()).isEqualTo(b2);
                assertThat(original2.binding().releaseRef()).isEqualTo(defaultRelease);
                TurnRef newer = readOnly(a, session2, "v3-new-release-turn");
                assertThat(registered.first.readExecutions()).isOne();
                assertThat(registered.second.readExecutions()).isOne();
                assertOriginalBytes(serving, session, directory);
                assertBusiness();
                assertThat(
                        count("SELECT count(*) FROM cfa_durable_submission WHERE session_id=? AND definition_id=?",
                                session.sessionId(), b1))
                    .isEqualTo(2);
                assertThat(
                        count("SELECT count(*) FROM cfa_durable_submission WHERE session_id=? AND definition_id=?",
                                session2.sessionId(), b2))
                    .isOne();
                assertThat(target
                    .queryRefund(prepared.operation(), resource, H)
                    .value()
                    .orElseThrow()
                    .receipt()
                    .bytes())
                    .containsExactly(receipt.receipt().bytes());
                assertThat(serving.service().readiness().unhealthyDomains()).isZero();
                write(directory.resolve("target.receipt"), receipt.receipt().bytes());
                write(directory.resolve("response.receipt"), CommandReceiptCodec.encode(approved).bytes());
                write(directory.resolve("recovered.json"),
                        JSON.writeValueAsBytes(Map.ofEntries(Map.entry("status", "PASSED"),
                                Map.entry("pid", Long.toString(ProcessHandle.current().pid())),
                                Map.entry("release1", release1), Map.entry("registration1", x1.digest()),
                                Map.entry("definition1", b1), Map.entry("release2", defaultRelease),
                                Map.entry("registration2", x2.digest()), Map.entry("definition2", b2),
                                Map.entry("receiptRef", receipt.receipt().digest()),
                                Map.entry("preparedCallRef", prepared.digest()),
                                Map.entry("session2", session2.sessionId()),
                                Map.entry("oldSessionLaterTurn", later.turnId()),
                                Map.entry("newSessionTurn", newer.turnId()))));
                System.out.println("MANAGED_V3_RELEASE_ROUTING_PASSED");
            }
        }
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

    private static InteractionRef awaitInteraction(TurnRef turn) throws Exception {
        long until = System.nanoTime() + Duration.ofSeconds(45).toNanos();
        while (count("SELECT count(*) FROM cfa_durable_inbox WHERE turn_id=? AND interaction_id IS NOT NULL",
                turn.turnId()) == 0 && System.nanoTime() < until) {
            assertThat(
                    count("SELECT count(*) FROM cf_durable_effect e JOIN cfa_durable_submission s ON s.run_id=e.run_"
                            + "id WHERE s.turn_id=? AND e.review_required_at IS NOT NULL", turn.turnId()))
                .as("Native Effect requires review before Interaction creation")
                .isZero();
            Thread.sleep(20);
        }
        assertThat(
                count("SELECT count(*) FROM cfa_durable_inbox WHERE turn_id=? AND interaction_id IS NOT NULL",
                        turn.turnId()))
            .isPositive();
        try (var c = database.getConnection();
                var s = c.prepareStatement("SELECT interaction_id FROM cfa_durable_inbox WHERE turn_id=?")) {
            s.setString(1, turn.turnId());
            try (var r = s.executeQuery()) {
                assertThat(r.next()).isTrue();
                return InteractionRef.of(turn, r.getString(1));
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
        execution.put("transactionDomainRef", "managed-v3-transaction");
        execution.put("qualificationRef",
                "sha256:"
                + EvidenceDigests.sha256(ManagedV2Publication.canonical(Map.of("kind",
                                "INTEGRATION_CONFORMANCE_INPUT_NOT_PRODUCTION_QUALIFICATION", "releaseRef", release,
                                "javaRuntime", System.getProperty("java.runtime.version")))));
        byte[] bytes = ManagedV2Publication.canonical(value);
        return ProfileReaderV1.readEffective(ManagedV2Publication.canonical(Map.of("value", value, "digest",
                        "sha256:" + EvidenceDigests.sha256(bytes))), 1_048_576);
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
                            assertThat(output.path("receiptRef").asText()).isEqualTo(originalReceiptRef);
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

    private static CreateSession create(String parent) {
        return new CreateSession(parent, A, new CreateRequest(Optional.empty(), Optional.empty(), Optional.empty()),
                Optional.empty());
    }

    private static Submit submit(SessionRef session, String key, Instant deadline, boolean readOnly) {
        return new Submit(session, A,
                new SubmitRequest(new UserInput(List.of(MessageContent.text(
                                        readOnly ? ManagedV2Fixture.READ_ONLY_INPUT : "Refund the original request "
                                        + "exactly")),
                                readOnly ? Optional.empty() : Optional.of(Map.of("refundRequestId", key))),
                        Optional.empty(), OptionalLong.empty(), Optional.of(deadline)), Optional.empty());
    }

    private static TurnRef readOnly(SessionClient client, SessionRef session, String key) throws Exception {
        var accepted = client.command(key, submit(session, "unused-read-only", now().plusSeconds(120), true));
        TurnRef turn = ((CommandReceipt.TurnAccepted) accepted.result()).turnRef();
        awaitSql("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'", turn.turnId());
        assertThat(
                count("SELECT count(*) FROM cfa_durable_admission a JOIN cfa_durable_submission s ON s.run_id=a."
                        + "run_id WHERE s.turn_id=? AND a.terminal_kind='SUCCEEDED'", turn.turnId()))
            .isOne();
        return turn;
    }

    private static PostgresSessionBindings.Retained original(Serving serving, SessionRef session) throws Exception {
        try (var connection = database.getConnection()) {
            return PostgresSessionBindings.readRetained(connection, serving.settings(), DOMAIN, session);
        }
    }

    private static void assertOriginalBytes(Serving serving, SessionRef session, Path directory) throws Exception {
        var retained = original(serving, session);
        assertThat(retained.binding().bytes()).containsExactly(Files.readAllBytes(directory.resolve("session.binding")));
        assertThat(retained.registration().bytes())
            .containsExactly(Files.readAllBytes(directory.resolve("execution.registration")));
        assertThat(retained.requirement().bytes())
            .containsExactly(Files.readAllBytes(directory.resolve("execution.requirement")));
    }

    /**
     * Deliberate SQL integrity oracle over a real CREATE; no claim of an HTTP attack.
     */
    private static void assertOriginalRoots(Serving serving, PostgresSessionBindings.Retained original) throws Exception {
        SessionRef session = original.binding().sessionRef();
        String x = original.registration().digest().substring(7), requirement =
                original.requirement().digest().substring(7);
        assertThat(
                count("SELECT count(*) FROM cfa_durable_session_head WHERE scope_id=? AND session_id=? AND "
                        + "execution_registration_ref=? AND execution_requirement_ref=?", DOMAIN, session.sessionId(), x,
                        requirement))
            .isOne();
        for (var material :
                List.of(Map.entry(x, ExecutionRegistration.SCHEMA), Map.entry(requirement, ExecutionRequirement.SCHEMA))) {
            assertThat(
                    count("SELECT count(*) FROM cfa_durable_material_root WHERE scope_ref=? AND owner_kind='SESSION' "
                            + "AND owner_id=? AND tenant=? AND digest=? AND schema_id=?", session.scope(),
                            session.sessionId(), NAMESPACE, material.getKey(), material.getValue()))
                .isOne();
        }
        for (String column : List.of("execution_registration_ref", "execution_requirement_ref")) {
            try (var connection = database.getConnection()) {
                connection.setAutoCommit(false);
                try (var update = connection.prepareStatement(
                        "UPDATE cfa_durable_session_head SET " + column + "=? WHERE scope_id=? AND session_id=?")) {
                    bind(update, "0".repeat(64), DOMAIN, session.sessionId());
                    assertThatThrownBy(update::executeUpdate).isInstanceOfSatisfying(SQLException.class, failure -> {
                        assertThat(failure.getSQLState()).isEqualTo("P0001");
                        assertThat(failure.getMessage()).contains(
                                "Original execution registration and requirement are immutable");
                    });
                } finally {
                    connection.rollback();
                }
            }
        }
        assertThat(count("SELECT count(*) FROM cfa_durable_content WHERE tenant=? AND digest=?", NAMESPACE, x)).isOne();
        boolean deleted = false;
        try {
            try (var connection = database.getConnection();
                    var delete = connection.prepareStatement(
                            "DELETE FROM cfa_durable_material_root WHERE scope_ref=? AND owner_kind='SESSION' AND "
                            + "owner_id=? AND tenant=? AND digest=? AND schema_id=?")) {
                bind(delete, session.scope(), session.sessionId(), NAMESPACE, x, ExecutionRegistration.SCHEMA);
                assertThat(delete.executeUpdate()).isOne();
                deleted = true;
            }
            assertThatThrownBy(() -> original(serving, session))
                .isInstanceOfSatisfying(SessionAuthorityException.class, failure -> assertThat(failure.reason())
                    .isEqualTo(
                            SessionAuthorityException.Reason.INTEGRITY_FAILURE));
            assertThat(count("SELECT count(*) FROM cfa_durable_content WHERE tenant=? AND digest=?", NAMESPACE, x)).isOne();
            assertThat(
                    count("SELECT count(*) FROM cfa_durable_material_root WHERE scope_ref=? AND owner_kind='SESSION' "
                            + "AND owner_id=? AND digest=?", session.scope(), session.sessionId(), x))
                .isZero();
            assertThat(count("SELECT count(*) FROM cf_durable_effect")).isZero();
        } finally {
            if (deleted) {
                try (var connection = database.getConnection();
                        var insert = connection.prepareStatement(
                                "INSERT INTO cfa_durable_material_root(scope_ref,owner_kind,owner_id,tenant,digest,schema_"
                                + "id) VALUES(?,'SESSION',?,?,?,?)")) {
                    bind(insert, session.scope(), session.sessionId(), NAMESPACE, x, ExecutionRegistration.SCHEMA);
                    assertThat(insert.executeUpdate()).isOne();
                }
            }
        }
        assertThat(original(serving, session).registration().bytes()).containsExactly(original.registration().bytes());
    }

    private static void assertLegacyControlRejected(SessionRef session) throws Exception {
        try (var connection = database.getConnection()) {
            connection.setAutoCommit(false);
            try (var update = connection.prepareStatement(
                    "UPDATE cfa_durable_command SET delivery_seq=delivery_seq WHERE owner_session_id=? AND kind='SUBMIT'")) {
                update.setQueryTimeout(10);
                update.setString(1, session.sessionId());
                assertThatThrownBy(update::executeUpdate).isInstanceOfSatisfying(SQLException.class, failure -> {
                    assertThat(failure.getSQLState()).isEqualTo("P0001");
                    assertThat(failure.getMessage()).contains("Registered command requires current execution protocol");
                });
            } finally {
                connection.rollback();
            }
        }
        assertThat(
                count("SELECT count(*) FROM cfa_durable_command WHERE owner_session_id=? AND kind='SUBMIT' AND "
                        + "delivery_seq=0", session.sessionId()))
            .isOne();
    }

    private static Serving serve(ManagedV3RegisteredFixture registered, String defaultRelease, EffectiveProfile profile)
            throws Exception {
        var runtime = registered.assembly.runtime();
        var catalog = registered.assembly.catalog();
        var settings = new SessionContractSettings(profile, defaultRelease, NAMESPACE, 2, 8, 8, catalog,
                (actor, owner, action) -> actor.equals(A),
                (actor, interaction, action) -> actor.equals(B) && grants.contains(interaction), runtime,
                Optional.of(SOURCE_PROTECTION), runtime, runtime);
        var domain = ManagedDomain.of(DomainKey.of(SOURCE.tenantId(), SOURCE.applicationId()), DOMAIN, database,
                INBOX_KEY, catalog, registered.publication1.applicationArtifactDigest(),
                new PostgresDurableAgentApplication.Settings(100, 32, 16, Duration.ofMillis(20)), settings,
                config -> config
                    .runtimeMode(ProcessRuntimeMode.INTERPRETED)
                    .stopPolicy(ProcessStopPolicy.boundedDrain(Duration.ofSeconds(2), "managed-v3-test"))
                    .worker(
                            new DurableProcessEngineConfig.Worker(true, null, Duration.ofSeconds(3),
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

    private record Grant(ActorRef actor, String action, Long limit) {}

    private static void assertBusiness() throws Exception {
        assertThat(count("SELECT count(*) FROM cfa_refund.refund")).isOne();
        assertThat(count("SELECT count(*) FROM cfa_refund.refund_receipt WHERE state='COMMITTED'")).isOne();
        assertThat(count("SELECT refundable_minor FROM cfa_refund.orders WHERE order_id='order'")).isEqualTo(400);
        assertThat(count("SELECT version FROM cfa_refund.orders WHERE order_id='order'")).isEqualTo(8);
    }

    private static Process launch(String mode, Path directory, Path log, URI endpoint1, URI endpoint2) throws Exception {
        String cp = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx1g",
                "-Dsurefire.test.class.path=" + cp, "-cp", cp, Probe.class.getName(), mode, directory.toString(),
                endpoint1.toString(), endpoint2.toString())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile())
            .start();
    }

    private static void awaitCheckpoint(Process process, Path checkpoint, Path log) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(180).toNanos();
        while (System.nanoTime() < deadline) {
            if (Files.exists(checkpoint) && boundedLog(log).contains("MANAGED_V3_WAIT_READY")) {
                return;
            }
            assertThat(process.isAlive()).withFailMessage("Preparation failed: %s", boundedLog(log)).isTrue();
            Thread.sleep(25);
        }
        throw new AssertionError("Checkpoint timed out: " + boundedLog(log));
    }

    private static String boundedLog(Path path) throws Exception {
        if (!Files.exists(path)) {
            return "";
        }
        try (var input = Files.newInputStream(path)) {
            return new String(input.readNBytes(262144), StandardCharsets.UTF_8);
        }
    }

    private static void cleanup(Process first, Process second, Path prepareLog, Path recoverLog,
            String prepareStage, String recoverStage, Throwable primary) throws Exception {
        Throwable failure = primary;
        for (AutoCloseable action : List.<AutoCloseable>of(() -> kill(first), () -> kill(second),
                () -> retainLog(prepareLog, prepareStage), () -> retainLog(recoverLog, recoverStage))) {
            try {
                action.close();
            } catch (Exception | Error cleanup) {
                if (failure == null) failure = cleanup;
                else if (cleanup != failure) failure.addSuppressed(cleanup);
            }
        }
        if (primary == null) {
            if (failure instanceof Exception exception) throw exception;
            if (failure instanceof Error error) throw error;
        }
    }

    private static void kill(Process process) throws Exception {
        if (process != null && process.isAlive()) {
            process.destroyForcibly();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                throw new AssertionError("Owned child process survived forced termination");
            }
        }
    }

    private static void write(Path destination, byte[] bytes) throws Exception {
        Path temporary = Files.createTempFile(destination.getParent(), ".atomic-", ".tmp");
        try {
            Files.write(temporary, bytes);
            Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void retainEvidence(Path directory, Map<String, ?> oracle) throws Exception {
        String destination = System.getenv("LONGO_MANAGED_TEST_EVIDENCE");
        if (destination == null) {
            return;
        }
        Path target = Files.createDirectories(Path.of(destination));
        Files.write(target.resolve("v3-release-routing-oracle.json"), JSON.writeValueAsBytes(oracle),
                StandardOpenOption.CREATE_NEW);
        for (String file :
                List.of("checkpoint.json", "recovered.json", "create.receipt", "submit.receipt", "response.receipt",
                        "target.receipt", "session.binding", "execution.registration", "execution.requirement")) {
            Files.copy(directory.resolve(file), target.resolve("v3-" + file));
        }
    }

    private static void retainLog(Path log, String stage) throws Exception {
        String destination = System.getenv("LONGO_MANAGED_TEST_EVIDENCE");
        if (destination != null && Files.exists(log)) {
            Files.copy(log, Files.createDirectories(Path.of(destination)).resolve("v3-release-" + stage + ".log"),
                    StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void runUnknownStage(String mode, Path directory, URI endpoint1, URI endpoint2) throws Exception {
        boolean preparing = mode.equals("unknown-prepare");
        if (preparing) {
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
            assertThat(count("SELECT count(*) FROM cfa_durable_command")).isZero();
            seedTarget();
        }
        JsonNode oldState = preparing ? null : JSON.readTree(Files.readAllBytes(directory.resolve("checkpoint.json")));
        var faults = new TargetCommitAckFault();
        if (!preparing) {
            faults.failNextRefundCommit.set(false);
            faults.lostAckRun.set(oldState.path("runId").asText());
            faults.lostAckEffect.set(oldState.path("effectId").asText());
        }
        var target = new PostgresRefundAuthority(faults.wrap(databases.targetBroker()), TARGET, ACCOUNT,
                SOURCE.authorityId(),
                new PostgresRefundAuthority.TargetAccess("orders", "refund-slot", "credentials", "refund-logical",
                        "refund-target"), TARGET_PROTECTION, 10, databases.binding());
        BusinessKey key = new BusinessKey(TARGET.authorityId(), TARGET.tenantId(), TARGET.applicationId(), "refund",
                "v3-unknown-original-request");
        TargetResource resource = TargetResource.order(TARGET.authorityId(), TARGET.tenantId(), TARGET.applicationId(),
                ACCOUNT, "orders", "order");
        if (preparing) {
            assertThat(target
                .createRefundRequest(actor(A), key, resource,
                        new RefundParameters("order", 100, ManagedV2Fixture.INITIAL_ORDER_VERSION))
                .status())
                .isEqualTo(PostgresRefundAuthority.Status.CONFIRMED);
        }
        var registered = new ManagedV3RegisteredFixture(databases.targetBroker(), target, SOURCE, TARGET, ACCOUNT, H,
                directory, endpoint1, endpoint2, !preparing);
        String release1 = registered.publication1.manifest().digest();
        String defaultRelease = preparing ? release1 : registered.publication2.manifest().digest();
        var x1 = registered.first.deployment.executionRegistration().orElseThrow();
        String b1 = DurableAgentBindingIdentity
            .create(registered.first.deployment)
            .digest();
        try (faults;
                var serving = serve(registered, defaultRelease, profile(release1))) {
            var a = serving.client("token-a", A);
            var b = serving.client("token-b", B);
            if (preparing) {
                String parent = JSON.readTree(a.creationScope().bytes()).path("scope").asText();
                var created = a.command("v3-unknown-create", create(parent));
                SessionRef session = ((CommandReceipt.SessionCreated) created.result()).sessionRef();
                var retained = original(serving, session);
                assertThat(retained.registration()).isEqualTo(x1);
                assertThat(retained.definitionDigest()).isEqualTo(b1);
                Instant deadline = now().plusSeconds(600);
                var submitted = a.command("v3-unknown-submit", submit(session, key.businessKey(), deadline, false));
                TurnRef turn = ((CommandReceipt.TurnAccepted) submitted.result()).turnRef();
                InteractionRef interaction = awaitInteraction(turn);
                grants.add(interaction);
                var view = ObservationReader
                    .interaction(get(serving.uri(), "token-b", session.scope(), path(interaction)).body())
                    .interaction();
                var response = new Respond(interaction, B,
                        new RespondRequest(view.revision(), new Approve(view.preparedCallRef())), Optional.empty());
                var approved = b.command("v3-unknown-response", response);
                faults.awaitUnavailableObservation();
                // This first successful SQL observation must see the native UNKNOWN state itself,
                // after the real committed target transaction and failed original reconciliation.
                awaitSql("SELECT count(*) FROM cf_durable_effect WHERE run_id::text=? AND effect_id::text=? AND "
                        + "status='UNKNOWN' AND unknown_since IS NOT NULL AND dispatch_attempts=1 AND reconcile_"
                        + "attempts>=1 AND review_required_at IS NULL", faults.runId(), faults.effectId());
                assertThat(
                        count("SELECT count(*) FROM cfa_durable_receipt WHERE run_id=? AND effect_id=? AND "
                                + "operation='tool'", faults.runId(), faults.effectId()))
                    .isZero();
                assertThat(faults.refundUpdates).hasValue(1);
                assertThat(faults.lostAcks).hasValue(1);
                assertThat(faults.unavailableReconciliations).hasValue(1);
                assertThat(faults.successfulReconciliations).hasValue(0);
                PreparedCall prepared;
                try (var c = database.getConnection()) {
                    prepared = PreparedCall.read(PostgresSessionMaterials.read(c, serving.settings(),
                                    view.preparedCallRef(), PreparedCall.SCHEMA), view.preparedCallRef());
                }
                var observer = new PostgresRefundAuthority(databases.targetBroker(), TARGET, ACCOUNT,
                        SOURCE.authorityId(),
                        new PostgresRefundAuthority.TargetAccess("orders", "refund-slot", "credentials",
                                "refund-logical", "refund-target"), TARGET_PROTECTION, 10, databases.binding());
                var receipt = observer.queryRefund(prepared.operation(), resource, H).value().orElseThrow();
                ApprovalFact approval;
                try (var c = database.getConnection()) {
                    approval = ApprovalFact.read(PostgresSessionMaterials.read(c, serving.settings(),
                                    receipt.receipt().approvalFactRef(), ApprovalFact.SCHEMA),
                            receipt.receipt().approvalFactRef());
                }
                assertThat(prepared.source().releaseRef()).isEqualTo(release1);
                assertThat(approval.preparedCallRef()).isEqualTo(prepared.digest());
                assertThat(receipt.dispatch().releaseRef()).isEqualTo(release1);
                assertThat(receipt.receipt().preparedCallRef()).isEqualTo(prepared.digest());
                assertThat(receipt.dispatch().sessionBindingRef()).isEqualTo(retained.binding().digest());
                assertThat(receipt.dispatch().occurrenceRef().runRef().runId()).isEqualTo(faults.runId());
                assertThat(receipt.dispatch().occurrenceRef().effectId()).isEqualTo(faults.effectId());
                assertThat(receipt.dispatch().executionAuthority().runRef().runId()).isEqualTo(faults.runId());
                assertThat(receipt.dispatch().executionAuthority().effectId()).isEqualTo(faults.effectId());
                assertBusiness();
                assertThat(registered.first.readExecutions()).isOne();
                write(directory.resolve("create.receipt"), CommandReceiptCodec.encode(created).bytes());
                write(directory.resolve("submit.receipt"), CommandReceiptCodec.encode(submitted).bytes());
                write(directory.resolve("response.receipt"), CommandReceiptCodec.encode(approved).bytes());
                write(directory.resolve("session.binding"), retained.binding().bytes());
                write(directory.resolve("execution.registration"), retained.registration().bytes());
                write(directory.resolve("execution.requirement"), retained.requirement().bytes());
                write(directory.resolve("original.prepared"), prepared.bytes());
                write(directory.resolve("original.approval"), approval.bytes());
                write(directory.resolve("target.dispatch"), receipt.dispatch().bytes());
                write(directory.resolve("target.receipt"), receipt.receipt().bytes());
                write(directory.resolve("target.result"), receipt.result().bytes());
                var state = Map.ofEntries(Map.entry("schema", "cfa.test.managed-v3-unknown/1"),
                        Map.entry("pid", Long.toString(ProcessHandle.current().pid())), Map.entry("parent", parent),
                        Map.entry("scope", session.scope()), Map.entry("sessionId", session.sessionId()),
                        Map.entry("turnId", turn.turnId()), Map.entry("interactionId", interaction.interactionId()),
                        Map.entry("revision", Long.toString(view.revision())),
                        Map.entry("preparedCallRef", prepared.digest()), Map.entry("approvalFactRef", approval.digest()),
                        Map.entry("dispatchRef", receipt.dispatch().digest()),
                        Map.entry("receiptRef", receipt.receipt().digest()), Map.entry("runId", faults.runId()),
                        Map.entry("effectId", faults.effectId()), Map.entry("literalUnknownObserved", true),
                        Map.entry("deadline", WireScalars.microInstant(deadline)),
                        Map.entry("release1", release1), Map.entry("registration1", x1.digest()),
                        Map.entry("definition1", b1), Map.entry("requirement1", retained.requirement().digest()),
                        Map.entry("refundUpdates", faults.refundUpdates.get()),
                        Map.entry("lostAcks", faults.lostAcks.get()),
                        Map.entry("originalUnavailableReconciliations", faults.unavailableReconciliations.get()));
                write(directory.resolve("checkpoint.json"), JSON.writeValueAsBytes(state));
                System.out.println("MANAGED_V3_UNKNOWN_READY");
                System.out.flush();
                if (!new CountDownLatch(1).await(180, TimeUnit.SECONDS)) {
                    throw new AssertionError("Parent failed to kill the owned UNKNOWN worker JVM");
                }
            } else {
                assertThat(release1).isEqualTo(oldState.path("release1").asText());
                assertThat(x1.digest()).isEqualTo(oldState.path("registration1").asText());
                assertThat(b1).isEqualTo(oldState.path("definition1").asText());
                assertThat(defaultRelease).isNotEqualTo(release1);
                assertThat(Long.toString(ProcessHandle.current().pid())).isNotEqualTo(oldState.path("pid").asText());
                var x2 = registered.second.deployment.executionRegistration().orElseThrow();
                String b2 = DurableAgentBindingIdentity
                    .create(registered.second.deployment)
                    .digest();
                assertThat(x1.modelRoutes()).isEqualTo(x2.modelRoutes());
                assertThat(x1.toolRoutes()).isEqualTo(x2.toolRoutes());
                SessionRef session = SessionRef.of(oldState.path("scope").asText(), oldState
                    .path("sessionId")
                    .asText());
                TurnRef turn = TurnRef.of(session, oldState.path("turnId").asText());
                InteractionRef interaction = InteractionRef.of(turn, oldState.path("interactionId").asText());
                grants.add(interaction);
                var replayCreate = a.command("v3-unknown-create", create(oldState.path("parent").asText()));
                var replaySubmit = a.command("v3-unknown-submit",
                        submit(session, key.businessKey(), Instant.parse(oldState.path("deadline").asText()), false));
                var replayResponse = b.command("v3-unknown-response",
                        new Respond(interaction, B,
                                new RespondRequest(Long.parseLong(oldState.path("revision").asText()),
                                        new Approve(oldState.path("preparedCallRef").asText())), Optional.empty()));
                assertThat(CommandReceiptCodec.encode(replayCreate).bytes())
                    .containsExactly(Files.readAllBytes(directory.resolve("create.receipt")));
                assertThat(CommandReceiptCodec.encode(replaySubmit).bytes())
                    .containsExactly(Files.readAllBytes(directory.resolve("submit.receipt")));
                assertThat(CommandReceiptCodec.encode(replayResponse).bytes())
                    .containsExactly(Files.readAllBytes(directory.resolve("response.receipt")));
                assertOriginalBytes(serving, session, directory);
                awaitSql("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'",
                        turn.turnId());
                awaitSql("SELECT count(*) FROM cf_durable_effect WHERE run_id::text=? AND effect_id::text=? AND "
                        + "status='COMPLETED' AND unknown_since IS NULL AND dispatch_attempts=1 AND reconcile_"
                        + "attempts>=2", faults.runId(), faults.effectId());
                PreparedCall prepared;
                ApprovalFact approval;
                try (var c = database.getConnection()) {
                    String p = oldState.path("preparedCallRef").asText(), af = oldState
                        .path("approvalFactRef")
                        .asText();
                    prepared = PreparedCall.read(PostgresSessionMaterials.read(c, serving.settings(), p,
                                    PreparedCall.SCHEMA), p);
                    approval = ApprovalFact.read(PostgresSessionMaterials.read(c, serving.settings(), af,
                                    ApprovalFact.SCHEMA), af);
                }
                assertThat(prepared.bytes()).containsExactly(Files.readAllBytes(directory.resolve("original.prepared")));
                assertThat(approval.bytes()).containsExactly(Files.readAllBytes(directory.resolve("original.approval")));
                var receipt = target.queryRefund(prepared.operation(), resource, H).value().orElseThrow();
                assertThat(receipt.receipt().bytes()).containsExactly(Files.readAllBytes(directory.resolve(
                        "target.receipt")));
                assertThat(receipt.dispatch().bytes()).containsExactly(Files.readAllBytes(directory.resolve(
                        "target.dispatch")));
                assertThat(receipt.result().bytes()).containsExactly(Files.readAllBytes(directory.resolve(
                        "target.result")));
                assertThat(receipt.receipt().preparedCallRef()).isEqualTo(prepared.digest());
                assertThat(receipt.receipt().approvalFactRef()).isEqualTo(approval.digest());
                assertThat(receipt.dispatch().releaseRef()).isEqualTo(release1);
                assertTargetOriginal(oldState);
                assertThat(receipt.dispatch().occurrenceRef().runRef().runId()).isEqualTo(faults.runId());
                assertThat(receipt.dispatch().occurrenceRef().effectId()).isEqualTo(faults.effectId());
                assertRecoveredToolOutput(a, turn, receipt.receipt().digest());
                assertThat(registered.first.readExecutions()).isZero();
                assertThat(registered.second.readExecutions()).isZero();
                assertThat(faults.refundUpdates).hasValue(0);
                assertThat(faults.lostAcks).hasValue(0);
                assertThat(faults.unavailableReconciliations).hasValue(0);
                assertThat(faults.successfulReconciliations.get()).isPositive();
                var newCreated = a.command("v3-unknown-create-r2", create(oldState.path("parent").asText()));
                SessionRef newSession = ((CommandReceipt.SessionCreated) newCreated.result()).sessionRef();
                assertThat(original(serving, newSession).registration()).isEqualTo(x2);
                assertThat(original(serving, newSession).definitionDigest()).isEqualTo(b2);
                readOnly(a, newSession, "v3-unknown-r2-read");
                assertThat(registered.first.readExecutions()).isZero();
                assertThat(registered.second.readExecutions()).isOne();
                assertBusiness();
                assertOriginalBytes(serving, session, directory);
                assertThat(serving.service().readiness().unhealthyDomains()).isZero();
                Map<String, Object> recovered = new TreeMap<>();
                for (String exact :
                        List.of("release1", "registration1", "definition1", "requirement1", "preparedCallRef",
                                "approvalFactRef", "dispatchRef", "receiptRef", "runId", "effectId")) {
                    recovered.put(exact, oldState.path(exact).asText());
                }
                recovered.put("status", "PASSED");
                recovered.put("pid", Long.toString(ProcessHandle.current().pid()));
                recovered.put("release2", defaultRelease);
                recovered.put("registration2", x2.digest());
                recovered.put("definition2", b2);
                recovered.put("refundUpdates", faults.refundUpdates.get());
                recovered.put("lostAcks", faults.lostAcks.get());
                recovered.put("originalSuccessfulReconciliations", faults.successfulReconciliations.get());
                write(directory.resolve("recovered.json"), JSON.writeValueAsBytes(recovered));
                System.out.println("MANAGED_V3_UNKNOWN_ROUTING_PASSED");
            }
        }
    }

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
            assertThat(unavailableObserved.await(45, TimeUnit.SECONDS)).as("Actual original receipt query failed once").isTrue();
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
                                    throw new SQLException("injected original receipt observation unavailable");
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
}
