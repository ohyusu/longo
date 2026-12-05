package io.github.ohyusu.longo.durable.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.core.causal.AgentTranscript;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHost;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.evidence.DurableEvidenceStore;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.evidence.PostgresDurableEvidenceStore;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.protocol.DurableAgentResult;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Native PostgreSQL Process execution of terminal Tool contracts in both runtimes.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_DURABLE_TEST_URL", matches = ".+")
class ToolResultSemanticsConformanceTest {
    private static DataSource database;

    @BeforeAll
    static void schema() {
        database = DurablePostgresFixture.fromEnvironment();
        DurablePostgresFixture.migrate(database);
    }

    @ParameterizedTest(name = "backend={0}, result={1}")
    @MethodSource("terminalCases")
    void completionAndStopCloseBatchBeforeLaterWrite(ProcessRuntimeMode mode, TerminalKind kind) throws Exception {
        Fixture fixture = new Fixture(mode, kind);
        RunId run;
        try (var host = fixture.host(fixture.evidence())) {
            host.start();
            run = host.agents().start(fixture.deployment, request()).id();
            fixture.assertResult(completed(host, run));
        }
        fixture.assertStableReceipts(run);
    }

    @ParameterizedTest(name = "backend={0}, result={1}, lostAck={2}")
    @MethodSource("receiptFaultCases")
    void rawAndResultAcknowledgementLossPreserveTerminalResult(ProcessRuntimeMode mode, TerminalKind kind,
            String operation) throws Exception {
        Fixture fixture = new Fixture(mode, kind);
        var fault = DurableJdbcFaults.afterReceiptCommit(database, operation);
        RunId run;
        try (var host = fixture.host(new PostgresDurableEvidenceStore(fault.dataSource(), fixture.tenant, 5))) {
            host.start();
            run = host.agents().start(fixture.deployment, request()).id();
            fixture.assertResult(completed(host, run));
        }
        assertThat(fault.injections()).isEqualTo(1);
        fixture.assertStableReceipts(run);
        // A new Host and fresh PostgreSQL store can observe the same native
        // terminal Process without reissuing either Tool or Provider work.
        try (var reopened = fixture.host(fixture.evidence())) {
            reopened.start();
            fixture.assertResult(completed(reopened, run));
        }
    }

    static Stream<Arguments> terminalCases() {
        return Stream
            .of(ProcessRuntimeMode.values())
            .flatMap(mode -> Stream
                .of(TerminalKind.values())
                .map(kind -> Arguments.of(mode, kind)));
    }

    static Stream<Arguments> receiptFaultCases() {
        return Stream
            .of(ProcessRuntimeMode.values())
            .flatMap(mode -> Stream
                .of(TerminalKind.values())
                .flatMap(kind -> Stream
                    .of("tool", "tool:result")
                    .map(operation -> Arguments.of(mode, kind, operation))));
    }

    private static AgentRequest request() {
        return AgentRequest
            .text("finish at the first Tool")
            .withLimits(RunLimits.builder().maxProviderTurns(1).build());
    }

    private static DurableAgentResult.Completed completed(DurableAgentHost host, RunId run) throws Exception {
        DurableAgentFaultFixture.await(() -> !(host.agents().result(run) instanceof DurableAgentResult.NotCompleted),
                "terminal Tool result");
        assertThat(host.agents().result(run)).isInstanceOf(DurableAgentResult.Completed.class);
        return (DurableAgentResult.Completed) host.agents().result(run);
    }

    private enum TerminalKind {
        COMPLETION,
        SUCCESSFUL_EMPTY_STOP
    }

    private static final class Fixture {
        final String tenant = UUID.randomUUID().toString();
        final AtomicInteger firstCalls = new AtomicInteger();
        final AtomicInteger laterWrites = new AtomicInteger();
        final ProcessRuntimeMode mode;
        final TerminalKind kind;
        final ScriptedModel model;
        final DurableAgentDeployment deployment;

        Fixture(ProcessRuntimeMode mode, TerminalKind kind) {
            this.mode = mode;
            this.kind = kind;
            Tool first = Tool
                .builder("first")
                .description("Explicit completion boundary")
                .effect(EffectKind.WRITE)
                .completesRun()
                .synchronous((invocation, context) -> {
                    throw new AssertionError("The native Process must use its exact Durable Tool binding");
                })
                .build();
            Tool later = Tool
                .builder("later")
                .description("Later write must not dispatch")
                .effect(EffectKind.WRITE)
                .synchronous((invocation, context) -> {
                    throw new AssertionError("The native Process must use its exact Durable Tool binding");
                })
                .build();
            model = new ScriptedModel("model")
                .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("calls"), "",
                        List.of(new ToolCall(ToolCallId.of("first-call"), "first", "{}"),
                                new ToolCall(ToolCallId.of("later-call"), "later", "{}")))));
            Agent agent = Agent
                .builder()
                .id("native-tool-completion")
                .version("1")
                .instructions("Use the first result")
                .model(model)
                .tool(first)
                .tool(later)
                .build();
            var source = ContributionIdentity.of("harness.agent:" + agent.id().value(), agent.version());
            var bindings = List.of(DurableToolBinding.manual(new ResolvedTool(source, first), "b".repeat(64), (
                                                                                                                      invocation,
                                                                                                                      context
                                                                                                              ) -> {
                        firstCalls.incrementAndGet();
                        return kind == TerminalKind.COMPLETION
                        ? ToolResult.success("completed by tool")
                        : new ToolResult(ToolResult.Outcome.SUCCEEDED, ToolResult.Disposition.STOP, "", "", Map.of());
                    }),
                    DurableToolBinding.manual(new ResolvedTool(source, later), "d".repeat(64), (invocation, context) -> {
                        laterWrites.incrementAndGet();
                        return ToolResult.success("unexpected later write");
                    }));
            deployment = new DurableAgentDeployment(agent, AgentHarness.builder().build(), "0".repeat(64),
                    List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), bindings,
                    new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
        }

        PostgresDurableEvidenceStore evidence() {
            return new PostgresDurableEvidenceStore(DurablePostgresFixture.fromEnvironment(), tenant, 5);
        }

        DurableAgentHost host(DurableEvidenceStore evidence) {
            return DurableAgentFaultFixture.createHost(mode, evidence,
                    new PostgresDurableStore(DurablePostgresFixture.fromEnvironment()), deployment);
        }

        void assertResult(DurableAgentResult.Completed completed) {
            var result = completed.result();
            assertThat(result.termination())
                .isEqualTo(kind == TerminalKind.COMPLETION ? RunTermination.COMPLETED : RunTermination.TOOL_FAILURE);
            if (kind == TerminalKind.COMPLETION) {
                assertThat(result.text()).isEqualTo("completed by tool");
                assertThat(result.messages().get(result.messages().size() - 1).metadata())
                    .containsEntry("runtime.output.kind", "tool-completion");
            } else {
                assertThat(result.terminalFailure().orElseThrow().reasonCode()).isEqualTo("TOOL_STOPPED");
                assertThat(result.terminalFailure().orElseThrow().reason()).isNotBlank();
            }
            AgentTranscript.persisted(result.messages());
            var results = result
                .messages()
                .stream()
                .filter(message -> message.role() == MessageRole.TOOL)
                .toList();
            assertThat(results).hasSize(2);
            assertThat(results.get(1).toolResult().orElseThrow().errorCode()).isEqualTo("TOOL_BATCH_SKIPPED");
            assertThat(firstCalls).hasValue(1);
            assertThat(laterWrites).hasValue(0);
            assertThat(model.requests()).hasSize(1);
        }

        void assertStableReceipts(RunId run) throws Exception {
            var store = evidence();
            var documents = new EvidenceDocuments(store);
            Receipt raw = receipt(tenant, run, "tool");
            Receipt reduced = receipt(tenant, run, "tool:result");
            var observation = documents.read(raw.resultDigest(), DurableAgentProcessActions.Observation.class);
            var expected = documents.read(reduced.resultDigest(), DurableAgentContinuation.class);
            assertThat(expected.done()).isTrue();
            assertThat(reduced.requestDigest()).isEqualTo(raw.requestDigest());
            var input = new DurableAgentContinuation(run.value(), raw.requestDigest(),
                    DurableAgentContinuation.Route.TOOL, EffectRecoveryPlan.manual(), Map.of());
            var lateClock = Clock.fixed(observation.observedAt().plusSeconds(3600), ZoneOffset.UTC);
            var fresh = new DurableAgentProcessActions(digest -> Optional.of(deployment), evidence(), lateClock);
            assertThat(fresh.reconcileTool(input, raw.effectId()))
                .isEqualTo(new EffectReconcileOutcome.ConfirmedResult<>(expected));
            var rawOnly =
                    new DurableAgentProcessActions(digest -> Optional.of(deployment), hideResult(store), lateClock);
            // This separate replay assertion hides only the result lookup; the
            // real immutable PostgreSQL receipt rejects any changed frame/ID.
            assertThat(rawOnly.reconcileTool(input, raw.effectId()))
                .isEqualTo(new EffectReconcileOutcome.ConfirmedResult<>(expected));
            assertThat(receipt(tenant, run, "tool")).isEqualTo(raw);
            assertThat(receipt(tenant, run, "tool:result")).isEqualTo(reduced);
            assertThat(firstCalls).hasValue(1);
            assertThat(laterWrites).hasValue(0);
            assertThat(model.requests()).hasSize(1);
        }
    }

    private static DurableEvidenceStore hideResult(DurableEvidenceStore store) {
        return new DurableEvidenceStore() {
            public void put(String digest, byte[] content) {
                store.put(digest, content);
            }

            public byte[] get(String digest) {
                return store.get(digest);
            }

            public Optional<String> receipt(String run, String effect, String operation, String request) {
                return operation.equals("tool:result")
                        ? Optional.empty()
                        : store.receipt(run, effect, operation, request);
            }

            public void confirm(String run, String effect, String operation, String request, String result) {
                store.confirm(run, effect, operation, request, result);
            }
        };
    }

    private static Receipt receipt(String tenant, RunId run, String operation) throws Exception {
        try (var connection = database.getConnection();
                var statement = connection.prepareStatement(
                        "SELECT effect_id,request_digest,result_digest FROM cfa_durable_receipt "
                        + "WHERE tenant=? AND run_id=? AND operation=?")) {
            statement.setString(1, tenant);
            statement.setString(2, run.value());
            statement.setString(3, operation);
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                var result = new Receipt(rows.getString(1), rows.getString(2), rows.getString(3));
                assertThat(rows.next()).isFalse();
                return result;
            }
        }
    }

    private record Receipt(String effectId, String requestDigest, String resultDigest) {}
}
