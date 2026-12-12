package io.github.ohyusu.longo.durable.runtime;

import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import com.alibaba.compileflow.durable.api.wait.WaitOutcome;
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
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.DurableAgentQuestionBinding;
import io.github.ohyusu.longo.durable.DurableAgentSessionBinding;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.evidence.TestEvidenceStore;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import io.github.ohyusu.longo.durable.protocol.DurableAgentStateCodec;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.session.InMemorySessionStore;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

final class DurableToolBatchTerminationTest {
    private static final Instant NOW = Instant.parse("2026-10-20T00:00:00Z");
    private static final RunLimits LIMITS = RunLimits.builder().maxDuration(Duration.ofMinutes(5)).build();
    private final TestEvidenceStore evidence = new TestEvidenceStore();
    private final InMemorySessionStore sessions = new InMemorySessionStore();
    private final SessionId session = SessionId.of("closed");
    private final AtomicInteger writes = new AtomicInteger();
    private final List<ToolCall> calls = new ArrayList<>();
    private DurableAgentDeployment deployment;

    @Test
    void ninthQuestionPreservesEarlierWriteAndAllEightAnswers() {
        startBatch(9, true);
        var actions = actions(NOW);
        var pending = afterWrite(actions);
        for (int i = 0; i < 8; i++) {
            assertThat(pending.route()).isEqualTo("QUESTION");
            assertThat(actions.frame(pending).stagedToolMessages()).hasSize(i + 1);
            var original = pending;
            pending = NativeWaitTestSupport.question(actions, original, "alpha", "user", WaitOutcome.COMPLETED, "answer-" + i);
            assertThat(NativeWaitTestSupport.question(actions(NOW.plusSeconds(301)), original, "beta", "user",
                    WaitOutcome.COMPLETED, "answer-" + i)).isEqualTo(pending);
        }
        var results = verifyHistory(pending, "interaction.limit");
        assertThat(results.subList(1, 9)).allSatisfy(message -> {
            assertThat(message.toolResult().orElseThrow().outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(message.toolResultPayload().orElseThrow().requireTextOnly()).contains("alpha");
        });
    }

    @Test
    void expiredSecondWriteClosesOnlyAfterProofOfNonExecution() {
        startBatch(0, true);
        var second = afterWrite(actions(NOW));
        var proof = actions(NOW.plusSeconds(301)).reconcileTool(second, "second");
        assertThat(proof).isInstanceOf(EffectReconcileOutcome.ConfirmedResult.class);
        assertThat(actions(NOW.plusSeconds(400)).reconcileTool(second, "second")).isEqualTo(proof);
        var terminal = ((EffectReconcileOutcome.ConfirmedResult<DurableAgentContinuation>) proof).value();
        verifyHistory(terminal, "budget.duration");
    }

    @Test
    void deadlineDoesNotTurnAnUncertainWriteIntoNonExecution() {
        startBatch(0, false);
        var second = afterWrite(actions(NOW));
        assertThat(actions(NOW.plusSeconds(301)).reconcileTool(second, "second"))
            .isInstanceOf(EffectReconcileOutcome.StillUnknown.class);
        assertThat(writes).hasValue(1);
    }

    private DurableAgentContinuation afterWrite(DurableAgentProcessActions actions) {
        var initial = actions.initial(DurableAgentProcess.initialFrame(deployment,
                AgentRequest.text("Go").withLimits(LIMITS), RunId.of(java.util.UUID.randomUUID().toString()), NOW));
        var first = actions.provider(actions.materialize(initial, "step"), "provider");
        return actions.tool(first, "write");
    }

    private List<AgentMessage> verifyHistory(DurableAgentContinuation next, String reason) {
        var actions = actions(NOW.plusSeconds(400));
        var frame = actions.frame(next);
        assertThat(frame.outcome().termination()).isEqualTo(RunTermination.LIMIT_REACHED);
        assertThat(frame.outcome().reasonCode()).isEqualTo(reason);
        assertThat(frame.stagedToolMessages()).isEmpty();
        var messages = DurableAgentStateCodec.decode(frame.agentState(), LIMITS).messages();
        var results = messages.stream().filter(m -> m.role() == MessageRole.TOOL).toList();
        assertThat(results.stream().map(m -> m.inResponseTo().orElseThrow()).toList())
            .isEqualTo(calls.stream().map(ToolCall::id).toList());
        assertThat(results.get(0).toolResultPayload().orElseThrow().requireTextOnly()).isEqualTo("recorded");
        assertThat(results.get(results.size() - 2).toolResult().orElseThrow().errorCode()).isEqualTo(reason);
        assertThat(results.get(results.size() - 1).toolResult().orElseThrow().errorCode()).isEqualTo("TOOL_BATCH_SKIPPED");
        actions.finish(next);
        var history = sessions.page(SessionCursor.start(session), 32).toCompletableFuture().join().entries();
        assertThat(messages.get(0).role()).isEqualTo(MessageRole.SYSTEM);
        assertThat(history.stream().map(entry -> entry.message()).toList()).isEqualTo(messages.subList(1, messages.size()));
        assertThat(DurableAgentSessionBinding.capture(session, sessions, 32).priorMessages()).isEqualTo(messages.subList(1, messages.size()));
        assertThat(writes).hasValue(1);
        return results;
    }

    private void startBatch(int questions, boolean known) {
        Tool question = Tool.builder("ask_user").description("Ask the user").effect(EffectKind.READ_ONLY)
            .inputSchema("{\"type\":\"object\"}")
            .outputSchema("{\"type\":\"object\",\"required\":[\"answer\"],\"properties\":{\"answer\":{\"type\":\"string\"}}}")
            .synchronous((input, context) -> { throw new AssertionError("Question dispatched"); }).build();
        Tool write = Tool.builder("write").description("Record").inputSchema("{\"type\":\"object\"}").effect(EffectKind.WRITE)
            .synchronous((input, context) -> { throw new AssertionError("Wrong executor"); }).build();
        calls.add(new ToolCall(ToolCallId.of("first"), "write", "{}"));
        for (int i = 0; i < questions; i++) {
            calls.add(new ToolCall(ToolCallId.of("ask-" + i), "ask_user",
                    "{\"question\":\"Choose\",\"options\":[\"alpha\",\"beta\"],\"allowFreeText\":false}"));
        }
        if (questions == 0) calls.add(new ToolCall(ToolCallId.of("second"), "write", "{}"));
        calls.add(new ToolCall(ToolCallId.of("skipped"), "write", "{}"));
        var model = new ScriptedModel("batch-model").enqueue(ModelResponse.completed(
                AgentMessage.assistant(MessageId.of("batch"), "", List.copyOf(calls))));
        var agent = Agent.builder().id("batch-agent").version("1").instructions("Ask")
            .model(model).tool(question).tool(write).build();
        var identity = ContributionIdentity.of("harness.agent:" + agent.id().value(), agent.version());
        var questionBinding = DurableToolBinding.manual(new ResolvedTool(identity, question), "b".repeat(64),
                (input, context) -> { throw new AssertionError("Question dispatched"); });
        var writeBinding = DurableToolBinding.reconcile(new ResolvedTool(identity, write), "f".repeat(64),
                EffectRecoveryPlan.reconcile(2, 3, Duration.ofMillis(1), Duration.ofSeconds(30)), (input, context) -> {
                    writes.incrementAndGet();
                    return ToolResult.success("recorded");
                }, (input, context) -> known ? new EffectReconcileOutcome.ConfirmedNotExecuted<>()
                        : new EffectReconcileOutcome.StillUnknown<>());
        deployment = new DurableAgentDeployment(agent,
                AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build(), "a".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "c".repeat(64))), List.of(questionBinding, writeBinding),
                new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "d".repeat(64)),
                Optional.of(DurableAgentSessionBinding.capture(session, sessions, 32)),
                Optional.of(new DurableAgentQuestionBinding(identity, "ask_user", Duration.ofSeconds(30))));
    }

    private DurableAgentProcessActions actions(Instant at) {
        return new DurableAgentProcessActions(digest -> Optional.of(deployment), evidence,
                Clock.fixed(at, ZoneOffset.UTC), DurableAgentManagedRuntime.PREVIEW);
    }
}
