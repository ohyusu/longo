package io.github.ohyusu.longo.testkit;

import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.core.causal.AgentTranscript;
import io.github.ohyusu.longo.harness.session.InMemorySessionStore;
import io.github.ohyusu.longo.harness.session.SessionAgentRunner;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class ToolResultSessionConformanceTest {
    @Test
    void completionReadIsNotParallelizedAndPreservesStructuredEvidenceBesideItsText() {
        var payload = ToolResultPayload.of(List.of(new ToolResultPayload.Text("completed "),
                        new ToolResultPayload.Text("by tool")), Optional.of("{\"id\":1}"));
        ToolResult observed =
                ToolResult.of(ToolResult.Outcome.SUCCEEDED, ToolResult.Disposition.CONTINUE, payload, "", Map.of());
        AtomicInteger firstCalls = new AtomicInteger();
        AtomicInteger laterReads = new AtomicInteger();
        Tool first = Tool
            .builder("first")
            .description("Completing read")
            .effect(EffectKind.READ_ONLY)
            .outputSchema("{\"type\":\"object\",\"required\":[\"id\"]}")
            .completesRun()
            .synchronous((invocation, context) -> {
                firstCalls.incrementAndGet();
                return observed;
            })
            .build();
        Tool later = Tool
            .builder("later")
            .description("Must not start beside the completion")
            .effect(EffectKind.READ_ONLY)
            .synchronous((invocation, context) -> {
                laterReads.incrementAndGet();
                return ToolResult.success("later");
            })
            .build();
        var model = new ScriptedModel("model")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("calls"), "",
                    List.of(new ToolCall(ToolCallId.of("first-call"), "first", "{}"),
                            new ToolCall(ToolCallId.of("later-call"), "later", "{}")))));
        var agent = Agent
            .builder()
            .id("completing-read")
            .instructions("Use the result")
            .model(model)
            .tool(first)
            .tool(later)
            .build();
        var store = new InMemorySessionStore();
        var session = SessionId.of("completion-read");
        var options = AgentRunnerOptions.builder().parallelReadOnlyTools(Set.of("first", "later")).build();
        try (var runner = new SessionAgentRunner(session, store, options)) {
            var result = runner.run(agent, AgentRequest.text("finish"));
            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(result.text()).isEqualTo("completed by tool");
            assertThat(result.structuredOutput()).isEmpty();
            assertThat(firstCalls).hasValue(1);
            assertThat(laterReads).hasValue(0);
            assertThat(model.requests()).hasSize(1);
            var toolMessages = result
                .messages()
                .stream()
                .filter(message -> message.role() == MessageRole.TOOL)
                .toList();
            assertThat(toolMessages.get(0).toolResultPayload()).contains(payload);
            assertThat(toolMessages.get(0).toolResult().orElseThrow().admission()).isEqualTo(
                    ToolResult.ResultAdmission.ACCEPTED);
            assertThat(toolMessages.get(1).toolResult().orElseThrow().errorCode()).isEqualTo("TOOL_BATCH_SKIPPED");
            AgentTranscript.persisted(result.messages());
        }
    }

    @ParameterizedTest
    @EnumSource(ToolResult.Outcome.class)
    void resourceBearingTerminalResultsPreserveObservationAndCloseThePersistedBatch(ToolResult.Outcome outcome) {
        var payload = ToolResultPayload.of(List.of(new ToolResultPayload.Text("Observed result"),
                        new ToolResultPayload.Resource(ResourceDescriptor.embedded("image/png", new byte[] {1, 2, 3}))),
                Optional.empty());
        ToolResult observed = ToolResult.of(outcome,
                outcome == ToolResult.Outcome.SUCCEEDED ? ToolResult.Disposition.CONTINUE : ToolResult.Disposition.STOP,
                payload, outcome == ToolResult.Outcome.SUCCEEDED ? "" : "OBSERVED_STOP", Map.of());
        AtomicInteger firstCalls = new AtomicInteger();
        AtomicInteger laterWrites = new AtomicInteger();
        Tool first = Tool
            .builder("first")
            .description("Returns the observed outcome")
            .effect(EffectKind.WRITE)
            .completesRun()
            .synchronous((invocation, context) -> {
                firstCalls.incrementAndGet();
                return observed;
            })
            .build();
        Tool later = Tool
            .builder("later")
            .description("Must not run")
            .effect(EffectKind.WRITE)
            .synchronous((invocation, context) -> {
                laterWrites.incrementAndGet();
                return ToolResult.success("later");
            })
            .build();
        var model = new ScriptedModel("model")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("tools"), "",
                    List.of(new ToolCall(ToolCallId.of("first-call"), "first", "{}"),
                            new ToolCall(ToolCallId.of("later-call"), "later", "{}")))))
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("resumed"), "continued", List.of())));
        var agent = Agent
            .builder()
            .id("result-contract")
            .instructions("Use the exact Tool results")
            .model(model)
            .tool(first)
            .tool(later)
            .build();
        var store = new InMemorySessionStore();
        var sessionId = SessionId.of("tool-result-session");
        try (var runner = new SessionAgentRunner(sessionId, store, AgentRunnerOptions.defaults())) {
            var result = runner.run(agent, AgentRequest.text("start"));
            assertThat(result.termination())
                .isEqualTo(
                        outcome == ToolResult.Outcome.UNKNOWN ? RunTermination.TOOL_OUTCOME_UNKNOWN : RunTermination.TOOL_FAILURE);
            assertThat(result.terminalFailure().orElseThrow().reasonCode())
                .isEqualTo(outcome == ToolResult.Outcome.SUCCEEDED ? "TOOL_COMPLETION_NON_TEXT" : "OBSERVED_STOP");
            AgentTranscript.persisted(result.messages());
            List<SessionEntry> entries =
                    store.page(SessionCursor.start(sessionId), 100).toCompletableFuture().join().entries();
            List<AgentMessage> results =
                    entries
                .stream()
                .map(SessionEntry::message)
                .filter(message -> message.role() == MessageRole.TOOL)
                .toList();
            assertThat(results).hasSize(2);
            assertThat(results.get(0).toolResultPayload()).contains(payload);
            assertThat(results.get(0).toolResult().orElseThrow().outcome()).isEqualTo(outcome);
            assertThat(results.get(1).toolResult().orElseThrow().errorCode()).isEqualTo("TOOL_BATCH_SKIPPED");
            var transcript = new ArrayList<AgentMessage>();
            transcript.add(AgentMessage.system(MessageId.of("session-system"), agent.instructions()));
            entries.stream().map(SessionEntry::message).forEach(transcript::add);
            AgentTranscript.persisted(transcript);
            assertThat(firstCalls).hasValue(1);
            assertThat(laterWrites).hasValue(0);
            assertThat(model.requests()).hasSize(1);
            // Continuing the closed Session must not manufacture an interrupted
            // dispatch or lose the exact UNKNOWN/known-failure observation.
            var continued = runner.run(agent, AgentRequest.text("continue"));
            assertThat(continued.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(firstCalls).hasValue(1);
            assertThat(laterWrites).hasValue(0);
            assertThat(store.page(SessionCursor.start(sessionId), 100).toCompletableFuture().join().entries())
                .noneSatisfy(entry -> assertThat(entry.metadata()).containsValue("recovery-interrupted"));
        }
    }
}
