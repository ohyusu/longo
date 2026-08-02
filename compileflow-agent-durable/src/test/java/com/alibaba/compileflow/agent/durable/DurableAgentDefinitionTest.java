package com.alibaba.compileflow.agent.durable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.alibaba.compileflow.agent.api.Agent;
import com.alibaba.compileflow.agent.api.RunBudget;
import com.alibaba.compileflow.agent.api.Tool;
import com.alibaba.compileflow.agent.api.approval.ApprovalDecision;
import com.alibaba.compileflow.agent.api.approval.ApprovalRequest;
import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.SessionId;
import com.alibaba.compileflow.agent.api.identity.ToolCallId;
import com.alibaba.compileflow.agent.api.identity.TurnId;
import com.alibaba.compileflow.agent.api.internal.AgentLoopState;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.model.AgentModel;
import com.alibaba.compileflow.agent.api.model.ModelCallContext;
import com.alibaba.compileflow.agent.api.model.ModelCapabilities;
import com.alibaba.compileflow.agent.api.model.ModelRequest;
import com.alibaba.compileflow.agent.api.model.ModelResponse;
import com.alibaba.compileflow.agent.api.model.ModelStreamEvent;
import com.alibaba.compileflow.agent.api.runtime.AgentRequest;
import com.alibaba.compileflow.agent.api.tool.Effects;
import com.alibaba.compileflow.agent.api.tool.ToolCall;
import com.alibaba.compileflow.agent.api.tool.ToolResult;
import com.alibaba.compileflow.durable.api.effect.EffectRetryDefinition;
import com.alibaba.compileflow.durable.api.model.ProcessEffectRef;
import com.alibaba.compileflow.durable.api.model.ProcessActor;
import com.alibaba.compileflow.durable.api.model.ProcessRunId;
import com.alibaba.compileflow.durable.spi.execution.SegmentExecutionContext;
import com.alibaba.compileflow.engine.ProcessRef;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class DurableAgentDefinitionTest {

    private static final ProcessRef.Version PROCESS =
            ProcessRef.version("agents", "lookup-agent", "1.0.0");

    @Test
    void freezesOneExactPortableArtifactAndStartInput() {
        Fixture fixture = fixture(RunBudget.defaults());
        DurableAgentDefinition first = fixture.artifact();
        DurableAgentDefinition second = fixture.artifact();

        assertThat(first.process()).isEqualTo(PROCESS);
        assertThat(first.effectBindings())
                .extracting(binding -> binding.definition().ref())
                .containsExactly(
                        fixture.provider().definition().ref(),
                        fixture.toolBinding().definition().ref());
        assertThat(first.contractDigest()).isEqualTo(second.contractDigest());
        assertThat(first.sourceDigest()).isEqualTo(second.sourceDigest());
        assertThat(first.processDefinition().content())
                .isEqualTo(second.processDefinition().content());
        assertThatThrownBy(() -> first.effectBindings().clear())
                .isInstanceOf(UnsupportedOperationException.class);

        RunId runId = RunId.of("logical-run-1");
        Instant startedAt = Instant.parse("2026-08-02T12:00:00Z");
        var start = first.startCommand(
                request(),
                runId,
                startedAt,
                "start-key-1",
                new ProcessActor("user-1"));
        Map<String, Object> input = start.input();
        assertThat(input)
                .containsEntry("agentRunId", runId.value())
                .containsEntry("done", false);
        AgentLoopState state = DurableAgentStateCodec.decode(
                DurableAgentCodec.map(input.get("agentState"), "agentState"),
                first.agent().budget());
        assertThat(state.messages())
                .extracting(message -> message.role().name())
                .containsExactly("SYSTEM", "USER");
        assertThatThrownBy(() -> input.put("done", true))
                .isInstanceOf(UnsupportedOperationException.class);

        assertThat(start.process()).isEqualTo(PROCESS);
        assertThat(start.input()).containsEntry(
                "deadline",
                startedAt.plus(first.agent().budget().maxDuration()).toString());
    }

    @Test
    void createsTheExactApprovalTriggerWithoutOwningTheService() {
        Fixture fixture = fixture(RunBudget.defaults());
        DurableAgentDefinition artifact = fixture.artifact();
        Instant expiresAt = Instant.parse("2026-08-02T12:10:00Z");
        ToolCall call = new ToolCall(
                ToolCallId.of("call-1"), fixture.tool().spec().name(), "{}");
        ApprovalRequest request = artifact.approvalRequest(
                RunId.of("logical-run-1"),
                TurnId.of("logical-run-1_turn_1"),
                call,
                expiresAt);
        ApprovalDecision decision = new ApprovalDecision(
                ApprovalDecision.Outcome.APPROVED,
                "reviewer-1",
                "Reviewed exact request",
                expiresAt.minusSeconds(1));

        var command = artifact.approvalCommand(
                new ProcessRunId("process-run-1"),
                "wait-token-1",
                request,
                decision,
                expiresAt.minusSeconds(1),
                "approval-key-1",
                new ProcessActor("reviewer-1"));

        assertThat(command.trigger().nodeId()).isEqualTo("approveToolT0");
        assertThat(command.trigger().event()).isEqualTo("agent.tool.approved");
        assertThat(command.payload()).containsOnlyKeys("approval", "resumedAt");

        ApprovalRequest forged = new ApprovalRequest(
                "approval-forged",
                request.runId(),
                request.turnId(),
                request.call(),
                request.tool(),
                request.policy(),
                request.expiresAt());
        assertThatThrownBy(() -> artifact.approvalCommand(
                        new ProcessRunId("process-run-1"),
                        "wait-token-1",
                        forged,
                        decision,
                        expiresAt.minusSeconds(1),
                        "approval-key-2",
                        new ProcessActor("reviewer-1")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("does not match");
    }

    @Test
    void rejectsAWaitEventThatIsNotTheExactApprovalEvent() {
        DurableAgentDefinition artifact = fixture(RunBudget.defaults()).artifact();

        assertThatThrownBy(() -> artifact.executionContext().mapWaitResult(
                        "approveToolT0",
                        new SegmentExecutionContext.WaitResult(
                                1,
                                "approveToolT0",
                                "agent.tool.changed",
                                Map.of()),
                        Map.of(),
                        Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("agent.tool.approved");
    }

    @Test
    void refusesSessionInputUntilThereIsADistributedSessionContract() {
        DurableAgentDefinition artifact = fixture(RunBudget.defaults()).artifact();
        AgentRequest sessionRequest = request().inSession(
                SessionId.of("session-1"));

        assertThatThrownBy(() -> artifact.startCommand(
                        sessionRequest,
                        RunId.of("run-1"),
                        Instant.parse("2026-08-02T12:00:00Z"),
                        "session-start-key",
                        new ProcessActor("user-1")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Session-bound");
    }

    @Test
    void rejectsMissingDriftedAndReusedBindings() {
        Fixture fixture = fixture(RunBudget.defaults());
        assertThatThrownBy(() -> new DurableAgentDefinition(
                        PROCESS,
                        fixture.agent(),
                        fixture.provider(),
                        List.of(),
                        Set.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Missing Durable binding");

        Tool drifted = Tool.builder(fixture.tool().spec().name())
                .description("A different contract")
                .effect(Effects.recordedRead())
                .synchronous((invocation, context) -> ToolResult.success("unused"))
                .build();
        DurableToolEffectBinding driftedBinding = toolBinding(
                drifted, new ProcessEffectRef("agent.tool.lookup", "1"));
        assertThatThrownBy(() -> new DurableAgentDefinition(
                        PROCESS,
                        fixture.agent(),
                        fixture.provider(),
                        List.of(driftedBinding),
                        Set.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("contract differs");

        DurableToolEffectBinding reused = toolBinding(
                fixture.tool(), fixture.provider().definition().ref());
        assertThatThrownBy(() -> new DurableAgentDefinition(
                        PROCESS,
                        fixture.agent(),
                        fixture.provider(),
                        List.of(reused),
                        Set.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Effect ref is reused");
    }

    @Test
    void budgetIsPartOfTheFrozenProviderAndArtifactContract() {
        Fixture small = fixture(RunBudget.builder()
                .maxToolCalls(1)
                .maxExternalWrites(1)
                .maxApprovalRequests(1)
                .build());
        Fixture large = fixture(RunBudget.builder()
                .maxToolCalls(2)
                .maxExternalWrites(1)
                .maxApprovalRequests(1)
                .build());

        assertThat(small.provider().definition().contractDigest())
                .isNotEqualTo(large.provider().definition().contractDigest());
        assertThat(small.artifact().contractDigest())
                .isNotEqualTo(large.artifact().contractDigest());
        assertThat(small.artifact().sourceDigest())
                .isNotEqualTo(large.artifact().sourceDigest());
    }

    @Test
    void invalidSchemasFailBeforeAnArtifactCanBePublished() {
        Tool invalid = Tool.builder("catalog.lookup")
                .description("Looks up a catalog item")
                .inputSchema("{invalid-json")
                .effect(Effects.recordedRead())
                .synchronous((invocation, context) -> ToolResult.success("unused"))
                .build();
        Agent agent = agent(invalid, RunBudget.defaults());
        DurableProviderEffectBinding provider = provider(agent);

        assertThatThrownBy(() -> new DurableAgentDefinition(
                        PROCESS,
                        agent,
                        provider,
                        List.of(toolBinding(
                                invalid,
                                new ProcessEffectRef("agent.tool.lookup", "1"))),
                        Set.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid JSON Schema");
    }

    private static Fixture fixture(RunBudget budget) {
        Tool tool = Tool.builder("catalog.lookup")
                .description("Looks up a catalog item")
                .inputSchema("{\"type\":\"object\"}")
                .effect(Effects.recordedRead()
                        .requiringApproval("catalog.production"))
                .synchronous((invocation, context) -> ToolResult.success("unused"))
                .build();
        Agent agent = agent(tool, budget);
        return new Fixture(
                agent,
                tool,
                provider(agent),
                toolBinding(
                        tool,
                        new ProcessEffectRef("agent.tool.lookup", "1")));
    }

    private static Agent agent(Tool tool, RunBudget budget) {
        return Agent.builder()
                .id("lookup-agent")
                .version("1.0.0")
                .instructions("Look up only the requested catalog item.")
                .model(new UnusedModel())
                .tool(tool)
                .budget(budget)
                .build();
    }

    private static DurableProviderEffectBinding provider(Agent agent) {
        return new DurableProviderEffectBinding(
                new ProcessEffectRef("agent.provider.lookup", "1"),
                agent,
                Duration.ofSeconds(30));
    }

    private static DurableToolEffectBinding toolBinding(
            Tool tool, ProcessEffectRef ref) {
        return new DurableToolEffectBinding(
                ref,
                tool,
                new EffectRetryDefinition(
                        3, 0, Duration.ofMinutes(2), Duration.ofSeconds(1)),
                (invocation, context) -> ToolResult.success("unused"));
    }

    private static AgentRequest request() {
        return new AgentRequest(
                List.of(AgentMessage.user(
                        MessageId.of("user-1"), "Look up item 1")),
                Optional.empty(),
                Map.of("tenant", "tenant-1"));
    }

    private record Fixture(
            Agent agent,
            Tool tool,
            DurableProviderEffectBinding provider,
            DurableToolEffectBinding toolBinding) {

        private DurableAgentDefinition artifact() {
            return new DurableAgentDefinition(
                    PROCESS,
                    agent,
                    provider,
                    List.of(toolBinding),
                    Set.of());
        }
    }

    private static final class UnusedModel implements AgentModel {

        @Override
        public String id() {
            return "unused-model";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.toolCallingModel();
        }

        @Override
        public CompletionStage<ModelResponse> generate(
                ModelRequest request,
                ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            throw new AssertionError("Definition construction must not call the model");
        }
    }
}
