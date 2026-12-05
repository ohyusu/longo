package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.durable.DurableAgentPublication;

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
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHost;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.admission.DurableToolAdmissionDecision;
import io.github.ohyusu.longo.durable.admission.DurableToolApprovalDecision;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.evidence.DurableEvidenceStore;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.evidence.PostgresDurableEvidenceStore;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.durable.protocol.DurableAgentResult;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import com.alibaba.compileflow.durable.api.error.DurableErrorCode;
import com.alibaba.compileflow.durable.api.error.DurableProcessException;
import com.alibaba.compileflow.durable.api.wait.WaitOutcome;
import com.alibaba.compileflow.durable.api.wait.WaitToken;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineFactory;
import com.alibaba.compileflow.durable.spi.outbox.DurableOutboxSink;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Real PostgreSQL approval authority, independently of the Inbox expiry poller.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_DURABLE_TEST_URL", matches = ".+")
class ApprovalDeadlineConformanceTest {
    private static DataSource database;

    @BeforeAll
    static void schema() {
        database = DurablePostgresFixture.fromEnvironment();
        DurablePostgresFixture.migrate(database);
    }

    @ParameterizedTest(name = "{0}: accepted approval survives real deadline and Host reconstruction")
    @EnumSource(ProcessRuntimeMode.class)
    void acceptedApprovalRemainsHistoricalWhileCurrentToolPermissionExpires(ProcessRuntimeMode mode) throws Exception {
        Fixture fixture = new Fixture(mode, Duration.ofSeconds(30), Duration.ofSeconds(20));
        Pending pending;
        try (var first = fixture.host(fixture.evidence())) {
            first.start();
            pending = fixture.startAndWait(first);
        }
        try (var acceptance = fixture.host(fixture.evidence())) {
            acceptance.agents().completeApproval(pending.token(), approved());
        }
        WaitFact committed = waitFact(pending.runId());
        assertThat(committed.resolution()).isEqualTo("COMPLETED");
        assertThat(committed.resolvedAt()).isBefore(committed.dueAt());
        awaitDatabaseDeadline(pending.runDeadline());
        try (var reopened = fixture.host(fixture.evidence())) {
            reopened.start();
            assertThat(completed(reopened, pending.runId()).result().termination()).isEqualTo(
                    RunTermination.LIMIT_REACHED);
        }
        assertThat(fixture.calls).hasValue(0);
        fixture.assertHistoricalApproval(pending, committed);
    }

    @ParameterizedTest(name = "{0}: external business expiry before native timeout, bound={1}, run deadline={2}")
    @MethodSource("externalExpiryCases")
    void externalBusinessExpirySurvivesWaitCompletionAndHostReconstruction(ProcessRuntimeMode mode, boolean bound,
            boolean runDeadline)
            throws Exception {
        Fixture fixture = new Fixture(mode, Duration.ofSeconds(120), Duration.ofSeconds(runDeadline ? 150 : 90));
        Pending pending;
        try (var first = fixture.host(fixture.evidence())) {
            first.start();
            pending = fixture.startAndWait(first);
        }
        var decision = DurableToolApprovalDecision.expire("operator", "The external approval opportunity expired");
        try (var acceptance = fixture.host(fixture.evidence())) {
            if (bound) {
                acceptance.agents().completeApproval(pending.runId(), pending.token(), decision);
            } else {
                acceptance.agents().completeApproval(pending.token(), decision);
            }
        }
        WaitFact committed = waitFact(pending.runId());
        assertThat(committed.resolution()).isEqualTo("COMPLETED");
        assertThat(committed.resolvedAt()).isBefore(committed.dueAt());
        try (var reopened = fixture.host(fixture.evidence())) {
            reopened.start();
            var result = completed(reopened, pending.runId()).result();
            assertThat(result.termination()).isEqualTo(RunTermination.REJECTED);
            assertThat(result.terminalFailure().orElseThrow().reasonCode()).isEqualTo("approval.expired");
        }
        var receipt = receipt(fixture.tenant, pending.runId(), "approval");
        var observation = new EvidenceDocuments(fixture.evidence())
            .read(receipt.resultDigest(), DurableAgentProcessActions.ApprovalObservation.class);
        assertThat(observation.waitObservation().outcome()).isEqualTo(WaitOutcome.COMPLETED);
        assertThat(observation.decision()).isEqualTo(decision);
        assertThat(fixture.calls).hasValue(0);
    }

    private static Stream<Arguments> externalExpiryCases() {
        return Stream.of(ProcessRuntimeMode.values())
            .flatMap(mode -> Stream.of(false, true)
                .flatMap(bound -> Stream.of(false, true).map(runDeadline -> Arguments.of(mode, bound, runDeadline))));
    }

    @ParameterizedTest(name = "{0}: late completion expires without Inbox scan")
    @EnumSource(ProcessRuntimeMode.class)
    void lateCompletionExpiresWithoutInbox(ProcessRuntimeMode mode) throws Exception {
        Fixture fixture = new Fixture(mode, Duration.ofSeconds(60), Duration.ofSeconds(20));
        Pending pending;
        try (var first = fixture.host(fixture.evidence())) {
            first.start();
            pending = fixture.startAndWait(first);
        }
        assertThat(waitFact(pending.runId()).resolution()).isNull();
        awaitDatabaseDeadline(pending.effectiveDeadline());
        try (var acceptance = fixture.host(fixture.evidence())) {
            assertThatThrownBy(() -> acceptance.agents().completeApproval(pending.token(), approved()))
                .isInstanceOfSatisfying(DurableProcessException.class, failure -> assertThat(failure.getErrorCode())
                    .isEqualTo(DurableErrorCode.INVALID_WAIT_TOKEN));
        }
        WaitFact expired = waitFact(pending.runId());
        assertThat(expired.resolution()).isEqualTo("TIMED_OUT");
        assertThat(expired.resolvedAt()).isAfterOrEqualTo(expired.dueAt());
        try (var reopened = fixture.host(fixture.evidence())) {
            reopened.start();
            var result = completed(reopened, pending.runId()).result();
            assertThat(result.termination()).isEqualTo(RunTermination.REJECTED);
            assertThat(result.terminalFailure().orElseThrow().reasonCode()).isEqualTo("approval.expired");
        }
        var receipt = receipt(fixture.tenant, pending.runId(), "approval");
        var observation = new EvidenceDocuments(fixture.evidence())
            .read(receipt.resultDigest(), DurableAgentProcessActions.ApprovalObservation.class);
        assertThat(observation.waitObservation().outcome()).isEqualTo(WaitOutcome.TIMED_OUT);
        assertThat(observation.waitObservation().observedAt()).isNotEqualTo(expired.resolvedAt());
        assertPreparedWaitObservation(pending, observation.waitObservation(), expired);
        assertThat(observation.decision().outcome()).isEqualTo(DurableToolApprovalDecision.Outcome.EXPIRED);
        assertThat(fixture.calls).hasValue(0);
    }

    @ParameterizedTest(name = "{0}: approval Wait accepts only its declared payload before committing")
    @EnumSource(ProcessRuntimeMode.class)
    void undeclaredAndMissingApprovalPayloadFieldsAreRejectedBeforeNativeCommit(ProcessRuntimeMode mode) throws Exception {
        Fixture fixture = new Fixture(mode, Duration.ofSeconds(60), Duration.ofSeconds(20));
        Pending pending;
        try (var first = fixture.host(fixture.evidence())) {
            first.start();
            pending = fixture.startAndWait(first);
        }
        try (var raw = DurableProcessEngineFactory.create(DurableProcessEngineConfig
                .builder(new PostgresDurableStore(database))
                .extensionResources(DurablePostgresFixture.controlOnlyResources(database, UUID.randomUUID().toString()))
                .runtimeMode(mode).build())) {
            WaitFact original = waitFact(pending.runId());
            assertThat(original.resolution()).isNull();
            var decision = DurableToolApprovalDecision.reject("operator", "reviewed");
            Map<String, Object> injected = new LinkedHashMap<>(decision.processVariables());
            injected.put("approvalWait", WaitOutcome.TIMED_OUT);
            assertThatThrownBy(() -> raw.completeWait(pending.token(), injected))
                .isInstanceOf(IllegalArgumentException.class);
            assertThat(waitFact(pending.runId())).isEqualTo(original);
            Map<String, Object> incomplete = new LinkedHashMap<>(decision.processVariables());
            incomplete.remove(DurableToolApprovalDecision.REASON_VARIABLE);
            assertThatThrownBy(() -> raw.completeWait(pending.token(), incomplete))
                .isInstanceOf(IllegalArgumentException.class);
            assertThat(waitFact(pending.runId())).isEqualTo(original);
            raw.completeWait(pending.token(), decision.processVariables());
        }
        assertThat(waitFact(pending.runId()).resolution()).isEqualTo("COMPLETED");
        try (var reopened = fixture.host(fixture.evidence())) {
            reopened.start();
            assertThat(completed(reopened, pending.runId()).result().terminalFailure().orElseThrow().reasonCode())
                    .isEqualTo("approval.rejected");
        }
        var raw = receipt(fixture.tenant, pending.runId(), "approval");
        var observation = new EvidenceDocuments(fixture.evidence()).read(raw.resultDigest(),
                DurableAgentProcessActions.ApprovalObservation.class);
        assertThat(observation.waitObservation().outcome()).isEqualTo(WaitOutcome.COMPLETED);
        assertThat(observation.decision()).isEqualTo(DurableToolApprovalDecision.reject("operator", "reviewed"));
        assertThat(fixture.calls).hasValue(0);
    }

    @ParameterizedTest(name = "{0}: JDBC acknowledgement loss after {1} keeps the approval result")
    @MethodSource("receiptFaultCases")
    void rawAndResultReceiptCommitAcknowledgementLossRecoverWithFreshObjects(ProcessRuntimeMode mode, String operation)
            throws Exception {
        Fixture fixture = new Fixture(mode, Duration.ofSeconds(30), Duration.ofSeconds(20));
        var fault = DurableJdbcFaults.afterReceiptCommit(database, operation);
        var interrupted =
                unavailableAfterFault(new PostgresDurableEvidenceStore(fault.dataSource(), fixture.tenant, 5), fault);
        Pending pending;
        try (var first = fixture.host(interrupted)) {
            first.start();
            pending = fixture.startAndWait(first);
            first.agents().completeApproval(pending.token(), approved());
            await(() -> fault.injections() == 1);
        }
        assertThat(fault.injections()).isEqualTo(1);
        WaitFact committed = waitFact(pending.runId());
        Receipt raw = receipt(fixture.tenant, pending.runId(), "approval");
        if (operation.equals("approval")) {
            assertThat(receiptCount(fixture.tenant, pending.runId(), "approval:result")).isZero();
        } else {
            assertThat(receiptCount(fixture.tenant, pending.runId(), "approval:result")).isEqualTo(1);
        }
        awaitDatabaseDeadline(pending.runDeadline());
        try (var reopened = fixture.host(fixture.evidence())) {
            reopened.start();
            assertThat(completed(reopened, pending.runId()).result().termination()).isEqualTo(
                    RunTermination.LIMIT_REACHED);
        }
        assertThat(receipt(fixture.tenant, pending.runId(), "approval")).isEqualTo(raw);
        assertThat(receiptCount(fixture.tenant, pending.runId(), "approval")).isEqualTo(1);
        assertThat(receiptCount(fixture.tenant, pending.runId(), "approval:result")).isEqualTo(1);
        assertThat(fixture.calls).hasValue(0);
        fixture.assertHistoricalApproval(pending, committed);
    }

    private static Stream<Arguments> receiptFaultCases() {
        return Stream
            .of(ProcessRuntimeMode.values())
            .flatMap(mode -> Stream
                .of("approval", "approval:result")
                .map(operation -> Arguments.of(mode, operation)));
    }

    private static DurableEvidenceStore unavailableAfterFault(DurableEvidenceStore store, DurableJdbcFaults fault) {
        return new DurableEvidenceStore() {
            private void available() {
                if (fault.injections() > 0) {
                    throw new IllegalStateException("Evidence connection unavailable until Host reconstruction");
                }
            }

            public void put(String digest, byte[] content) {
                available();
                store.put(digest, content);
            }

            public byte[] get(String digest) {
                available();
                return store.get(digest);
            }

            public Optional<String> receipt(String run, String effect, String operation, String request) {
                available();
                return store.receipt(run, effect, operation, request);
            }

            public void confirm(String run, String effect, String operation, String request, String result) {
                available();
                store.confirm(run, effect, operation, request, result);
            }
        };
    }

    private static final class Fixture {
        private final String tenant = UUID.randomUUID().toString();
        private final AtomicInteger calls = new AtomicInteger();
        private final List<DurableOutboxSink.OutboundEvent> events = new CopyOnWriteArrayList<>();
        private final DurableAgentDeployment deployment;
        private final ProcessRuntimeMode mode;
        private final Duration runDuration;

        private Fixture(ProcessRuntimeMode mode, Duration runDuration, Duration businessDuration) {
            this.mode = mode;
            this.runDuration = runDuration;
            Tool tool = Tool
                .builder("write")
                .description("Count one exact test write")
                .effect(EffectKind.WRITE)
                .synchronous((input, context) -> ToolResult.success("unused"))
                .build();
            var model = new ScriptedModel("approval-model")
                .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("tool"), "",
                        List.of(new ToolCall(ToolCallId.of("write-call"), "write", "{}")))));
            Agent agent = Agent
                .builder()
                .id("strict-approval")
                .version("1")
                .instructions("Review exact write")
                .model(model)
                .tool(tool)
                .build();
            var binding = DurableToolBinding.reconcile(new ResolvedTool(ContributionIdentity.of("harness.agent:"
                                    + agent.id().value(), agent.version()), tool), "b".repeat(64),
                    EffectRecoveryPlan.reconcile(2, 3, Duration.ofMillis(100), Duration.ofSeconds(30)),
                    (input, context) -> {
                        calls.incrementAndGet();
                        return ToolResult.success("written");
                    },
                    (input, context) -> calls.get() == 0
                    ? new EffectReconcileOutcome.ConfirmedNotExecuted<>()
                    : new EffectReconcileOutcome.ConfirmedResult<>(ToolResult.success("written")));
            deployment = new DurableAgentDeployment(agent, AgentHarness.builder().build(), "0".repeat(64),
                    List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(binding),
                    new DurableAgentHostPolicy(Optional.of(context -> CompletableFuture.completedFuture(DurableToolAdmissionDecision.requireApproval("r"
                                    + "eview", "Review exact write", "test", Instant.now().plus(businessDuration)))),
                            Optional.empty(), "c".repeat(64)));
        }

        private PostgresDurableEvidenceStore evidence() {
            return new PostgresDurableEvidenceStore(database, tenant, 5);
        }

        private DurableAgentHost host(DurableEvidenceStore evidence) {
            // A plain outbox sink deliberately provides no Inbox expiry poller.
            return new DurableAgentHost(new PostgresDurableStore(database), evidence, digest -> Optional.of(deployment), events::add, Clock.systemUTC(), config -> config
                .runtimeMode(mode)
                .shutdownTimeout(Duration.ofSeconds(5)), DurableAgentPublication.NONE);
        }

        private Pending startAndWait(DurableAgentHost host) throws Exception {
            var request = new AgentRequest(List.of(AgentMessage.user(MessageId.of("user"), "write")), Map.of(),
                    RunLimits.builder().maxDuration(runDuration).build());
            RunId runId = host.agents().start(deployment, request).id();
            await(() -> events
                .stream()
                .anyMatch(event -> event.runId().value().equals(runId.value())
                        && event.eventType().equals("WAIT_COMMITTED")));
            var event = events
                .stream()
                .filter(value -> value.runId().value().equals(runId.value())
                        && value.eventType().equals("WAIT_COMMITTED"))
                .findFirst()
                .orElseThrow();
            Map<?, ?> attributes = (Map<?, ?>) event.payload().get("attributes");
            String frameRef = attributes.get("requestRef").toString();
            var frame = new EvidenceDocuments(evidence()).read(frameRef, DurableAgentFrame.class);
            Instant effective = Instant.parse(attributes.get("deadline").toString());
            assertThat(waitFact(runId).dueAt()).isEqualTo(effective);
            return new Pending(runId, new WaitToken(event.payload().get("waitToken").toString()), frameRef,
                    Instant.parse(frame.deadline()), effective);
        }

        private void assertHistoricalApproval(Pending pending, WaitFact committed) throws Exception {
            var documents = new EvidenceDocuments(evidence());
            Receipt raw = receipt(tenant, pending.runId(), "approval");
            var observation = documents.read(raw.resultDigest(), DurableAgentProcessActions.ApprovalObservation.class);
            assertThat(observation.waitObservation().observedAt()).isNotNull();
            assertPreparedWaitObservation(pending, observation.waitObservation(), committed);
            assertThat(observation.waitObservation().outcome()).isEqualTo(WaitOutcome.COMPLETED);
            assertThat(observation.decision().outcome()).isEqualTo(DurableToolApprovalDecision.Outcome.APPROVED);
            Receipt result = receipt(tenant, pending.runId(), "approval:result");
            var continuation = documents.read(result.resultDigest(), DurableAgentContinuation.class);
            assertThat(continuation.route()).isEqualTo("TOOL");
            assertThat(raw.requestDigest()).isEqualTo(pending.frameRef());
        }
    }

    private static DurableToolApprovalDecision approved() {
        return DurableToolApprovalDecision.approve("operator", "Exact write reviewed");
    }

    private static DurableAgentResult.Completed completed(DurableAgentHost host, RunId runId) throws Exception {
        await(() -> !(host.agents().result(runId) instanceof DurableAgentResult.NotCompleted));
        assertThat(host.agents().result(runId)).isInstanceOf(DurableAgentResult.Completed.class);
        return (DurableAgentResult.Completed) host.agents().result(runId);
    }

    private static void assertPreparedWaitObservation(Pending pending,
            io.github.ohyusu.longo.durable.effect.DurableWaitObservation observation, WaitFact original) {
        assertThat(observation.requestId()).isEqualTo(pending.frameRef());
        assertThat(observation.outcome().name()).isEqualTo(original.resolution());
        assertThat(observation.observedAt().getNano() % 1_000).isZero();
        // Application observation time is retained independently, not fabricated native resolvedAt.
    }

    private static WaitFact waitFact(RunId runId) throws Exception {
        try (var connection = database.getConnection();
                var statement = connection.prepareStatement(
                        "SELECT due_at,resolution_kind,resolved_at,wait_id,occurrence_sequence,process_id,process_invocation_id,frontier_id FROM cf_durable_wait WHERE run_id = ? AND element_id = 'toolApproval'")) {
            statement.setObject(1, UUID.fromString(runId.value()));
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                var resolved = rows.getTimestamp(3);
                var fact = new WaitFact(rows.getTimestamp(1).toInstant(), rows.getString(2),
                        resolved == null ? null : resolved.toInstant(), rows.getObject(4, UUID.class),
                        rows.getLong(5), rows.getObject(6, UUID.class), rows.getLong(7), rows.getString(8));
                assertThat(rows.next()).as("exactly one original approval Wait").isFalse();
                return fact;
            }
        }
    }

    private static Receipt receipt(String tenant, RunId runId, String operation) throws Exception {
        try (var connection = database.getConnection();
                var statement = connection.prepareStatement(
                        "SELECT effect_id,request_digest,result_digest FROM cfa_durable_receipt WHERE tenant = ? "
                        + "AND run_id = ? AND operation = ?")) {
            statement.setString(1, tenant);
            statement.setString(2, runId.value());
            statement.setString(3, operation);
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                Receipt receipt = new Receipt(rows.getString(1), rows.getString(2), rows.getString(3));
                assertThat(rows.next()).isFalse();
                return receipt;
            }
        }
    }

    private static long receiptCount(String tenant, RunId runId, String operation) throws Exception {
        try (var connection = database.getConnection();
                var statement = connection.prepareStatement(
                        "SELECT count(*) FROM cfa_durable_receipt WHERE tenant = ? AND run_id = ? AND operation = ?")) {
            statement.setString(1, tenant);
            statement.setString(2, runId.value());
            statement.setString(3, operation);
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                return rows.getLong(1);
            }
        }
    }

    private static void awaitDatabaseDeadline(Instant deadline) throws Exception {
        long timeout = System.nanoTime() + Duration.ofSeconds(45).toNanos();
        while (true) {
            try (var connection = database.getConnection();
                    var statement = connection.createStatement();
                    var rows = statement.executeQuery("SELECT clock_timestamp()")) {
                assertThat(rows.next()).isTrue();
                if (!rows.getTimestamp(1).toInstant().isBefore(deadline)) {
                    return;
                }
            }
            assertThat(System.nanoTime()).isLessThan(timeout);
            Thread.sleep(20);
        }
    }

    private static void await(BooleanSupplier condition) throws Exception {
        long timeout = System.nanoTime() + Duration.ofSeconds(40).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < timeout) {
            Thread.sleep(20);
        }
        assertThat(condition.getAsBoolean()).as("Durable approval completed within 40 seconds").isTrue();
    }

    private record Pending(RunId runId, WaitToken token, String frameRef, Instant runDeadline,
            Instant effectiveDeadline) {}

    private record WaitFact(Instant dueAt, String resolution, Instant resolvedAt, UUID occurrenceId,
            long occurrenceSequence, UUID processId, long processInvocationId, String frontierId) {}

    private record Receipt(String effectId, String requestDigest, String resultDigest) {}
}
