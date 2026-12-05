package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.client.SessionClientException;
import io.github.ohyusu.longo.protocol.management.ManagementCodec;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.util.function.UnaryOperator;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.error.ErrorInfo;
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
import io.github.ohyusu.longo.durable.postgres.RuntimeQualificationReader;
import io.github.ohyusu.longo.http.ManagementPrincipal;
import com.sun.net.httpserver.HttpServer;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.io.IOException;

/**
 * Actual registered Releases with online policy CAS, original key receipts and CREATE preparation races.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_V3_ADMISSION_TEST_URL", matches = ".+")
class ManagedV3AdmissionConformanceTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String DOMAIN = "managed-v3-execution", NAMESPACE = "managed-v3-materials", ACCOUNT = "account";
    private static final ScopeContext SOURCE = new ScopeContext("managed-v3-cfa", "tenant-v3", "refund-app");
    private static final ScopeContext TARGET = new ScopeContext("managed-v3-target", "tenant-v3", "refund-app");
    private static final IntentActor A = new IntentActor("fixture-iam", "submitter-a", ActorKind.HUMAN);
    private static final IntentActor B = new IntentActor("fixture-iam", "approver-b", ActorKind.HUMAN);
    private static final IntentActor MANAGER = new IntentActor("fixture-operations", "release-manager", ActorKind.HUMAN);
    private static final ActorRef H = new ActorRef("fixture-iam", "executor-h", ActorRef.Kind.SERVICE);
    private static final ActorRef ADMIN = new ActorRef("fixture-iam", "target-admin", ActorRef.Kind.SERVICE);
    private static final String POLICY = "/v1/management/release-admission-policy";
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
    void onlinePolicyKeepsOriginalReceiptsAndSessionsAcrossRacesLostAckAndOldBootstrap() throws Exception {
        databases = ManagedV2Databases.open("LONGO_MANAGED_V3_ADMISSION_TEST_URL");
        database = databases.source();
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
        var target = new PostgresRefundAuthority(databases.targetBroker(), TARGET, ACCOUNT, SOURCE.authorityId(),
                new PostgresRefundAuthority.TargetAccess("orders", "refund-slot", "credentials", "refund-logical",
                        "refund-target"), TARGET_PROTECTION, 10, databases.binding());
        BusinessKey request = new BusinessKey(TARGET.authorityId(), TARGET.tenantId(), TARGET.applicationId(), "refund",
                "admission-original-request");
        TargetResource resource = TargetResource.order(TARGET.authorityId(), TARGET.tenantId(), TARGET.applicationId(),
                ACCOUNT, "orders", "order");
        assertThat(target
            .createRefundRequest(actor(A), request, resource,
                    new RefundParameters("order", 100, ManagedV2Fixture.INITIAL_ORDER_VERSION))
            .status())
            .isEqualTo(PostgresRefundAuthority.Status.CONFIRMED);
        Path retainedFiles = Files.createDirectory(temporary.resolve("registered"));
        var evidence = new LinkedHashMap<String, Object>();
        var exactBytes = new LinkedHashMap<String, byte[]>();
        SessionRef originalSession;
        String parentScope;
        byte[] originalBinding, originalX, originalRequirement, originalPrepared, originalTargetReceipt;
        PreparedCall prepared;
        String r1, r2;
        byte[] lastPolicy, lostReceipt;
        try (var endpoint1 = new ManagedV3HttpModel.Endpoint("R1");
                var endpoint2 = new ManagedV3HttpModel.Endpoint("R2")) {
            var gate = new CreatePreparationGate();
            var managementGate = new CreatePreparationGate();
            var registered = new ManagedV3RegisteredFixture(databases.targetBroker(), target, SOURCE, TARGET, ACCOUNT, H,
                    retainedFiles, endpoint1.uri(), endpoint2.uri(), true,
                    actual -> gate.decorate(managementGate.decorate(actual)),
                    ManagedV3AdmissionConformanceTest.class.getName());
            r1 = registered.publication1.manifest().digest();
            r2 = registered.publication2.manifest().digest();
            try (var serving = serve(registered, r1, profile(r1))) {
                var a = serving.client("token-a", A);
                var b = serving.client("token-b", B);
                var bootstrap = management(serving.uri(), "manage-token", "GET", POLICY, null, null);
                requireStatus(bootstrap, 200);
                assertPolicy(bootstrap.body(), 1, "BOOTSTRAP", r1, Set.of(r1, r2));
                assertThat(JSON.readTree(bootstrap.body()).has("actor")).isFalse();
                exactBytes.put("bootstrap.policy", bootstrap.body());
                requireStatus(management(serving.uri(), "token-a", "GET", POLICY, null, null), 401);
                requireStatus(management(serving.uri(), "manage-read-only", "PUT", POLICY, "read-only-cannot-update",
                                update(1, r2, List.of(r2))), 403);
                assertThat(management(serving.uri(), "manage-token", "GET", POLICY, null, null).body())
                    .containsExactly(bootstrap.body());
                parentScope = JSON.readTree(a.creationScope().bytes()).path("scope").asText();
                var createInput = create(parentScope);
                var created = a.command("admission-original-create", createInput);
                originalSession = ((CommandReceipt.SessionCreated) created.result()).sessionRef();
                var retained = original(serving, originalSession);
                assertCreationPolicy(serving, originalSession, bootstrap.body());
                originalBinding = retained.binding().bytes();
                originalX = retained.registration().bytes();
                originalRequirement = retained.requirement().bytes();
                Instant deadline = now().plusSeconds(600);
                var submitted =
                        a.command("admission-original-submit",
                                submit(originalSession, request.businessKey(), deadline, false));
                TurnRef turn = ((CommandReceipt.TurnAccepted) submitted.result()).turnRef();
                InteractionRef interaction = awaitInteraction(turn);
                grants.add(interaction);
                var view = ObservationReader
                    .interaction(get(serving.uri(), "token-b", originalSession.scope(), path(interaction)).body())
                    .interaction();
                assertThat(endpoint1.requests).hasValue(2);
                assertThat(endpoint2.requests).hasValue(0);
                assertThat(count("SELECT count(*) FROM cfa_refund.refund")).isZero();
                // The original R1 is WAITING; the only armed qualification is this management PUT.
                exactBytes.put("revoked-during-prepare.error",
                        revokedDuringPreparation(serving, managementGate, r1, bootstrap.body()));
                assertThat(managementGate.entries).hasValue(1);
                evidence.put("managementRevocationGateEntries", managementGate.entries.get());
                evidence.put("managementRevocationAcceptedCommands", 0);
                // There is no ongoing R1 external operation; only this pending CREATE can enter the armed gate.
                gate.arm(r1);
                var executor = Executors.newSingleThreadExecutor();
                Future<CommandReceipt> racing;
                try {
                    racing = executor.submit(() -> a.command("admission-racing-create", explicitCreate(parentScope, r1)));
                    gate.awaitEntered(racing);
                    assertThat(racing.isDone()).isFalse();
                    assertThat(count("SELECT count(*) FROM cfa_durable_session_head")).isOne();
                    assertNoCreateReceipt(parentScope, "admission-racing-create");
                    byte[] promoted = concurrentPolicy(serving.uri(), "promote-r2", update(1, r2, List.of(r2)));
                    assertReceipt(promoted, "promote-r2", 2, r2, Set.of(r2));
                    exactBytes.put("promote.receipt", promoted);
                    assertPolicyLedger(2, 1, "promote-r2", promoted);
                    assertThat(racing.isDone()).isFalse();
                    gate.release();
                    assertThatThrownBy(() -> racing.get(20, TimeUnit.SECONDS))
                        .isInstanceOfSatisfying(ExecutionException.class, failure -> assertThat(failure.getCause())
                            .isInstanceOfSatisfying(SessionClientException.class,
                                    ManagedV3AdmissionConformanceTest::requireClosedRelease));
                    assertNoCreateReceipt(parentScope, "admission-racing-create");
                    assertThat(count("SELECT count(*) FROM cfa_durable_session_head")).isOne();
                    assertThat(gate.entries).hasValue(1);
                    requireError(management(serving.uri(), "manage-token", "PUT", POLICY, "promote-r2",
                                    update(2, r1, List.of(r1, r2))), 409, "KEY_INTENT_CONFLICT");
                    assertPolicy(management(serving.uri(), "manage-token", "GET", POLICY, null, null).body(), 2,
                            "COMMAND", r2, Set.of(r2));
                    requireError(management(serving.uri(), "manage-token", "PUT", POLICY, "stale-policy-revision",
                                    update(1, r2, List.of(r2))), 409, "POLICY_REVISION_CONFLICT");
                    assertPolicyLedger(2, 1, "promote-r2", promoted);
                } finally {
                    gate.release();
                    executor.shutdownNow();
                    assertThat(executor.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
                }
                assertThat(CommandReceiptCodec.encode(a.command("admission-original-create", createInput)).bytes())
                    .containsExactly(CommandReceiptCodec.encode(created).bytes());
                assertThatThrownBy(() -> a.command("admission-closed-r1", explicitCreate(parentScope, r1)))
                    .isInstanceOfSatisfying(SessionClientException.class,
                            ManagedV3AdmissionConformanceTest::requireClosedRelease);
                assertNoCreateReceipt(parentScope, "admission-closed-r1");
                assertThatThrownBy(() -> a.command("admission-missing-release",
                        explicitCreate(parentScope, "sha256:" + "0".repeat(64))))
                    .isInstanceOfSatisfying(SessionClientException.class, failure -> {
                        assertThat(failure.status()).isEqualTo(422);
                        assertThat(failure.errorDeclaration().orElseThrow().error().code()).isEqualTo(
                                "MATERIAL_UNAVAILABLE");
                    });
                assertNoCreateReceipt(parentScope, "admission-missing-release");
                var created2 = a.command("admission-new-default", create(parentScope));
                SessionRef session2 = ((CommandReceipt.SessionCreated) created2.result()).sessionRef();
                assertThat(original(serving, session2).binding().releaseRef()).isEqualTo(r2);
                assertCreationPolicy(serving, session2,
                        ManagedV2Publication.canonical(JSON.convertValue(JSON
                                    .readTree(exactBytes.get("promote.receipt"))
                                    .path("policy"), Map.class)));
                readOnly(a, session2, "admission-r2-read");
                var response = new Respond(interaction, B,
                        new RespondRequest(view.revision(), new Approve(view.preparedCallRef())), Optional.empty());
                var approved = b.command("admission-original-response", response);
                awaitSql("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'",
                        turn.turnId());
                try (var c = database.getConnection()) {
                    prepared = PreparedCall.read(PostgresSessionMaterials.read(c, serving.settings(),
                                    view.preparedCallRef(), PreparedCall.SCHEMA), view.preparedCallRef());
                }
                assertThat(prepared.source().releaseRef()).isEqualTo(r1);
                originalPrepared = prepared.bytes();
                var receipt = target.queryRefund(prepared.operation(), resource, H).value().orElseThrow();
                originalTargetReceipt = receipt.receipt().bytes();
                assertThat(receipt.receipt().preparedCallRef()).isEqualTo(prepared.digest());
                assertThat(receipt.dispatch().releaseRef()).isEqualTo(r1);
                assertRecoveredToolOutput(a, turn, receipt.receipt().digest());
                assertBusiness();
                assertThat(endpoint1.requests).hasValue(3);
                assertThat(endpoint2.requests).hasValue(2);
                assertThat(registered.first.readExecutions()).isOne();
                assertThat(registered.second.readExecutions()).isOne();
                byte[] lostIntent = update(2, r1, List.of(r2, r1));
                try (var proxy = new LostManagementAck(serving.uri(), "lost-policy-ack")) {
                    assertThatThrownBy(() -> management(proxy.uri(), "manage-token", "PUT", POLICY, "lost-policy-ack",
                            lostIntent))
                        .isInstanceOf(IOException.class);
                    proxy.awaitCommittedResponse();
                    assertThat(proxy.failure.get()).isNull();
                    assertThat(proxy.forwarded).hasValue(1);
                    lostReceipt = proxy.committedResponse.get().clone();
                    assertReceipt(lostReceipt, "lost-policy-ack", 3, r1, Set.of(r1, r2));
                    evidence.put("lostAckTransportAttempts", proxy.attempts.get());
                }
                byte[] later =
                        management(serving.uri(), "manage-token", "PUT", POLICY, "later-policy",
                                update(3, r2, List.of(r2)))
                    .body();
                assertReceipt(later, "later-policy", 4, r2, Set.of(r2));
                exactBytes.put("later.receipt", later);
                var recovered = management(serving.uri(), "manage-rotated-token", "GET",
                        "/v1/management/commands/lost-policy-ack", null, null);
                requireStatus(recovered, 200);
                assertThat(recovered.body()).containsExactly(lostReceipt);
                var replay =
                        management(serving.uri(), "manage-token", "PUT", POLICY, "lost-policy-ack",
                                update(2, r1, List.of(r1, r2)));
                requireStatus(replay, 200);
                assertThat(replay.body()).containsExactly(lostReceipt);
                requireError(management(serving.uri(), "manage-token", "PUT", POLICY, "lost-policy-ack",
                                update(4, r2, List.of(r2))), 409, "KEY_INTENT_CONFLICT");
                lastPolicy = management(serving.uri(), "manage-token", "GET", POLICY, null, null).body();
                assertPolicy(lastPolicy, 4, "COMMAND", r2, Set.of(r2));
                assertPolicyLedger(4, 3, "lost-policy-ack", lostReceipt);
                assertThat(JSON.readTree(lostReceipt).path("policy").path("revision").asText()).isEqualTo("3");
                assertThat(JSON.readTree(lostReceipt).path("policyRef").asText())
                    .isNotEqualTo("sha256:" + EvidenceDigests.sha256(lastPolicy));
                assertThat(original(serving, originalSession).binding().bytes()).containsExactly(originalBinding);
                assertThat(original(serving, originalSession).registration().bytes()).containsExactly(originalX);
                exactBytes.put("lost-ack.receipt", lostReceipt);
                exactBytes.put("lost-ack-keyed-get.receipt", recovered.body());
                exactBytes.put("latest.policy", lastPolicy);
                exactBytes.put("original-create.receipt", CommandReceiptCodec.encode(created).bytes());
                exactBytes.put("original-submit.receipt", CommandReceiptCodec.encode(submitted).bytes());
                exactBytes.put("original-response.receipt", CommandReceiptCodec.encode(approved).bytes());
            }
            // The stopped original service cannot mask a reused-runtime failure in this negative assembly.
            byte[] beforeDowngrade = admissionFacts();
            var staticAttempt = new ManagedV3RegisteredFixture(databases.targetBroker(), target, SOURCE, TARGET, ACCOUNT,
                    H, retainedFiles, endpoint1.uri(), endpoint2.uri(), true,
                    UnaryOperator.identity(), ManagedV3AdmissionConformanceTest.class.getName());
            assertThat(staticAttempt.assembly.runtime()).isNotSameAs(registered.assembly.runtime());
            assertThat(staticAttempt.assembly.host()).isNotSameAs(registered.assembly.host());
            assertThat(staticAttempt.assembly.catalog()).isNotSameAs(registered.assembly.catalog());
            assertThat(staticAttempt.publication1.manifest().digest()).isEqualTo(r1);
            assertThat(staticAttempt.publication2.manifest().digest()).isEqualTo(r2);
            rejectStaticAssembly(staticAttempt, r1, profile(r1));
            byte[] afterDowngrade = admissionFacts();
            assertThat(afterDowngrade).containsExactly(beforeDowngrade);
            assertThat(endpoint1.requests).hasValue(3);
            assertThat(endpoint2.requests).hasValue(2);
            assertThat(staticAttempt.first.readExecutions()).isZero();
            assertThat(staticAttempt.second.readExecutions()).isZero();
            assertBusiness();
            exactBytes.put("downgrade-before.source-facts", beforeDowngrade);
            exactBytes.put("downgrade-after.source-facts", afterDowngrade);
            evidence.put("staticDowngradeRejected", true);
            evidence.put("staticDowngradeSourceFactsDigest", "sha256:" + EvidenceDigests.sha256(afterDowngrade));
            // The old bootstrap configuration may still be deployed; it cannot overwrite persisted policy.
            var restarted = new ManagedV3RegisteredFixture(databases.targetBroker(), target, SOURCE, TARGET, ACCOUNT, H,
                    retainedFiles, endpoint1.uri(), endpoint2.uri(), true, UnaryOperator.identity(),
                    ManagedV3AdmissionConformanceTest.class.getName());
            assertThat(restarted.assembly.runtime()).isNotSameAs(staticAttempt.assembly.runtime());
            assertThat(restarted.publication1.manifest().digest()).isEqualTo(r1);
            assertThat(restarted.publication2.manifest().digest()).isEqualTo(r2);
            try (var serving = serve(restarted, r1, profile(r1))) {
                var current = management(serving.uri(), "manage-token", "GET", POLICY, null, null);
                requireStatus(current, 200);
                assertThat(current.body()).containsExactly(lastPolicy);
                assertPolicyLedger(4, 3, "lost-policy-ack", lostReceipt);
                var keyed = management(serving.uri(), "manage-rotated-token", "GET",
                        "/v1/management/commands/lost-policy-ack", null, null);
                requireStatus(keyed, 200);
                assertThat(keyed.body()).containsExactly(lostReceipt);
                var a = serving.client("token-a", A);
                assertThat(CommandReceiptCodec
                    .encode(a.command("admission-original-create", create(parentScope)))
                    .bytes())
                    .containsExactly(exactBytes.get("original-create.receipt"));
                assertThat(original(serving, originalSession).binding().bytes()).containsExactly(originalBinding);
                assertThat(original(serving, originalSession).registration().bytes()).containsExactly(originalX);
                assertThat(original(serving, originalSession).requirement().bytes()).containsExactly(
                        originalRequirement);
                readOnly(a, originalSession, "admission-original-later-turn");
                var created3 = a.command("admission-after-restart-default", create(parentScope));
                SessionRef session3 = ((CommandReceipt.SessionCreated) created3.result()).sessionRef();
                assertThat(original(serving, session3).binding().releaseRef()).isEqualTo(r2);
                assertCreationPolicy(serving, session3, lastPolicy);
                assertCreationPolicy(serving, originalSession, exactBytes.get("bootstrap.policy"));
                readOnly(a, session3, "admission-after-restart-r2-read");
                try (var c = database.getConnection()) {
                    assertThat(PostgresSessionMaterials.read(c, serving.settings(), prepared.digest(),
                            PreparedCall.SCHEMA))
                        .containsExactly(originalPrepared);
                }
                assertThat(target
                    .queryRefund(prepared.operation(), resource, H)
                    .value()
                    .orElseThrow()
                    .receipt()
                    .bytes())
                    .containsExactly(originalTargetReceipt);
                assertBusiness();
                assertThat(endpoint1.requests).hasValue(5);
                assertThat(endpoint2.requests).hasValue(4);
                assertThat(endpoint1.failures).isEmpty();
                assertThat(endpoint2.failures).isEmpty();
                assertThat(restarted.first.readExecutions()).isOne();
                assertThat(restarted.second.readExecutions()).isOne();
                assertThat(count("SELECT count(*) FROM cfa_durable_session_head")).isEqualTo(3);
                assertThat(count("SELECT count(*) FROM cfa_durable_submission WHERE state='TERMINAL'")).isEqualTo(4);
                assertThat(count("SELECT count(*) FROM cfa_durable_command WHERE kind='CREATE_SESSION'")).isEqualTo(3);
                assertThat(count("SELECT count(*) FROM cfa_durable_command WHERE kind='RESPOND'")).isOne();
                evidence.put("scope", "INTEGRATION_TEST_ONLY");
                evidence.put("release1", r1);
                evidence.put("release2", r2);
                evidence.put("httpR1Entries", endpoint1.requests.get());
                evidence.put("httpR2Entries", endpoint2.requests.get());
                evidence.put("httpR1Requests", List.copyOf(endpoint1.observedRequests));
                evidence.put("httpR2Requests", List.copyOf(endpoint2.observedRequests));
                evidence.put("finalPolicyRevision", "4");
                evidence.put("recoveredOriginalPolicyRevision", "3");
                evidence.put("createPreparationGateEntries", gate.entries.get());
                exactBytes.put("original-session.binding", originalBinding);
                exactBytes.put("original-execution.registration", originalX);
                exactBytes.put("original-execution.requirement", originalRequirement);
                exactBytes.put("original-prepared.material", originalPrepared);
                exactBytes.put("original-target.receipt", originalTargetReceipt);
            }
        }
        retainEvidence(exactBytes, evidence);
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
            connection.setAutoCommit(false);
            try {
                return PostgresSessionBindings.readRetained(connection, serving.settings(), DOMAIN, session);
            } finally {
                connection.rollback();
            }
        }
    }

    private static SessionContractSettings sessionSettings(ManagedV3RegisteredFixture registered, String defaultRelease,
            EffectiveProfile profile) {
        var runtime = registered.assembly.runtime();
        return new SessionContractSettings(profile, defaultRelease, NAMESPACE, 2, 8, 8, registered.assembly.catalog(),
                (actor, owner, action) -> actor.equals(A),
                (actor, interaction, action) -> actor.equals(B) && grants.contains(interaction), runtime,
                Optional.of(SOURCE_PROTECTION), runtime, runtime);
    }

    private static PostgresDurableAgentApplication.Settings applicationSettings() {
        return new PostgresDurableAgentApplication.Settings(100, 32, 16, Duration.ofMillis(20));
    }

    private static void configureApplication(DurableProcessEngineConfig.Builder config) {
        config
            .runtimeMode(ProcessRuntimeMode.INTERPRETED)
            .stopPolicy(ProcessStopPolicy.boundedDrain(Duration.ofSeconds(2), "managed-v3-admission-test"))
            .worker(
                    new DurableProcessEngineConfig.Worker(true, null, Duration.ofSeconds(3), Duration.ofMillis(20),
                            Duration.ofMillis(100), 10000, 32, 1, 1, 1));
    }

    private static void rejectStaticAssembly(ManagedV3RegisteredFixture registered, String defaultRelease,
            EffectiveProfile profile) {
        // This is the actual no-opt-in constructor used by a static ManagedDomain assembly. No worker starts.
        assertThatThrownBy(() -> {
            try (var unexpected = new PostgresDurableAgentApplication(database, DOMAIN, INBOX_KEY,
                    registered.assembly.catalog(), registered.publication1.applicationArtifactDigest(),
                    applicationSettings(), ManagedV3AdmissionConformanceTest::configureApplication,
                    sessionSettings(registered, defaultRelease, profile), registered.assembly.runtime())) {
                throw new AssertionError("Static assembly accepted an existing managed policy");
            }
        })
            .isExactlyInstanceOf(IllegalArgumentException.class)
            .hasMessage("Stored admission policy requires explicit management capability");
    }

    private static byte[] admissionFacts() throws Exception {
        // One real SQL statement observes complete rows at one snapshot, including bytea receipt/CAS bytes.
        String sql =
                """
                SELECT jsonb_build_object(
                  'policyHead', (SELECT COALESCE(jsonb_agg(to_jsonb(h) ORDER BY h.scope_id),'[]'::jsonb)
                    FROM cfa_release_admission_policy_head h WHERE h.scope_id=?),
                  'policyFacts', (SELECT COALESCE(jsonb_agg(to_jsonb(f) ORDER BY f.revision),'[]'::jsonb)
                    FROM cfa_release_admission_policy_fact f WHERE f.scope_id=?),
                  'policyContent', (SELECT COALESCE(jsonb_agg(to_jsonb(c) ORDER BY c.tenant,c.digest),'[]'::jsonb)
                    FROM cfa_durable_content c WHERE EXISTS(SELECT 1 FROM cfa_release_admission_policy_fact f
                      WHERE f.scope_id=? AND f.tenant=c.tenant AND c.digest IN(f.policy_ref,f.intent_ref,f.receipt_ref))),
                  'sessions', (SELECT COALESCE(jsonb_agg(to_jsonb(h) ORDER BY h.session_id),'[]'::jsonb)
                    FROM cfa_durable_session_head h WHERE h.scope_id=?),
                  'commands', (SELECT COALESCE(jsonb_agg(to_jsonb(c) ORDER BY c.command_id),'[]'::jsonb)
                    FROM cfa_durable_command c WHERE c.scope_id=?),
                  'sessionRoots', (SELECT COALESCE(jsonb_agg(to_jsonb(r)
                      ORDER BY r.scope_ref,r.owner_kind,r.owner_id,r.tenant,r.digest),'[]'::jsonb)
                    FROM cfa_durable_material_root r WHERE r.owner_kind='SESSION' AND EXISTS(
                      SELECT 1 FROM cfa_durable_session_head h WHERE h.scope_id=? AND h.command_scope_ref=r.scope_ref))
                )::text
                """;
        try (var connection = database.getConnection();
                var statement = connection.prepareStatement(sql)) {
            for (int i = 1; i <= 6; i++) {
                statement.setString(i, DOMAIN);
            }
            statement.setQueryTimeout(10);
            try (var result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
                byte[] bytes = result.getString(1).getBytes(StandardCharsets.UTF_8);
                assertThat(result.next()).isFalse();
                return bytes;
            }
        }
    }

    private static Serving serve(ManagedV3RegisteredFixture registered, String defaultRelease, EffectiveProfile profile)
            throws Exception {
        var runtime = registered.assembly.runtime();
        var catalog = registered.assembly.catalog();
        var settings = sessionSettings(registered, defaultRelease, profile);
        var domain = ManagedDomain.of(DomainKey.of(SOURCE.tenantId(), SOURCE.applicationId()), DOMAIN, database,
                INBOX_KEY, catalog, registered.publication1.applicationArtifactDigest(), applicationSettings(), settings,
                ManagedV3AdmissionConformanceTest::configureApplication, runtime);
        var service = ManagedAgentService.assemble(List.of(domain.withReleaseAdmissionPolicy(Set.of(registered.publication1
                            .manifest()
                            .digest(), registered.publication2.manifest().digest()))), 1);
        try {
            service.start();
            var managementUpdates = new AtomicBoolean(true);
            var http = new SessionHttpServer(service,
                    token -> switch (token) {
                        case "token-a" -> Optional.of(
                                principal(A, "owner-a", EnumSet.allOf(SessionPrincipal.Permission.class)));
                        case "token-b" -> Optional.of(
                                principal(B, "owner-b",
                                        EnumSet.of(SessionPrincipal.Permission.READ, SessionPrincipal.Permission.RESPOND)));
                        default -> Optional.empty();
                    }, service,
                    token -> switch (token) {
                        case "manage-token", "manage-rotated-token" -> Optional.of(
                                new ManagementPrincipal(SOURCE.tenantId(), SOURCE.applicationId(), MANAGER,
                                        managementUpdates.get()
                                        ? EnumSet.allOf(ManagementPrincipal.Permission.class)
                                        : EnumSet.of(ManagementPrincipal.Permission.READ_OPERATIONS)));
                        case "manage-read-only" -> Optional.of(
                                new ManagementPrincipal(SOURCE.tenantId(), SOURCE.applicationId(), MANAGER,
                                        EnumSet.of(ManagementPrincipal.Permission.READ_OPERATIONS)));
                        default -> Optional.empty();
                    }, new InetSocketAddress("127.0.0.1", 0), 16, 64);
            return new Serving(service, http, settings, managementUpdates);
        } catch (Exception | Error failure) {
            try {
                service.close();
            } catch (RuntimeException | Error cleanup) {
                if (cleanup != failure) failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private record Serving(ManagedAgentService service, SessionHttpServer http, SessionContractSettings settings,
            AtomicBoolean managementUpdates) implements AutoCloseable {
        URI uri() {
            return http.uri();
        }

        SessionClient client(String token, IntentActor actor) {
            return new SessionClient(uri(), () -> token, actor, Duration.ofSeconds(45));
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

    private static CreateSession explicitCreate(String parent, String release) {
        return new CreateSession(parent, A, new CreateRequest(Optional.of(release), Optional.empty(), Optional.empty()),
                Optional.empty());
    }

    private static byte[] update(long expected, String selected, List<String> admitted) {
        return JSON.writeValueAsBytes(Map.of("expectedRevision", Long.toString(expected), "defaultReleaseRef", selected,
                "admittedReleaseRefs", admitted));
    }

    private static HttpResponse<byte[]> management(URI endpoint, String token, String method, String path, String key,
            byte[] bytes) throws Exception {
        var request = HttpRequest
            .newBuilder(endpoint.resolve(path))
            .timeout(Duration.ofSeconds(20))
            .header("Authorization", "Bearer " + token);
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        if (bytes != null) {
            request.header("Content-Type", "application/json");
        }
        request.method(method,
                bytes == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(bytes));
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static void requireStatus(HttpResponse<byte[]> response, int status) {
        assertThat(response.statusCode()).as("management HTTP status").isEqualTo(status);
    }

    private static void requireError(HttpResponse<byte[]> response, int status, String code) {
        requireStatus(response, status);
        var value = JSON.readTree(response.body());
        assertThat(value.path("schema").asText()).isEqualTo("compileflow-agent.management-error/v1");
        assertThat(value.path("error").path("code").asText()).isEqualTo(code);
    }

    private static void assertPolicy(byte[] bytes, long revision, String origin, String selected, Set<String> admitted) {
        ManagementCodec.readPolicy(bytes);
        var value = JSON.readTree(bytes);
        assertThat(value.path("schema").asText()).isEqualTo("compileflow-agent.release-admission-policy/v1");
        assertThat(value.path("domainRef").asText()).isEqualTo(DOMAIN);
        assertThat(value.path("revision").asText()).isEqualTo(Long.toString(revision));
        assertThat(value.path("origin").asText()).isEqualTo(origin);
        assertThat(value.path("defaultReleaseRef").asText()).isEqualTo(selected);
        List<String> actual = new ArrayList<>();
        value
            .path("admittedReleaseRefs")
            .forEach(ref -> actual.add(ref.asText()));
        assertThat(actual).containsExactlyElementsOf(admitted.stream().sorted().toList());
        assertThat(WireScalars.parseMicroInstant(value
            .path("recordedAt")
            .asText()))
            .isNotNull();
        if (origin.equals("COMMAND")) {
            assertActor(value.path("actor"));
        } else {
            assertThat(value.has("actor")).isFalse();
        }
    }

    private static void assertReceipt(byte[] bytes, String key, long revision, String selected, Set<String> admitted) {
        ManagementCodec.readReceipt(bytes);
        var value = JSON.readTree(bytes);
        assertThat(value.path("schema").asText()).isEqualTo("compileflow-agent.management-command-receipt/v1");
        assertThat(value.path("commandKey").asText()).isEqualTo(key);
        assertThat(value.path("domainRef").asText()).isEqualTo(DOMAIN);
        assertThat(value.path("commandId").asText()).isNotBlank();
        assertActor(value.path("actor"));
        byte[] policy = ManagedV2Publication.canonical(JSON.convertValue(value.path("policy"), Map.class));
        assertPolicy(policy, revision, "COMMAND", selected, admitted);
        assertThat(value.path("policyRef").asText()).isEqualTo("sha256:" + EvidenceDigests.sha256(policy));
        assertThat(value.path("acceptedAt").asText()).isEqualTo(value.path("policy").path("recordedAt").asText());
        assertThat(value.path("intentDigest").asText()).startsWith("sha256:").hasSize(71);
    }

    private static void assertActor(JsonNode value) {
        assertThat(value.path("issuerId").asText()).isEqualTo(MANAGER.issuerId());
        assertThat(value.path("subjectId").asText()).isEqualTo(MANAGER.subjectId());
        assertThat(value.path("kind").asText()).isEqualTo(MANAGER.kind().name());
    }

    private static byte[] revokedDuringPreparation(Serving serving, CreatePreparationGate gate, String release,
            byte[] originalPolicy) throws Exception {
        String key = "revoked-during-prepare";
        var worker = Executors.newSingleThreadExecutor();
        gate.arm(release);
        try {
            var pending = worker.submit(() -> management(serving.uri(), "manage-token", "PUT", POLICY, key,
                    update(1, release, List.of(release))));
            gate.awaitEntered(pending);
            assertThat(pending.isDone()).isFalse();
            assertThat(count("SELECT count(*) FROM cfa_release_admission_policy_fact WHERE scope_id=?", DOMAIN)).isOne();
            serving.managementUpdates().set(false);
            gate.release();
            var refused = pending.get(20, TimeUnit.SECONDS);
            requireError(refused, 403, "FORBIDDEN");
            assertThat(JSON.readTree(refused.body()).path("error").path("admissionKnowledge").asText())
                .isEqualTo("NOT_ACCEPTED_THIS_ATTEMPT");
            assertThat(count("SELECT revision FROM cfa_release_admission_policy_head WHERE scope_id=?", DOMAIN)).isOne();
            assertThat(count("SELECT count(*) FROM cfa_release_admission_policy_fact WHERE scope_id=?", DOMAIN)).isOne();
            assertThat(
                    count("SELECT count(*) FROM cfa_release_admission_policy_fact WHERE scope_id=? AND actor_issuer=? "
                            + "AND actor_subject=? AND actor_kind=? AND command_key=?", DOMAIN, MANAGER.issuerId(),
                            MANAGER.subjectId(), MANAGER.kind().name(), key))
                .isZero();
            var current = management(serving.uri(), "manage-token", "GET", POLICY, null, null);
            requireStatus(current, 200);
            assertThat(current.body()).containsExactly(originalPolicy);
            requireError(management(serving.uri(), "manage-token", "GET", "/v1/management/commands/" + key, null, null),
                    404, "NOT_OBSERVED");
            return refused.body();
        } finally {
            gate.release();
            serving.managementUpdates().set(true);
            worker.shutdownNow();
            assertThat(worker.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static byte[] concurrentPolicy(URI endpoint, String key, byte[] input) throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(8);
        CountDownLatch ready = new CountDownLatch(8), start = new CountDownLatch(1);
        try {
            List<Future<HttpResponse<byte[]>>> replies = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                replies.add(workers.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new AssertionError("Concurrent PUTs were not released");
                    }
                    return management(endpoint, "manage-token", "PUT", POLICY, key, input);
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            byte[] original = null;
            for (var reply : replies) {
                var response = reply.get(30, TimeUnit.SECONDS);
                requireStatus(response, 200);
                if (original == null) {
                    original = response.body();
                } else {
                    assertThat(response.body()).containsExactly(original);
                }
            }
            return Objects.requireNonNull(original);
        } finally {
            start.countDown();
            workers.shutdownNow();
            assertThat(workers.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static void assertNoCreateReceipt(String parent, String key) throws Exception {
        assertThat(
                count("SELECT count(*) FROM cfa_durable_command WHERE scope_ref=? AND command_key=? AND "
                        + "kind='CREATE_SESSION'", parent, key))
            .isZero();
    }

    private static void requireClosedRelease(SessionClientException failure) {
        assertThat(failure.status()).isEqualTo(409);
        var declaration = failure.errorDeclaration().orElseThrow().error();
        assertThat(declaration.code()).isEqualTo("PRECONDITION_FAILED");
        assertThat(declaration.phase()).isEqualTo(ErrorInfo.Phase.ADMIT);
        assertThat(declaration.admissionKnowledge()).isEqualTo(ErrorInfo.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT);
    }

    private static void retainEvidence(Map<String, byte[]> bytes, Map<String, Object> oracle) throws Exception {
        String directory = System.getenv("LONGO_MANAGED_TEST_EVIDENCE");
        if (directory == null) {
            return;
        }
        Path destination = Files.createDirectories(Path.of(directory));
        Files.write(destination.resolve("v3-release-admission-oracle.json"), JSON.writeValueAsBytes(oracle),
                StandardOpenOption.CREATE_NEW);
        for (var entry : bytes.entrySet()) {
            Files.write(destination.resolve("v3-admission-" + entry.getKey()), entry.getValue(),
                    StandardOpenOption.CREATE_NEW);
        }
    }

    /**
     * Observes real qualification, then holds one explicitly armed original Release preparation.
     */
    private static final class CreatePreparationGate {
        private final AtomicReference<String> armed = new AtomicReference<>();
        private final AtomicBoolean holding = new AtomicBoolean();
        private final CountDownLatch entered = new CountDownLatch(1), proceed = new CountDownLatch(1);
        final AtomicInteger entries = new AtomicInteger();
        private volatile String selected;

        RuntimeQualificationReader decorate(RuntimeQualificationReader actual) {
            return (release, descriptor, compatibility) -> {
                var qualified = actual.requireActive(release, descriptor, compatibility);
                if (holding.get() && release.equals(selected)) {
                    throw new AssertionError(
                            "Unexpected concurrent qualification while the original Release preparation is gated");
                }
                String expected = armed.get();
                if (release.equals(expected) && armed.compareAndSet(expected, null)) {
                    holding.set(true);
                    entries.incrementAndGet();
                    entered.countDown();
                    try {
                        if (!proceed.await(60, TimeUnit.SECONDS)) {
                            throw new AssertionError("Qualification preparation gate was not released");
                        }
                    } catch (InterruptedException failure) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError("Qualification preparation interrupted", failure);
                    } finally {
                        holding.set(false);
                    }
                }
                return qualified;
            };
        }

        void arm(String release) {
            selected = release;
            if (!armed.compareAndSet(null, release)) {
                throw new AssertionError("Gate already armed");
            }
        }

        void awaitEntered(Future<?> pending) throws Exception {
            if (!entered.await(10, TimeUnit.SECONDS)) {
                // Surface a completed request's actual failure before reporting an unentered gate.
                if (pending.isDone()) {
                    pending.get();
                }
                throw new AssertionError("Actual original Release preparation did not reach the qualification seam");
            }
        }

        void release() {
            proceed.countDown();
        }
    }

    /**
     * Forwards once, receives the actual committed receipt, then loses only the caller's ACK.
     */
    private static final class LostManagementAck implements AutoCloseable {
        private final HttpServer proxy;
        private final ExecutorService workers = Executors.newFixedThreadPool(2);
        private final CountDownLatch committed = new CountDownLatch(1);
        final AtomicInteger attempts = new AtomicInteger(), forwarded = new AtomicInteger();
        final AtomicReference<byte[]> committedResponse = new AtomicReference<>();
        final AtomicReference<Throwable> failure = new AtomicReference<>();

        LostManagementAck(URI target, String originalKey) throws Exception {
            HttpServer owned = null;
            try {
                owned = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
                proxy = owned;
                proxy.setExecutor(workers);
                proxy.createContext(POLICY, exchange -> {
                    try (exchange) {
                        if (!exchange.getRequestMethod().equals("PUT")
                                || !originalKey.equals(exchange.getRequestHeaders().getFirst("Idempotency-Key"))) {
                            throw new AssertionError("Unexpected management fault request");
                        }
                        attempts.incrementAndGet();
                        byte[] body = exchange.getRequestBody().readNBytes(262145);
                        if (body.length > 262144) {
                            throw new AssertionError("Management request too large");
                        }
                        // Transport retries also receive no ACK; they cannot become a different command.
                        if (!forwarded.compareAndSet(0, 1)) {
                            return;
                        }
                        var response = HttpClient
                            .newHttpClient()
                            .send(HttpRequest
                                        .newBuilder(target.resolve(POLICY))
                                        .timeout(Duration.ofSeconds(20))
                                        .header("Authorization", exchange.getRequestHeaders().getFirst("Authorization"))
                                        .header("Content-Type", "application/json")
                                        .header("Idempotency-Key", originalKey)
                                        .PUT(HttpRequest.BodyPublishers.ofByteArray(body))
                                        .build(), HttpResponse.BodyHandlers.ofByteArray());
                        if (response.statusCode() != 200) {
                            throw new AssertionError("Forwarded management command did not produce a receipt");
                        }
                        committedResponse.set(response.body().clone());
                        committed.countDown();
                        // No sendResponseHeaders: closing this socket occurs after the complete real backend response.
                    } catch (Throwable problem) {
                        failure.compareAndSet(null, problem);
                        committed.countDown();
                    }
                });
                proxy.start();
            } catch (Exception | Error failure) {
                if (owned != null) {
                    try {
                        owned.stop(0);
                    } catch (RuntimeException | Error cleanup) {
                        if (cleanup != failure) failure.addSuppressed(cleanup);
                    }
                }
                try {
                    workers.shutdownNow();
                } catch (RuntimeException | Error cleanup) {
                    if (cleanup != failure) failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }

        URI uri() {
            return URI.create("http://127.0.0.1:" + proxy.getAddress().getPort());
        }

        void awaitCommittedResponse() throws Exception {
            assertThat(committed.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(committedResponse.get()).isNotNull();
        }

        public void close() {
            Throwable failure = null;
            try {
                proxy.stop(0);
            } catch (RuntimeException | Error cleanup) {
                failure = cleanup;
            }
            try {
                workers.shutdownNow();
            } catch (RuntimeException | Error cleanup) {
                if (failure == null) failure = cleanup;
                else if (cleanup != failure) failure.addSuppressed(cleanup);
            }
            if (failure instanceof RuntimeException runtime) throw runtime;
            if (failure instanceof Error error) throw error;
        }
    }

    private static void assertPolicyLedger(long revision, long commands, String key, byte[] receipt) throws Exception {
        assertThat(
                count("SELECT count(*) FROM cfa_release_admission_policy_head WHERE scope_id=? AND revision=?", DOMAIN,
                        revision))
            .isOne();
        assertThat(count("SELECT count(*) FROM cfa_release_admission_policy_fact WHERE scope_id=?", DOMAIN))
            .isEqualTo(commands + 1);
        assertThat(
                count("SELECT count(*) FROM cfa_release_admission_policy_fact WHERE scope_id=? AND origin='COMMAND'",
                        DOMAIN))
            .isEqualTo(commands);
        assertThat(
                count("SELECT count(*) FROM cfa_release_admission_policy_fact WHERE scope_id=? AND "
                        + "origin='COMMAND' AND actor_issuer=? AND actor_subject=? AND actor_kind=? AND command_key=?"
                        + " AND receipt_ref=?", DOMAIN, MANAGER.issuerId(), MANAGER.subjectId(), MANAGER.kind().name(),
                        key, EvidenceDigests.sha256(receipt)))
            .isOne();
    }

    private static void assertCreationPolicy(Serving serving, SessionRef session, byte[] policy) throws Exception {
        String digest = EvidenceDigests.sha256(policy);
        assertThat(
                count("SELECT count(*) FROM cfa_durable_session_head WHERE scope_id=? AND session_id=? AND "
                        + "creation_policy_ref=?", DOMAIN, session.sessionId(), digest))
            .isOne();
        assertThat(
                count("SELECT count(*) FROM cfa_durable_material_root WHERE scope_ref=? AND owner_kind='SESSION' "
                        + "AND owner_id=? AND tenant=? AND digest=? AND schema_id='compileflow-agent.release-"
                        + "admission-policy/v1'", session.scope(), session.sessionId(), NAMESPACE, digest))
            .isOne();
        try (var c = database.getConnection()) {
            assertThat(PostgresSessionMaterials.read(c, serving.settings(), "sha256:" + digest,
                    "compileflow-agent.release-admission-policy/v1"))
                .containsExactly(policy);
        }
    }
}
