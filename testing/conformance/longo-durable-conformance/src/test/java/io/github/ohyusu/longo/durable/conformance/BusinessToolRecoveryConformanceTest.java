package io.github.ohyusu.longo.durable.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHost;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.DurableAgentPublication;
import io.github.ohyusu.longo.durable.DurableAgentRecovery.ToolResultResolution;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.business.BusinessOperation;
import io.github.ohyusu.longo.durable.business.BusinessToolBindings;
import io.github.ohyusu.longo.durable.business.PostgresBusinessReceipts;
import io.github.ohyusu.longo.durable.evidence.DurableEvidenceStore;
import io.github.ohyusu.longo.durable.evidence.PostgresDurableEvidenceStore;
import io.github.ohyusu.longo.durable.protocol.DurableAgentResult;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.work.ActiveEffect;
import com.alibaba.compileflow.durable.api.work.ActiveWorkQuery;
import com.alibaba.compileflow.durable.api.audit.AuditPrincipal;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.run.ProcessRunStatus;
import com.alibaba.compileflow.durable.api.run.ProcessStopPolicy;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Real target SQL, native Effect review, reconstructed Host and public Tool recovery capability. */
@EnabledIfEnvironmentVariable(named = "LONGO_DURABLE_TEST_URL", matches = ".+")
class BusinessToolRecoveryConformanceTest {
    private static final String INPUT = "{\"shop\":42,\"amount\":10}";
    private static final String RESULT = "campaign:created:42";
    private static DataSource database;

    @BeforeAll
    static void schema() throws Exception {
        database = DurablePostgresFixture.fromEnvironment();
        DurablePostgresFixture.migrate(database);
        Flyway.configure().dataSource(database).table("cfa_business_schema_history")
                .baselineOnMigrate(true).baselineVersion("0")
                .locations("classpath:db/longo-business/postgres").load().migrate();
        try (var connection = database.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS recovery_test_campaign(scope text PRIMARY KEY, amount integer)");
        }
    }

    @ParameterizedTest
    @EnumSource(ProcessRuntimeMode.class)
    void publicRecoveryAfterRestartAndRevocationUsesOriginalResultWithoutRedispatch(ProcessRuntimeMode mode)
            throws Exception {
        Fixture fixture = new Fixture(mode);
        RunId run;
        try (var first = fixture.host(fixture.model(true))) {
            run = fixture.start(first);
            fixture.awaitReview(first, run);
        }
        fixture.authorized.set(false);
        var replacementModel = fixture.model(false);
        try (var reopened = fixture.host(replacementModel)) {
            ActiveEffect effect = fixture.activeTool(reopened, run);
            ToolInvocation original = reopened.recovery().toolInvocation(run, effect.effectId());
            assertThat(original).isEqualTo(fixture.dispatched.get());
            assertThat(Instant.now()).isAfter(fixture.invocationDeadline.get());
            ToolResult proof = fixture.receipts().query(fixture.operation(original)).result().orElseThrow();

            ToolInvocation altered = new ToolInvocation(original.runId(), original.turnId(), original.callId(),
                    original.toolName(), ToolInput.json("{\"shop\":43,\"amount\":10}"), original.context());
            assertThatThrownBy(() -> reopened.recovery().confirmToolResult(
                    resolution(altered, effect, proof, effect.reviewRevision())))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(fixture.observations(run, "tool")).isZero();
            assertThatThrownBy(() -> resolution(original, effect,
                    ToolResult.unknown("unknown", "No verified result"), effect.reviewRevision()))
                    .isInstanceOf(IllegalArgumentException.class);

            // Valid original evidence can survive a stale control decision; it cannot authorize a new write.
            assertThatThrownBy(() -> reopened.recovery().confirmToolResult(
                    resolution(original, effect, proof, effect.reviewRevision() + 1)))
                    .isInstanceOf(RuntimeException.class);
            assertThat(fixture.observations(run, "tool")).isOne();
            assertThat(reopened.operator().getRun(new ProcessRunId(run.value())).orElseThrow().status().isTerminal())
                    .isFalse();

            ToolResultResolution command = resolution(original, effect, proof, effect.reviewRevision());
            reopened.recovery().confirmToolResult(command);
            reopened.recovery().confirmToolResult(command);
            assertThatThrownBy(() -> reopened.recovery().confirmToolResult(
                    resolution(original, effect, ToolResult.success("another-campaign"), effect.reviewRevision())))
                    .isInstanceOf(IllegalStateException.class);
            reopened.start();
            DurableAgentFaultFixture.await(
                    () -> !(reopened.agents().result(run) instanceof DurableAgentResult.NotCompleted),
                    "public recovery final result");
            assertThat(reopened.agents().result(run)).isInstanceOfSatisfying(DurableAgentResult.Completed.class,
                    complete -> {
                        assertThat(complete.result().termination()).isEqualTo(RunTermination.COMPLETED);
                        assertThat(complete.result().text()).isEqualTo(RESULT);
                    });
            assertThat(replacementModel.requests()).isEmpty();
        }
        fixture.assertOneBusinessMutation();
        assertThat(fixture.observations(run, "tool:request")).isOne();
        assertThat(fixture.observations(run, "tool")).isOne();
        assertThat(fixture.observations(run, "tool:result")).isOne();
    }

    @ParameterizedTest
    @EnumSource(ProcessRuntimeMode.class)
    void cancelledRunAcceptsLateBusinessFactWithoutNewSelectionOrRunRevival(ProcessRuntimeMode mode) throws Exception {
        Fixture fixture = new Fixture(mode);
        RunId run;
        try (var first = fixture.host(fixture.model(true))) {
            run = fixture.start(first);
            fixture.awaitReview(first, run);
            first.agents().cancel(run);
            DurableAgentFaultFixture.await(
                    () -> first.operator().getRun(new ProcessRunId(run.value())).orElseThrow().status()
                            == ProcessRunStatus.CANCELLED, "bounded cancellation with unresolved original effect");
        }
        fixture.authorized.set(false);
        var replacementModel = fixture.model(false);
        try (var reopened = fixture.host(replacementModel)) {
            var before = reopened.operator().getRun(new ProcessRunId(run.value())).orElseThrow();
            assertThat(before.activeWork().isEmpty()).isFalse();
            ActiveEffect effect = fixture.activeTool(reopened, run);
            ToolInvocation original = reopened.recovery().toolInvocation(run, effect.effectId());
            ToolResult proof = fixture.receipts().query(fixture.operation(original)).result().orElseThrow();
            var command = resolution(original, effect, proof, effect.reviewRevision());
            var settled = reopened.recovery().confirmToolResult(command);
            assertThat(settled.status()).isEqualTo(ProcessRunStatus.CANCELLED);
            assertThat(settled.completedAt()).isEqualTo(before.completedAt());
            assertThat(settled.termination()).isEqualTo(before.termination());
            assertThat(settled.activeWork().isEmpty()).isTrue();
            reopened.recovery().confirmToolResult(command);
            assertThat(fixture.observations(run, "tool")).isOne();
            assertThat(fixture.observations(run, "tool:result")).isZero();
            reopened.start();
            assertThat(reopened.agents().result(run)).isInstanceOf(DurableAgentResult.Cancelled.class);
            assertThat(replacementModel.requests()).isEmpty();
        }
        fixture.assertOneBusinessMutation();
    }

    @ParameterizedTest
    @EnumSource(ProcessRuntimeMode.class)
    void stopCommittedWhileOriginalObservationIsSavedPreventsNewSelection(ProcessRuntimeMode mode) throws Exception {
        Fixture fixture = new Fixture(mode);
        var observed = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        DurableEvidenceStore originalStore = new PostgresDurableEvidenceStore(database, fixture.scope, 5);
        DurableEvidenceStore blockedObservation = new DurableEvidenceStore() {
            @Override public void put(String digest, byte[] content) { originalStore.put(digest, content); }
            @Override public byte[] get(String digest) { return originalStore.get(digest); }
            @Override public Optional<String> receipt(String runId, String effectId, String operation, String requestDigest) {
                return originalStore.receipt(runId, effectId, operation, requestDigest);
            }
            @Override public void confirm(String runId, String effectId, String operation,
                    String requestDigest, String resultDigest) {
                originalStore.confirm(runId, effectId, operation, requestDigest, resultDigest);
                if (!operation.equals("tool")) return;
                observed.countDown();
                try {
                    if (!release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                        throw new IllegalStateException("Test did not release the committed observation");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }
        };
        try (var first = fixture.host(fixture.model(true))) {
            RunId run = fixture.start(first);
            fixture.awaitReview(first, run);
            fixture.authorized.set(false);
            var replacementModel = fixture.model(false);
            try (var recovery = fixture.host(replacementModel, blockedObservation)) {
                ActiveEffect effect = fixture.activeTool(recovery, run);
                ToolInvocation invocation = recovery.recovery().toolInvocation(run, effect.effectId());
                ToolResult proof = fixture.receipts().query(fixture.operation(invocation)).result().orElseThrow();
                var pending = java.util.concurrent.CompletableFuture.supplyAsync(
                        () -> recovery.recovery().confirmToolResult(resolution(invocation, effect, proof, effect.reviewRevision())));
                try {
                    assertThat(observed.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                    first.agents().cancel(run);
                    DurableAgentFaultFixture.await(
                            () -> first.operator().getRun(new ProcessRunId(run.value())).orElseThrow().status()
                                    == ProcessRunStatus.CANCELLED, "stop wins while result observation is pending");
                    var cancelled = first.operator().getRun(new ProcessRunId(run.value())).orElseThrow();
                    release.countDown();
                    // Cancellation advanced the native review fence while this decision was in flight.
                    assertThatThrownBy(() -> pending.get(10, java.util.concurrent.TimeUnit.SECONDS))
                            .hasRootCauseInstanceOf(com.alibaba.compileflow.durable.api.error.DurableProcessException.class)
                            .hasRootCauseMessage("Effect review revision changed");
                    assertThat(fixture.observations(run, "tool")).isOne();
                    assertThat(fixture.observations(run, "tool:result")).isZero();
                    ActiveEffect current = fixture.activeTool(recovery, run);
                    assertThat(current.reviewRevision()).isGreaterThan(effect.reviewRevision());
                    var settled = recovery.recovery().confirmToolResult(
                            resolution(invocation, current, proof, current.reviewRevision()));
                    assertThat(settled.status()).isEqualTo(ProcessRunStatus.CANCELLED);
                    assertThat(settled.completedAt()).isEqualTo(cancelled.completedAt());
                    assertThat(settled.termination()).isEqualTo(cancelled.termination());
                    assertThat(settled.activeWork().isEmpty()).isTrue();
                    assertThat(fixture.observations(run, "tool")).isOne();
                    assertThat(fixture.observations(run, "tool:result")).isZero();
                    assertThat(replacementModel.requests()).isEmpty();
                } finally {
                    release.countDown();
                }
            }
        }
        fixture.assertOneBusinessMutation();
    }

    @ParameterizedTest
    @EnumSource(ProcessRuntimeMode.class)
    void revokedRecoveryAuthorityPreservesCommittedFactsAndRetriesOriginalResult(ProcessRuntimeMode mode)
            throws Exception {
        Fixture fixture = new Fixture(mode);
        RunId run;
        try (var first = fixture.host(fixture.model(true))) {
            run = fixture.start(first);
            fixture.awaitReview(first, run);
        }
        fixture.authorized.set(false);
        var replacementModel = fixture.model(false);
        var authority = new RecoveryAuthority();
        DurableEvidenceStore evidence = new PostgresDurableEvidenceStore(database, fixture.scope, 5);
        try (var reopened = fixture.host(replacementModel, authority.evidence(evidence),
                authority.nativeStore(new PostgresDurableStore(database)))) {
            ActiveEffect effect = fixture.activeTool(reopened, run);
            ToolInvocation original = reopened.recovery().toolInvocation(run, effect.effectId());
            ToolResult proof = fixture.receipts().query(fixture.operation(original)).result().orElseThrow();
            var command = resolution(original, effect, proof, effect.reviewRevision());
            NativeRecoveryState pending = fixture.nativeState(run, effect.effectId());
            assertThat(pending.status()).isEqualTo("UNKNOWN");
            assertThat(pending.reviewRevision()).isEqualTo(effect.reviewRevision());
            assertThat(pending.resolvedReviewRevision()).isNull();
            assertThat(fixture.observations(run, "tool")).isZero();
            assertThat(fixture.observations(run, "tool:result")).isZero();

            assertThatThrownBy(() -> reopened.recovery().confirmToolResult(command, authority::requireCurrent))
                    .isInstanceOf(SecurityException.class);
            assertThat(authority.evidenceWrites).hasValue(0);
            assertThat(authority.nativeResolutions).hasValue(0);
            assertThat(fixture.nativeState(run, effect.effectId())).isEqualTo(pending);

            authority.grantUntil(RecoveryCut.OBSERVATION);
            assertThatThrownBy(() -> reopened.recovery().confirmToolResult(command, authority::requireCurrent))
                    .isInstanceOf(SecurityException.class);
            ReceiptIdentity observation = fixture.receipt(run, effect.effectId(), "tool");
            assertThat(fixture.observations(run, "tool")).isOne();
            assertThat(fixture.observations(run, "tool:result")).isZero();
            assertThat(authority.allowed).isFalse();
            assertThat(authority.nativeResolutions).hasValue(0);
            assertThat(fixture.nativeState(run, effect.effectId())).isEqualTo(pending);

            authority.grantUntil(RecoveryCut.SELECTION);
            assertThatThrownBy(() -> reopened.recovery().confirmToolResult(command, authority::requireCurrent))
                    .isInstanceOf(SecurityException.class);
            ReceiptIdentity selection = fixture.receipt(run, effect.effectId(), "tool:result");
            assertThat(fixture.receipt(run, effect.effectId(), "tool")).isEqualTo(observation);
            assertThat(fixture.observations(run, "tool:result")).isOne();
            assertThat(authority.allowed).isFalse();
            assertThat(authority.nativeResolutions).hasValue(0);
            assertThat(fixture.nativeState(run, effect.effectId())).isEqualTo(pending);
            int writesAfterSelection = authority.evidenceWrites.get();

            // Revoke only after the real native transaction has returned from its committed resolution.
            authority.grantUntil(RecoveryCut.NATIVE_RESOLUTION);
            assertThatThrownBy(() -> reopened.recovery().confirmToolResult(command, authority::requireCurrent))
                    .isInstanceOf(SecurityException.class);
            NativeRecoveryState committed = fixture.nativeState(run, effect.effectId());
            assertThat(committed.status()).isEqualTo("COMPLETED");
            assertThat(committed.reviewRevision()).isEqualTo(effect.reviewRevision());
            assertThat(committed.resolvedReviewRevision()).isEqualTo(effect.reviewRevision());
            assertThat(committed.resolutionDecision()).isEqualTo("CONFIRM_SUCCEEDED");
            assertThat(committed.resultEnvelope()).isNotBlank();
            assertThat(committed.completedAt()).isNotNull();
            assertThat(fixture.resolutionEvents(run)).isOne();
            assertThat(authority.allowed).isFalse();
            assertThat(authority.nativeResolutions).hasValue(1);
            assertThat(authority.evidenceWrites).hasValue(writesAfterSelection);

            authority.grantUntil(null);
            assertThatThrownBy(() -> reopened.recovery().confirmToolResult(
                    resolution(original, effect, ToolResult.success("another-campaign"), effect.reviewRevision()),
                    authority::requireCurrent)).isInstanceOf(IllegalStateException.class);
            assertThat(authority.nativeResolutions).hasValue(1);
            assertThat(authority.evidenceWrites).hasValue(writesAfterSelection);
            assertThat(fixture.receipt(run, effect.effectId(), "tool")).isEqualTo(observation);
            assertThat(fixture.receipt(run, effect.effectId(), "tool:result")).isEqualTo(selection);
            assertThat(fixture.nativeState(run, effect.effectId())).isEqualTo(committed);

            reopened.recovery().confirmToolResult(command, authority::requireCurrent);
            assertThat(authority.nativeResolutions).hasValue(2);
            assertThat(authority.evidenceWrites).hasValue(writesAfterSelection);
            assertThat(fixture.receipt(run, effect.effectId(), "tool")).isEqualTo(observation);
            assertThat(fixture.receipt(run, effect.effectId(), "tool:result")).isEqualTo(selection);
            assertThat(fixture.nativeState(run, effect.effectId())).isEqualTo(committed);
            assertThat(fixture.resolutionEvents(run)).isOne();
            reopened.start();
            DurableAgentFaultFixture.await(
                    () -> !(reopened.agents().result(run) instanceof DurableAgentResult.NotCompleted),
                    "authorized original-result replay after committed recovery stages");
            assertThat(reopened.agents().result(run)).isInstanceOfSatisfying(DurableAgentResult.Completed.class,
                    complete -> {
                        assertThat(complete.result().termination()).isEqualTo(RunTermination.COMPLETED);
                        assertThat(complete.result().text()).isEqualTo(RESULT);
                    });
            assertThat(replacementModel.requests()).isEmpty();
            fixture.assertOneBusinessMutation();
            assertThat(fixture.observations(run, "tool:request")).isOne();
            assertThat(fixture.observations(run, "tool")).isOne();
            assertThat(fixture.observations(run, "tool:result")).isOne();
            System.out.println("LONGO_RECOVERY_AUTHORITY_EVIDENCE "
                    + tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(Map.of(
                            "runtimeMode", mode.name(), "runId", run.value(), "effectId", effect.effectId(),
                            "rejectedAuthorityCuts", 4, "nativeResolutionCalls", authority.nativeResolutions.get(),
                            "nativeResolutionEvents", fixture.resolutionEvents(run),
                            "businessDispatches", fixture.dispatches.get(), "businessMutations", 1,
                            "originalObservation", observation.resultDigest(),
                            "originalSelection", selection.resultDigest())));
        }
        fixture.assertOneBusinessMutation();
    }

    private enum RecoveryCut { OBSERVATION, SELECTION, NATIVE_RESOLUTION }

    /** Test-only authorization changes at actual persistence boundaries, with no replacement storage logic. */
    private static final class RecoveryAuthority {
        final AtomicBoolean allowed = new AtomicBoolean();
        final AtomicReference<RecoveryCut> revokeAfter = new AtomicReference<>();
        final AtomicInteger evidenceWrites = new AtomicInteger();
        final AtomicInteger nativeResolutions = new AtomicInteger();

        void requireCurrent() {
            if (!allowed.get()) throw new SecurityException("Recovery authority is no longer available");
        }

        void grantUntil(RecoveryCut cut) {
            revokeAfter.set(cut);
            allowed.set(true);
        }

        void after(RecoveryCut cut) {
            if (revokeAfter.compareAndSet(cut, null)) allowed.set(false);
        }

        DurableEvidenceStore evidence(DurableEvidenceStore delegate) {
            return new DurableEvidenceStore() {
                @Override public void put(String digest, byte[] content) {
                    evidenceWrites.incrementAndGet();
                    delegate.put(digest, content);
                }
                @Override public byte[] get(String digest) { return delegate.get(digest); }
                @Override public Optional<String> receipt(String runId, String effectId, String operation,
                        String requestDigest) {
                    return delegate.receipt(runId, effectId, operation, requestDigest);
                }
                @Override public void confirm(String runId, String effectId, String operation,
                        String requestDigest, String resultDigest) {
                    evidenceWrites.incrementAndGet();
                    delegate.confirm(runId, effectId, operation, requestDigest, resultDigest);
                    if (operation.equals("tool")) after(RecoveryCut.OBSERVATION);
                    if (operation.equals("tool:result")) after(RecoveryCut.SELECTION);
                }
            };
        }

        DurableStore nativeStore(DurableStore delegate) {
            return (DurableStore) Proxy.newProxyInstance(DurableStore.class.getClassLoader(),
                    new Class<?>[] {DurableStore.class}, (proxy, method, arguments) -> {
                        boolean resolution = method.getName().equals("resolveEffect");
                        if (resolution) nativeResolutions.incrementAndGet();
                        try {
                            Object result = method.invoke(delegate, arguments);
                            if (resolution) after(RecoveryCut.NATIVE_RESOLUTION);
                            return result;
                        } catch (InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
        }
    }

    private record ReceiptIdentity(String requestDigest, String resultDigest) {}

    private record NativeRecoveryState(String status, long reviewRevision, Long resolvedReviewRevision,
            String resolutionDecision, String resultEnvelope, Instant completedAt) {}

    private static ToolResultResolution resolution(ToolInvocation invocation, ActiveEffect effect,
            ToolResult result, long revision) {
        return new ToolResultResolution(invocation, effect.effectId(), revision, result,
                new AuditPrincipal("verified-business-operator"), "Queried original campaign receipt", "callback-42");
    }

    private static final class Fixture {
        final String scope = "callback-" + UUID.randomUUID();
        final ProcessRuntimeMode mode;
        final AtomicBoolean authorized = new AtomicBoolean(true);
        final AtomicInteger dispatches = new AtomicInteger();
        final AtomicReference<ToolInvocation> dispatched = new AtomicReference<>();
        final AtomicReference<Instant> invocationDeadline = new AtomicReference<>();

        Fixture(ProcessRuntimeMode mode) { this.mode = mode; }

        ScriptedModel model(boolean initial) {
            var model = new ScriptedModel("business-recovery");
            if (initial) model.enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("proposal"), "",
                    List.of(new ToolCall(ToolCallId.of("publish-call"), "publish", INPUT)))));
            return model;
        }

        DurableAgentDeployment deployment(ScriptedModel model) {
            Tool tool = Tool.builder("publish").description("Create one campaign").effect(EffectKind.WRITE)
                    .timeout(Duration.ofMillis(100)).completesRun()
                    .synchronous((invocation, context) -> { throw new AssertionError("Use the exact Durable binding"); })
                    .build();
            Agent agent = Agent.builder().id("business-recovery").version("1").instructions("Create the campaign")
                    .model(model).tool(tool).build();
            var source = ContributionIdentity.of("harness.agent:" + agent.id().value(), agent.version());
            var binding = BusinessToolBindings.manual(new ResolvedTool(source, tool), "b".repeat(64),
                    (invocation, attempt) -> {
                        if (!authorized.get()) throw new AssertionError("Revoked write must never be redispatched");
                        dispatches.incrementAndGet();
                        dispatched.set(invocation);
                        invocationDeadline.set(attempt.deadline());
                        receipts().execute(operation(invocation), connection -> {
                            try (var insert = connection.prepareStatement("INSERT INTO recovery_test_campaign VALUES (?,?)")) {
                                insert.setString(1, scope);
                                insert.setInt(2, 10);
                                insert.executeUpdate();
                            }
                            return RESULT;
                        });
                        throw new IllegalStateException("Actual target commit succeeded; original response was lost");
                    });
            return new DurableAgentDeployment(agent, AgentHarness.builder().build(), "0".repeat(64),
                    List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(binding),
                    new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
        }

        DurableAgentHost host(ScriptedModel model) {
            return host(model, new PostgresDurableEvidenceStore(database, scope, 5));
        }

        DurableAgentHost host(ScriptedModel model, DurableEvidenceStore evidence) {
            return host(model, evidence, new PostgresDurableStore(database));
        }

        DurableAgentHost host(ScriptedModel model, DurableEvidenceStore evidence, DurableStore nativeStore) {
            var deployment = deployment(model);
            return new DurableAgentHost(nativeStore,
                    evidence, digest -> Optional.of(deployment), event -> {},
                    Clock.systemUTC(), config -> config.runtimeMode(mode)
                            .stopPolicy(ProcessStopPolicy.boundedDrain(Duration.ofMillis(200), "callback-test"))
                            .shutdownTimeout(Duration.ofSeconds(2))
                            .worker(new DurableProcessEngineConfig.Worker(true, null, Duration.ofSeconds(3),
                                    Duration.ofMillis(20), Duration.ofMillis(100), 10000, 32, 1, 1, 1))
                            .maintenance(new DurableProcessEngineConfig.Maintenance(Duration.ofMillis(50), 100)),
                    DurableAgentPublication.NONE);
        }

        RunId start(DurableAgentHost host) {
            host.start();
            return host.agents().start(deployment(model(true)), AgentRequest.text("Create campaign")
                    .withLimits(RunLimits.builder().maxProviderTurns(1).maxToolCalls(1)
                            .maxDuration(Duration.ofMinutes(2)).build())).id();
        }

        ActiveEffect activeTool(DurableAgentHost host, RunId run) {
            return host.operator().listActiveWork(ActiveWorkQuery.firstPage(new ProcessRunId(run.value()), 100))
                    .items().stream().filter(ActiveEffect.class::isInstance).map(ActiveEffect.class::cast)
                    .filter(effect -> effect.elementId().equals("tool")).findFirst().orElseThrow();
        }

        void awaitReview(DurableAgentHost host, RunId run) throws Exception {
            DurableAgentFaultFixture.await(() -> {
                if (dispatched.get() == null) return false;
                return activeTool(host, run).reviewRequired();
            }, "native UNKNOWN Tool review after response loss");
        }

        BusinessOperation operation(ToolInvocation invocation) {
            return BusinessOperation.of(scope, "shop-42", "campaign-request-7", invocation);
        }

        PostgresBusinessReceipts receipts() { return new PostgresBusinessReceipts(database, scope, 5); }

        long observations(RunId run, String operation) throws Exception {
            try (var connection = database.getConnection();
                    var query = connection.prepareStatement(
                            "SELECT count(*) FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND operation=?")) {
                query.setString(1, scope);
                query.setString(2, run.value());
                query.setString(3, operation);
                try (var rows = query.executeQuery()) { rows.next(); return rows.getLong(1); }
            }
        }

        ReceiptIdentity receipt(RunId run, String effectId, String operation) throws Exception {
            try (var connection = database.getConnection();
                    var query = connection.prepareStatement(
                            "SELECT request_digest,result_digest FROM cfa_durable_receipt "
                            + "WHERE tenant=? AND run_id=? AND effect_id=? AND operation=?")) {
                query.setString(1, scope);
                query.setString(2, run.value());
                query.setString(3, effectId);
                query.setString(4, operation);
                try (var rows = query.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    var result = new ReceiptIdentity(rows.getString(1), rows.getString(2));
                    assertThat(rows.next()).isFalse();
                    return result;
                }
            }
        }

        NativeRecoveryState nativeState(RunId run, String effectId) throws Exception {
            try (var connection = database.getConnection();
                    var query = connection.prepareStatement(
                            "SELECT status,review_revision,resolved_review_revision,resolution_decision,"
                            + "result_envelope,completed_at FROM cf_durable_effect WHERE run_id=? AND effect_id=?")) {
                query.setObject(1, UUID.fromString(run.value()));
                query.setObject(2, UUID.fromString(effectId));
                try (var rows = query.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    byte[] envelope = rows.getBytes(5);
                    var completed = rows.getTimestamp(6);
                    var result = new NativeRecoveryState(rows.getString(1), rows.getLong(2),
                            rows.getObject(3, Long.class), rows.getString(4),
                            envelope == null ? null : Base64.getEncoder().encodeToString(envelope),
                            completed == null ? null : completed.toInstant());
                    assertThat(rows.next()).isFalse();
                    return result;
                }
            }
        }

        long resolutionEvents(RunId run) throws Exception {
            try (var connection = database.getConnection();
                    var query = connection.prepareStatement(
                            "SELECT count(*) FROM cf_durable_journal "
                            + "WHERE run_id=? AND fact_type='EFFECT_RESOLVED_CONFIRM_SUCCEEDED'")) {
                query.setObject(1, UUID.fromString(run.value()));
                try (var rows = query.executeQuery()) { rows.next(); return rows.getLong(1); }
            }
        }

        void assertOneBusinessMutation() throws Exception {
            assertThat(dispatches).hasValue(1);
            try (var connection = database.getConnection();
                    var query = connection.prepareStatement("SELECT count(*) FROM recovery_test_campaign WHERE scope=?")) {
                query.setString(1, scope);
                try (var rows = query.executeQuery()) { rows.next(); assertThat(rows.getLong(1)).isOne(); }
            }
            assertThat(receipts().canonicalReceipt(operation(dispatched.get()))).contains(RESULT);
        }
    }
}
