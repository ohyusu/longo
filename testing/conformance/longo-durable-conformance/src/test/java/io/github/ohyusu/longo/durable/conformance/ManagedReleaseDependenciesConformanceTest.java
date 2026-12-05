package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.client.SessionClientException;
import io.github.ohyusu.longo.client.ManagementClient;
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
import io.github.ohyusu.longo.api.management.ReleaseDependencies;
import io.github.ohyusu.longo.protocol.management.ManagementCodec;

/**
 * Actual source dependency inventory and existing Java lifecycle, without a retirement authority.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_RELEASE_DEPENDENCIES_TEST_URL", matches = ".+")
class ManagedReleaseDependenciesConformanceTest {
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
    void exactReleaseInventorySurvivesClosedAdmissionDrainFailureAndFreshRecovery() throws Exception {
        databases = ManagedV2Databases.open("LONGO_MANAGED_RELEASE_DEPENDENCIES_TEST_URL");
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
        seedTarget();
        Path retainedFiles = Files.createDirectory(temporary.resolve("registered"));
        var evidence = new LinkedHashMap<String, Object>();
        var raw = new LinkedHashMap<String, byte[]>();
        try (var endpoint1 = new ManagedV3HttpModel.Endpoint("R1");
                var endpoint2 = new ManagedV3HttpModel.Endpoint("R2");
                var faults = new TargetCommitAckFault()) {
            var observer = target(databases.targetBroker());
            var target = target(faults.wrap(databases.targetBroker()));
            var key = new BusinessKey(TARGET.authorityId(), TARGET.tenantId(), TARGET.applicationId(), "refund",
                    "dependencies-original-request");
            var resource = TargetResource.order(TARGET.authorityId(), TARGET.tenantId(), TARGET.applicationId(), ACCOUNT,
                    "orders", "order");
            assertThat(target
                .createRefundRequest(actor(A), key, resource,
                        new RefundParameters("order", 100, ManagedV2Fixture.INITIAL_ORDER_VERSION))
                .status())
                .isEqualTo(PostgresRefundAuthority.Status.CONFIRMED);
            // A fresh real static domain supports observation without enabling online admission.
            var initial = registered(target, retainedFiles, endpoint1.uri(), endpoint2.uri());
            String r1 = initial.publication1.manifest().digest();
            String r2 = initial.publication2.manifest().digest();
            EffectiveProfile originalProfile = profile(r1);
            try (var serving = serve(initial, r1, originalProfile, false)) {
                var staticView = dependencies(serving, r1, "static", raw);
                assertThat(staticView.source().policy()).isEmpty();
                assertEmptySource(staticView);
                assertLocal(staticView, ReleaseDependencies.ServiceState.RUNNING, 1);
                try (var management = ManagementClient.open(new ManagementClient.Options(serving.uri(),
                        () -> "manage-read-only", DOMAIN, MANAGER, Duration.ofSeconds(20), ManagementCodec.MAX_BYTES))) {
                    var typed = management.dependencies(r1).toCompletableFuture().get(25, TimeUnit.SECONDS);
                    assertThat(typed.domainRef()).isEqualTo(DOMAIN);
                    assertThat(typed.releaseRef()).isEqualTo(r1);
                    assertThat(typed.coverage()).isEqualTo(staticView.coverage());
                    // Separate reads have separate source/local observation times. This idle fixture has stable counts.
                    assertThat(typed.source()).usingRecursiveComparison().ignoringFields("observedAt")
                        .isEqualTo(staticView.source());
                    assertThat(typed.local()).usingRecursiveComparison().ignoringFields("observedAt")
                        .isEqualTo(staticView.local());
                    evidence.put("typedStaticDependencies", Map.of("domainRef", typed.domainRef(),
                            "releaseRef", typed.releaseRef(), "coverage", typed.coverage().name(),
                            "sourceObservedAt", typed.source().observedAt().toString(),
                            "localObservedAt", typed.local().observedAt().toString()));
                }
                assertThat(count("SELECT count(*) FROM cfa_release_admission_policy_head")).isZero();
                assertThat(count("SELECT count(*) FROM cfa_durable_session_head")).isZero();
                requireStatus(management(serving.uri(), "token-a", "GET", dependenciesPath(r1), null, null), 401);
                requireStatus(management(serving.uri(), "manage-no-read", "GET", dependenciesPath(r1), null, null), 403);
            }
            assertThat(endpoint1.requests).hasValue(0);
            assertThat(endpoint2.requests).hasValue(0);

            var first = registered(target, retainedFiles, endpoint1.uri(), endpoint2.uri());
            assertThat(first.assembly.runtime()).isNotSameAs(initial.assembly.runtime());
            assertThat(first.publication1.manifest().digest()).isEqualTo(r1);
            SessionRef idle, waiting;
            TurnRef turn;
            CommandReceipt createReceipt, responseReceipt;
            CreateSession originalCreate;
            Respond originalResponse;
            PostgresSessionBindings.Retained retained;
            PreparedCall prepared;
            PostgresRefundAuthority.Receipt originalTarget;
            byte[] preparedBytes, approvalBytes, targetBytes, resultBytes, dispatchBytes;
            ManagedV3RegisteredFixture replacement;
            try (var serving = serve(first, r1, originalProfile, true)) {
                var a = serving.client("token-a", A);
                var b = serving.client("token-b", B);
                String parent = JSON.readTree(a.creationScope().bytes()).path("scope").asString();
                idle = ((CommandReceipt.SessionCreated) a.command("dependencies-idle-create", create(parent)).result())
                    .sessionRef();
                originalCreate = create(parent);
                createReceipt = a.command("dependencies-wait-create", originalCreate);
                waiting = ((CommandReceipt.SessionCreated) createReceipt.result()).sessionRef();
                retained = original(serving, waiting);
                turn = ((CommandReceipt.TurnAccepted) a
                    .command("dependencies-original-submit",
                            submit(waiting, key.businessKey(), now().plusSeconds(600), false))
                    .result())
                    .turnRef();
                InteractionRef interaction = awaitInteraction(turn);
                grants.add(interaction);
                var view = ObservationReader
                    .interaction(get(serving.uri(), "token-b", waiting.scope(), path(interaction)).body())
                    .interaction();
                awaitSql("SELECT count(*) FROM cf_durable_wait w JOIN cfa_durable_submission s USING(run_id) WHERE "
                        + "s.turn_id=? AND w.status='ACTIVE'", turn.turnId());
                var beforeClose = dependencies(serving, r1, "waiting-before-close", raw);
                assertWaiting(beforeClose);
                assertThat(beforeClose.source().policy().orElseThrow().admittedForNewSessions()).isTrue();
                var promoted = management(serving.uri(), "manage-token", "PUT", POLICY, "dependencies-close-r1",
                        update(1, r2, List.of(r2)));
                requireStatus(promoted, 200);
                ManagementCodec.readReceipt(promoted.body());
                raw.put("promote.receipt", promoted.body());
                var afterClose = dependencies(serving, r1, "waiting-closed", raw);
                assertWaiting(afterClose);
                assertClosedPolicy(afterClose);
                assertThat(afterClose.source().retention().materialRoots())
                    .isGreaterThanOrEqualTo(beforeClose.source().retention().materialRoots());
                assertThat(afterClose.source().retention().distinctContentObjects())
                    .isGreaterThanOrEqualTo(beforeClose.source().retention().distinctContentObjects());
                assertThat(CommandReceiptCodec.encode(a.command("dependencies-wait-create", originalCreate)).bytes())
                    .containsExactly(CommandReceiptCodec.encode(createReceipt).bytes());
                assertThat(original(serving, waiting).binding().bytes()).containsExactly(retained.binding().bytes());
                // Existing Java lifecycle only: WAIT is preserved, not cancelled or treated as retirement.
                serving.service().drain();
                assertThat(serving.service().readiness().state()).isEqualTo(ManagedAgentService.State.DRAINED);
                assertThat(serving.service().readiness().runningDomains()).isZero();
                byte[] stoppedFacts = sourceFacts();
                raw.put("waiting-source-before.json", stoppedFacts);
                var drained = dependencies(serving, r1, "waiting-drained", raw);
                assertWaiting(drained);
                assertLocal(drained, ReleaseDependencies.ServiceState.DRAINED, 1);
                assertSourceOracle(drained, r1);
                assertThat(
                        count("SELECT count(*) FROM cfa_durable_material_root WHERE scope_ref=? AND owner_"
                                + "kind='INTERACTION' AND owner_id=? AND digest=?", waiting.scope(),
                                interaction.interactionId(), view.preparedCallRef().substring(7)))
                    .isOne();
                var unknownRelease = dependencies(serving, "sha256:" + "0".repeat(64), "unknown-release", raw);
                assertEmptySource(unknownRelease);
                assertLocal(unknownRelease, ReleaseDependencies.ServiceState.DRAINED, 0);
                assertThat(unknownRelease.source().policy().orElseThrow().admittedForNewSessions()).isFalse();
                assertThat(sourceFacts()).containsExactly(stoppedFacts);
                requireError(management(serving.uri(), "manage-token", "PUT", POLICY, "dependencies-drained-update",
                                update(2, r2, List.of(r2))), 503, "SERVICE_UNAVAILABLE");
                assertThatThrownBy(() -> a.command("dependencies-drained-create", create(parent)))
                    .isInstanceOfSatisfying(SessionClientException.class, failure -> {
                        assertThat(failure.status()).isEqualTo(503);
                        assertThat(failure.reason()).isEqualTo(
                                SessionClientException.Reason.ERROR_REPLY);
                        var error = failure.errorDeclaration().orElseThrow().error();
                        assertThat(error.code()).isEqualTo("SERVICE_UNAVAILABLE");
                        assertThat(error.phase()).isEqualTo(ErrorInfo.Phase.ADMIT);
                        assertThat(error.admissionKnowledge()).isEqualTo(
                                ErrorInfo.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT);
                    });
                // DRAINED rejects POST before admission, but preserves authenticated original-key GET.
                var lookupBytes = a.creationCommand(parent, "dependencies-wait-create");
                var lookup = ObservationReader.commandLookup(lookupBytes);
                assertThat(lookup.status()).isEqualTo(CommandLookup.Status.FOUND);
                assertThat(lookup.scope()).isEqualTo(parent);
                assertThat(CommandReceiptCodec.encode(lookup.commandView().orElseThrow().receipt()).bytes())
                    .containsExactly(CommandReceiptCodec.encode(createReceipt).bytes());
                raw.put("waiting-original-create-lookup.json", lookupBytes.bytes());
                evidence.put("drainedCreateError", "SERVICE_UNAVAILABLE/ADMIT/NOT_ACCEPTED_THIS_ATTEMPT");
                byte[] afterReadAndRejectedWrites = sourceFacts();
                assertThat(afterReadAndRejectedWrites).containsExactly(stoppedFacts);
                raw.put("waiting-source-after.json", afterReadAndRejectedWrites);
                evidence.put("waitingSourceBeforeSha256", EvidenceDigests.sha256(stoppedFacts));
                evidence.put("waitingSourceAfterSha256", EvidenceDigests.sha256(afterReadAndRejectedWrites));
                requireStatus(management(serving.uri(), "manage-token", "GET",
                                "/v1/management/commands/dependencies-close-r1", null, null), 200);
                assertNoBusinessCancellation(turn);
                // Predeploy fresh handles and qualification while the original WAIT is safely DRAINED.
                // No replacement Application is bound or started here. Full runtime measurement must not
                // consume the original Effect's unchanged finite 30-second UNKNOWN recovery budget.
                replacement = registered(target, retainedFiles, endpoint1.uri(), endpoint2.uri());
                assertThat(replacement.assembly.runtime()).isNotSameAs(first.assembly.runtime());
                evidence.put("replacementHostPreparedBeforeUnknown", true);
                serving.service().start();
                assertThat(serving.service().readiness().ready()).isTrue();
                readOnly(a, idle, "dependencies-idle-old-r1-read");
                assertThat(endpoint1.requests).hasValue(4);
                assertThat(endpoint2.requests).hasValue(0);
                originalResponse = new Respond(interaction, B,
                        new RespondRequest(view.revision(), new Approve(view.preparedCallRef())), Optional.empty());
                responseReceipt = b.command("dependencies-original-response", originalResponse);
                faults.awaitUnavailableObservation();
                // Observe the actual persisted UNKNOWN, then separately the second active RECONCILE.
                awaitSql("SELECT count(*) FROM cf_durable_effect WHERE run_id::text=? AND effect_id::text=? AND "
                        + "status='UNKNOWN' AND unknown_since IS NOT NULL AND dispatch_attempts=1 AND reconcile_"
                        + "attempts=1", faults.runId(), faults.effectId());
                faults.awaitSecondQuery();
                assertThat(
                        count("SELECT count(*) FROM cf_durable_effect WHERE run_id::text=? AND effect_id::text=? AND "
                                + "status='RUNNING' AND running_operation='RECONCILE' AND unknown_since IS NOT NULL",
                                faults.runId(), faults.effectId()))
                    .isOne();
                try (var c = database.getConnection()) {
                    prepared = PreparedCall.read(PostgresSessionMaterials.read(c, serving.settings(),
                                    view.preparedCallRef(), PreparedCall.SCHEMA), view.preparedCallRef());
                }
                originalTarget = observer.queryRefund(prepared.operation(), resource, H).value().orElseThrow();
                preparedBytes = prepared.bytes();
                targetBytes = originalTarget.receipt().bytes();
                resultBytes = originalTarget.result().bytes();
                dispatchBytes = originalTarget.dispatch().bytes();
                try (var c = database.getConnection()) {
                    approvalBytes = PostgresSessionMaterials.read(c, serving.settings(),
                            originalTarget.receipt().approvalFactRef(), ApprovalFact.SCHEMA);
                }
                assertThat(originalTarget.receipt().preparedCallRef()).isEqualTo(prepared.digest());
                assertThat(originalTarget.dispatch().occurrenceRef().runRef().runId()).isEqualTo(faults.runId());
                assertThat(originalTarget.dispatch().occurrenceRef().effectId()).isEqualTo(faults.effectId());
                var inFlight = dependencies(serving, r1, "unknown-reconciling", raw);
                assertThat(inFlight.source().effects().unknownOutcome()).isOne();
                assertThat(inFlight.source().effects().reconciling()).isOne();
                assertSourceOracle(inFlight, r1);
                assertBusiness();
                assertThat(faults.refundUpdates).hasValue(1);
                assertThat(faults.successfulReconciliations).hasValue(0);

                assertThatThrownBy(serving.service()::drain)
                    .isExactlyInstanceOf(ManagedAgentService.LifecycleException.class)
                    .hasMessage("DRAIN_UNCONFIRMED");
                assertThat(serving.service().readiness().state()).isEqualTo(ManagedAgentService.State.FAILED);
                requireError(management(serving.uri(), "manage-token", "GET", dependenciesPath(r1), null, null), 503,
                        "SERVICE_UNAVAILABLE");
                assertThatThrownBy(serving.service()::start)
                    .isExactlyInstanceOf(ManagedAgentService.LifecycleException.class)
                    .hasMessage("START_NOT_ALLOWED");
                faults.awaitStopInterrupt();
                assertThat(faults.ignoredInterrupts.get()).isPositive();
                assertThat(faults.successfulReconciliations).hasValue(0);
                assertThat(
                        count("SELECT count(*) FROM cf_durable_effect WHERE run_id::text=? AND effect_id::text=? AND "
                                + "unknown_since IS NOT NULL AND dispatch_attempts=1", faults.runId(), faults.effectId()))
                    .isOne();
                faults.releaseHeldObservation();
                // A second drain observes the actual worker generation exit; no test state flag substitutes for it.
                serving.service().drain();
                assertThat(serving.service().readiness().state()).isEqualTo(ManagedAgentService.State.DRAINED);
                assertThat(serving.service().readiness().runningDomains()).isZero();
                assertThat(faults.unavailableReconciliations).hasValue(2);
                var stoppedUnknown = dependencies(serving, r1, "unknown-drained", raw);
                assertThat(stoppedUnknown.source().effects().unknownOutcome()).isOne();
                assertSourceOracle(stoppedUnknown, r1);
                stoppedFacts = sourceFacts();
                dependencies(serving, r1, "unknown-read-again", raw);
                assertThat(sourceFacts()).containsExactly(stoppedFacts);
                assertNoBusinessCancellation(turn);
                assertThat(observer
                    .queryRefund(prepared.operation(), resource, H)
                    .value()
                    .orElseThrow()
                    .receipt()
                    .bytes())
                    .containsExactly(targetBytes);
            } finally {
                faults.releaseHeldObservation();
            }
            // Bind/start the predeployed fresh Host/runtime in a new actual Application only after
            // the old workers exited. Original stored R2 still wins over the old bootstrap default R1.
            faults.allowReconciliation();
            assertThat(replacement.assembly.runtime()).isNotSameAs(first.assembly.runtime());
            try (var serving = serve(replacement, r1, originalProfile, true)) {
                var a = serving.client("token-a", A);
                var b = serving.client("token-b", B);
                awaitSql("SELECT count(*) FROM cfa_durable_submission WHERE turn_id=? AND state='TERMINAL'",
                        turn.turnId());
                awaitSql("SELECT count(*) FROM cf_durable_effect WHERE run_id::text=? AND effect_id::text=? AND "
                        + "status='COMPLETED' AND unknown_since IS NULL AND dispatch_attempts=1 AND reconcile_"
                        + "attempts=3", faults.runId(), faults.effectId());
                assertThat(faults.refundUpdates).hasValue(1);
                assertThat(faults.lostAcks).hasValue(1);
                assertThat(faults.successfulReconciliations).hasValue(1);
                assertThat(CommandReceiptCodec.encode(a.command("dependencies-wait-create", originalCreate)).bytes())
                    .containsExactly(CommandReceiptCodec.encode(createReceipt).bytes());
                assertThat(CommandReceiptCodec
                    .encode(b.command("dependencies-original-response", originalResponse))
                    .bytes())
                    .containsExactly(CommandReceiptCodec.encode(responseReceipt).bytes());
                var recovered = original(serving, waiting);
                assertThat(recovered.binding().bytes()).containsExactly(retained.binding().bytes());
                assertThat(recovered.registration().bytes()).containsExactly(retained.registration().bytes());
                assertThat(recovered.requirement().bytes()).containsExactly(retained.requirement().bytes());
                try (var c = database.getConnection()) {
                    assertThat(PostgresSessionMaterials.read(c, serving.settings(), prepared.digest(),
                            PreparedCall.SCHEMA))
                        .containsExactly(preparedBytes);
                    assertThat(PostgresSessionMaterials.read(c, serving.settings(),
                            originalTarget.receipt().approvalFactRef(), ApprovalFact.SCHEMA))
                        .containsExactly(approvalBytes);
                }
                var confirmed = observer.queryRefund(prepared.operation(), resource, H).value().orElseThrow();
                assertThat(confirmed.receipt().bytes()).containsExactly(targetBytes);
                assertThat(confirmed.result().bytes()).containsExactly(resultBytes);
                assertThat(confirmed.dispatch().bytes()).containsExactly(dispatchBytes);
                assertRecoveredToolOutput(a, turn, confirmed.receipt().digest());
                assertThat(endpoint1.requests).hasValue(5);
                assertThat(endpoint2.requests).hasValue(0);
                assertThat(replacement.first.readExecutions()).isZero();
                assertThat(replacement.second.readExecutions()).isZero();
                String parent = JSON.readTree(a.creationScope().bytes()).path("scope").asString();
                var r2Session =
                        ((CommandReceipt.SessionCreated) a.command("dependencies-new-r2", create(parent)).result())
                    .sessionRef();
                assertThat(original(serving, r2Session).binding().releaseRef()).isEqualTo(r2);
                readOnly(a, r2Session, "dependencies-r2-read");
                assertThat(endpoint2.requests).hasValue(2);
                serving.service().drain();
                var complete = dependencies(serving, r1, "recovered-drained", raw);
                assertClosedPolicy(complete);
                assertThat(complete.source().sessions().open()).isEqualTo(2);
                assertThat(complete.source().runs().nonTerminal()).isZero();
                assertThat(complete.source().runs().terminal()).isEqualTo(2);
                assertThat(complete.source().activeWaits()).isZero();
                assertThat(complete.source().effects().unknownOutcome()).isZero();
                assertThat(complete.source().retention().materialRoots()).isPositive();
                assertSourceOracle(complete, r1);
                var r2View = dependencies(serving, r2, "r2-drained", raw);
                assertThat(r2View.source().sessions().open()).isOne();
                assertSourceOracle(r2View, r2);
                assertThat(count("SELECT count(*) FROM cfa_release_admission_policy_fact WHERE origin='COMMAND'")).isOne();
                assertBusiness();
                evidence.put("r1HttpRequests", endpoint1.requests.get());
                evidence.put("r2HttpRequests", endpoint2.requests.get());
                evidence.put("oldR1OpenSessionsAfterCompletion", complete.source().sessions().open());
                evidence.put("retainedSourceRootsAfterCompletion", complete.source().retention().materialRoots());
                evidence.put("originalRunId", faults.runId());
                evidence.put("originalToolEffectId", faults.effectId());
                evidence.put("originalReceiptRef", confirmed.receipt().digest());
                evidence.put("realRefundMutations", faults.refundUpdates.get());
                evidence.put("lostCommitAcknowledgements", faults.lostAcks.get());
                evidence.put("unavailableOriginalReconciliations", faults.unavailableReconciliations.get());
                evidence.put("successfulOriginalReconciliations", faults.successfulReconciliations.get());
                evidence.put("workerStopInterruptsObservedWhileStillHeld", faults.ignoredInterrupts.get());
                evidence.put("freshReplacementRuntime", true);
                evidence.put("coverage", "SOURCE_DATABASE_ONLY");
                evidence.put("qualification", "INTEGRATION_TEST_ONLY_NOT_PRODUCTION_QUALIFICATION");
                raw.put("original-target-receipt.json", targetBytes);
                raw.put("original-prepared.json", preparedBytes);
                raw.put("original-approval.json", approvalBytes);
                assertThat(endpoint1.failures).isEmpty();
                assertThat(endpoint2.failures).isEmpty();
            }
        }
        retainEvidence(raw, evidence);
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
            .stopPolicy(ProcessStopPolicy.boundedDrain(Duration.ofSeconds(2), "managed-release-dependencies-test"))
            .worker(
                    new DurableProcessEngineConfig.Worker(true, null, Duration.ofSeconds(3), Duration.ofMillis(20),
                            Duration.ofMillis(100), 10000, 32, 1, 1, 1));
    }

    private static Serving serve(ManagedV3RegisteredFixture registered, String defaultRelease, EffectiveProfile profile,
            boolean online) throws Exception {
        var runtime = registered.assembly.runtime();
        var catalog = registered.assembly.catalog();
        var settings = sessionSettings(registered, defaultRelease, profile);
        var domain = ManagedDomain.of(DomainKey.of(SOURCE.tenantId(), SOURCE.applicationId()), DOMAIN, database,
                INBOX_KEY, catalog, registered.publication1.applicationArtifactDigest(), applicationSettings(), settings,
                ManagedReleaseDependenciesConformanceTest::configureApplication, runtime);
        if (online) {
            domain = domain.withReleaseAdmissionPolicy(Set.of(registered.publication1.manifest().digest(),
                    registered.publication2.manifest().digest()));
        }
        var service = ManagedAgentService.assemble(List.of(domain), 1);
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
                        case "manage-no-read" -> Optional.of(
                                new ManagementPrincipal(SOURCE.tenantId(), SOURCE.applicationId(), MANAGER,
                                        EnumSet.of(ManagementPrincipal.Permission.UPDATE_PUBLICATION_POLICY)));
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
        assertThat(value.path("schema").asString()).isEqualTo("compileflow-agent.management-error/v1");
        assertThat(value.path("error").path("code").asString()).isEqualTo(code);
    }

    private static PostgresRefundAuthority target(DataSource broker) {
        return new PostgresRefundAuthority(broker, TARGET, ACCOUNT, SOURCE.authorityId(),
                new PostgresRefundAuthority.TargetAccess("orders", "refund-slot", "credentials", "refund-logical",
                        "refund-target"), TARGET_PROTECTION, 10, databases.binding());
    }

    private static ManagedV3RegisteredFixture registered(PostgresRefundAuthority target, Path files, URI first,
            URI second) throws Exception {
        return new ManagedV3RegisteredFixture(databases.targetBroker(), target, SOURCE, TARGET, ACCOUNT, H, files, first,
                second, true, UnaryOperator.identity(),
                ManagedReleaseDependenciesConformanceTest.class.getName());
    }

    private static String dependenciesPath(String release) {
        return "/v1/management/releases/" + release + "/dependencies";
    }

    private static ReleaseDependencies dependencies(Serving serving, String release, String name,
            Map<String, byte[]> raw) throws Exception {
        var response = management(serving.uri(), "manage-token", "GET", dependenciesPath(release), null, null);
        requireStatus(response, 200);
        var value = ManagementCodec.readDependencies(response.body());
        assertThat(value.releaseRef()).isEqualTo(release);
        assertThat(value.domainRef()).isEqualTo(DOMAIN);
        assertThat(value.coverage()).isEqualTo(ReleaseDependencies.Coverage.SOURCE_DATABASE_ONLY);
        assertThat(value.local().qualification()).isEqualTo(ReleaseDependencies.Qualification.NOT_EVALUATED);
        assertThat(ManagementCodec.dependencies(value).bytes()).containsExactly(response.body());
        raw.put(name + ".json", response.body());
        return value;
    }

    private static void assertEmptySource(ReleaseDependencies value) {
        var source = value.source();
        assertThat(source.sessions()).isEqualTo(new ReleaseDependencies.Sessions(0, 0, 0, 0, 0));
        assertThat(source.turns()).isEqualTo(new ReleaseDependencies.Turns(0, 0, 0));
        assertThat(source.runs()).isEqualTo(new ReleaseDependencies.Runs(0, 0, 0));
        assertThat(source.activeWaits()).isZero();
        assertThat(source.effects()).isEqualTo(new ReleaseDependencies.Effects(0, 0, 0, 0, 0));
        assertThat(source.interactions()).isEqualTo(new ReleaseDependencies.Interactions(0, 0, 0));
        assertThat(source.commands()).isEqualTo(new ReleaseDependencies.Commands(0, 0, 0));
        assertThat(source.projection()).isEqualTo(new ReleaseDependencies.Projection(0, 0, 0, 0, 0));
        assertThat(source.retention()).isEqualTo(new ReleaseDependencies.Retention(0, 0));
    }

    private static void assertLocal(ReleaseDependencies value, ReleaseDependencies.ServiceState state,
            long registrations) {
        assertThat(value.local().serviceState()).isEqualTo(state);
        assertThat(value.local().routingMode()).isEqualTo(ReleaseDependencies.RoutingMode.REGISTERED);
        assertThat(value.local().registeredRequirementCount()).isEqualTo(registrations);
        assertThat(value.local().qualification()).isEqualTo(ReleaseDependencies.Qualification.NOT_EVALUATED);
    }

    private static void assertWaiting(ReleaseDependencies value) {
        assertThat(value.source().sessions().total()).isEqualTo(2);
        assertThat(value.source().sessions().open()).isEqualTo(2);
        assertThat(value.source().turns()).isEqualTo(new ReleaseDependencies.Turns(0, 1, 0));
        assertThat(value.source().runs()).isEqualTo(new ReleaseDependencies.Runs(1, 0, 0));
        assertThat(value.source().activeWaits()).isOne();
        assertThat(value.source().interactions().open()).isOne();
        assertThat(value.source().effects().unknownOutcome()).isZero();
        assertThat(value.source().retention().materialRoots()).isPositive();
    }

    private static void assertClosedPolicy(ReleaseDependencies value) {
        var policy = value.source().policy().orElseThrow();
        assertThat(policy.revision()).isEqualTo(2);
        assertThat(policy.admittedForNewSessions()).isFalse();
        assertThat(policy.defaultForNewSessions()).isFalse();
    }

    private static void assertNoBusinessCancellation(TurnRef turn) throws Exception {
        assertThat(
                count("SELECT count(*) FROM cf_durable_run r JOIN cfa_durable_submission s USING(run_id) WHERE s."
                        + "turn_id=? AND (r.termination_kind IS NOT NULL OR r.termination_requested_at IS NOT NULL)",
                        turn.turnId()))
            .isZero();
    }

    /**
     * Direct native rows, including all original Runs; intentionally no worker selector/public Operation join.
     */
    private static void assertSourceOracle(ReleaseDependencies value, String release) throws Exception {
        String r = release.substring(7);
        var source = value.source();
        String sessions = " FROM cfa_durable_session_head h WHERE h.scope_id=? AND h.release_ref=?";
        assertThat(source.sessions().total()).isEqualTo(count("SELECT count(*)" + sessions, DOMAIN, r));
        assertThat(source.sessions().open())
            .isEqualTo(count("SELECT count(*)" + sessions + " AND h.lifecycle='OPEN'", DOMAIN, r));
        String runs =
                " FROM cf_durable_run n JOIN cfa_durable_admission a USING(run_id) JOIN cfa_durable_"
                + "session_head h ON h.scope_id=a.scope_id AND h.session_id=a.session_id WHERE h.scope_id=? "
                + "AND h.release_ref=?";
        assertThat(source.runs().nonTerminal())
            .isEqualTo(count("SELECT count(*)" + runs + " AND n.status IN('RUNNABLE','RUNNING','WAITING')", DOMAIN, r));
        assertThat(source.runs().terminal())
            .isEqualTo(
                    count("SELECT count(*)" + runs + " AND n.status IN('SUCCEEDED','FAILED','CANCELLED')", DOMAIN, r));
        assertThat(source.runs().untagged())
            .isEqualTo(count("SELECT count(*)" + runs + " AND n.execution_requirement_ref IS NULL", DOMAIN, r));
        String effects =
                " FROM cf_durable_effect e JOIN cfa_durable_admission a USING(run_id) JOIN cfa_durable_"
                + "session_head h ON h.scope_id=a.scope_id AND h.session_id=a.session_id WHERE h.scope_id=? "
                + "AND h.release_ref=?";
        assertThat(source.effects().pending())
            .isEqualTo(count("SELECT count(*)" + effects + " AND e.status='PENDING'", DOMAIN, r));
        assertThat(source.effects().running())
            .isEqualTo(count("SELECT count(*)" + effects + " AND e.status='RUNNING'", DOMAIN, r));
        assertThat(source.effects().unknownOutcome())
            .isEqualTo(count("SELECT count(*)" + effects + " AND e.unknown_since IS NOT NULL", DOMAIN, r));
        assertThat(source.effects().reconciling())
            .isEqualTo(
                    count("SELECT count(*)" + effects + " AND e.status='RUNNING' AND e.running_operation='RECONCILE'",
                            DOMAIN, r));
        assertThat(source.effects().reviewRequired())
            .isEqualTo(count("SELECT count(*)" + effects + " AND e.review_required_at IS NOT NULL", DOMAIN, r));
        String waits =
                " FROM cf_durable_wait w JOIN cfa_durable_admission a USING(run_id) JOIN cfa_durable_"
                + "session_head h ON h.scope_id=a.scope_id AND h.session_id=a.session_id WHERE h.scope_id=? "
                + "AND h.release_ref=? AND w.status='ACTIVE'";
        assertThat(source.activeWaits()).isEqualTo(count("SELECT count(*)" + waits, DOMAIN, r));
        // Retention can advance during a live projection; compare exact original owner roots only after drain.
        if (value.local().serviceState() == ReleaseDependencies.ServiceState.DRAINED) {
            String roots =
                    """
                    WITH selected AS (SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND release_ref=?),
                    owners AS (
                      SELECT command_scope_ref scope_ref,'SESSION' owner_kind,session_id owner_id FROM selected
                      UNION SELECT h.command_scope_ref,'TURN',t.turn_id FROM selected h
                        JOIN cfa_durable_submission t USING(scope_id,session_id)
                      UNION SELECT c.scope_ref,'COMMAND',c.command_id FROM selected h JOIN cfa_durable_command c
                        ON c.scope_id=h.scope_id AND (c.owner_session_id=h.session_id OR c.created_session_id=h.session_id)
                      UNION SELECT h.command_scope_ref,'INTERACTION',i.interaction_id FROM selected h
                        JOIN cfa_durable_inbox i USING(scope_id,session_id) WHERE i.interaction_id IS NOT NULL)
                    SELECT count(*),count(DISTINCT (r.tenant,r.digest)) FROM cfa_durable_material_root r
                      JOIN owners o USING(scope_ref,owner_kind,owner_id)
                    """;
            try (var c = database.getConnection();
                    var s = c.prepareStatement(roots)) {
                bind(s, DOMAIN, r);
                try (var result = s.executeQuery()) {
                    assertThat(result.next()).isTrue();
                    assertThat(source.retention().materialRoots()).isEqualTo(result.getLong(1));
                    assertThat(source.retention().distinctContentObjects()).isEqualTo(result.getLong(2));
                    assertThat(result.next()).isFalse();
                }
            }
        }
    }

    /**
     * Called only with workers actually DRAINED; counts/bytes are not asserted stable during normal projection.
     */
    private static byte[] sourceFacts() throws Exception {
        var tables = List.of("cfa_durable_session_head", "cfa_durable_submission", "cfa_durable_admission",
                "cfa_durable_command", "cfa_durable_inbox", "cfa_durable_receipt", "cfa_durable_content",
                "cfa_durable_material_root", "cfa_release_admission_policy_head", "cfa_release_admission_policy_fact",
                "cf_durable_run", "cf_durable_effect", "cf_durable_wait", "cf_durable_outbox");
        var fields = new ArrayList<String>();
        for (String table : tables) {
            fields.add(
                    "'" + table
                    + "',(SELECT COALESCE(jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)::text),'[]'::jsonb) FROM " + table
                    + " t)");
        }
        try (var c = database.getConnection();
                var s = c.createStatement()) {
            s.setQueryTimeout(10);
            try (var result = s.executeQuery("SELECT jsonb_build_object(" + String.join(",", fields) + ")::text")) {
                assertThat(result.next()).isTrue();
                return result.getString(1).getBytes(StandardCharsets.UTF_8);
            }
        }
    }

    private static void retainEvidence(Map<String, byte[]> bytes, Map<String, Object> oracle) throws Exception {
        String directory = System.getenv("LONGO_MANAGED_TEST_EVIDENCE");
        if (directory == null) {
            return;
        }
        Path destination = Files.createDirectories(Path.of(directory));
        Files.write(destination.resolve("release-dependencies-oracle.json"), JSON.writeValueAsBytes(oracle),
                StandardOpenOption.CREATE_NEW);
        for (var entry : bytes.entrySet()) {
            Files.write(destination.resolve("release-dependencies-" + entry.getKey()), entry.getValue(),
                    StandardOpenOption.CREATE_NEW);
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
        final CountDownLatch secondQueryEntered = new CountDownLatch(1);
        final CountDownLatch stopInterruptObserved = new CountDownLatch(1);

        void awaitStopInterrupt() throws InterruptedException {
            assertThat(stopInterruptObserved.await(5, TimeUnit.SECONDS))
                .as("Actual stop interrupted the still-owned worker")
                .isTrue();
        }

        final AtomicInteger ignoredInterrupts = new AtomicInteger();
        final AtomicBoolean failHeldObservation = new AtomicBoolean(true);

        void releaseHeldObservation() {
            reconciliationAllowed.countDown();
        }

        void awaitSecondQuery() throws InterruptedException {
            assertThat(secondQueryEntered.await(45, TimeUnit.SECONDS))
                .as("Actual second original reconciliation entered")
                .isTrue();
        }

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
                                secondQueryEntered.countDown();
                                long limit = System.nanoTime() + Duration.ofSeconds(45).toNanos();
                                // Test-only uninterruptible transport: ordinary Java interruption does not prove
                                // a target I/O handler exited. The real CF worker must remain owned until it does.
                                while (reconciliationAllowed.getCount() != 0) {
                                    long remaining = limit - System.nanoTime();
                                    if (remaining <= 0) {
                                        throw new SQLException("test reconciliation gate timed out");
                                    }
                                    try {
                                        reconciliationAllowed.await(remaining, TimeUnit.NANOSECONDS);
                                    } catch (InterruptedException expectedStopSignal) {
                                        ignoredInterrupts.incrementAndGet();
                                        stopInterruptObserved.countDown();
                                    }
                                }
                                if (failHeldObservation.compareAndSet(true, false)) {
                                    unavailableReconciliations.incrementAndGet();
                                    throw new SQLException("injected held original observation unavailable");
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
