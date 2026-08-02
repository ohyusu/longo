package com.alibaba.compileflow.agent.durable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.alibaba.compileflow.agent.api.RunBudget;
import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.ToolCallId;
import com.alibaba.compileflow.agent.api.internal.AgentLoopState;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.model.ModelResponse;
import com.alibaba.compileflow.agent.api.model.ModelUsage;
import com.alibaba.compileflow.agent.api.tool.ToolCall;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class DurableAgentStateCodecTest {

    @Test
    void roundTripsAnInFlightToolBatchWithoutStoredDerivedIdentity() {
        AgentLoopState state = pendingState();

        Map<String, Object> encoded = DurableAgentStateCodec.encode(state);
        AgentLoopState decoded = DurableAgentStateCodec.decode(
                encoded, RunBudget.defaults());

        assertThat(decoded.phase()).isEqualTo(AgentLoopState.Phase.TOOLS_PENDING);
        assertThat(decoded.messages()).isEqualTo(state.messages());
        assertThat(decoded.usage()).isEqualTo(state.usage());
        assertThat(decoded.providerTurns()).isEqualTo(1);
        assertThat(decoded.pendingToolCallIds())
                .containsExactly(ToolCallId.of("call-1"));
        assertThat(encoded).doesNotContainKeys("messageIds", "toolCallIds");
        assertPortable(encoded);
    }

    @Test
    void rejectsVersionFieldAndPhaseTampering() {
        Map<String, Object> encoded = DurableAgentStateCodec.encode(pendingState());
        Map<String, Object> wrongVersion = changed(
                encoded, "schemaVersion", 2);
        Map<String, Object> wrongPhase = changed(
                encoded, "phase", AgentLoopState.Phase.READY_FOR_PROVIDER.name());
        Map<String, Object> floatingCounter = changed(
                encoded, "toolCalls", 0.0d);
        Map<String, Object> extra = new LinkedHashMap<>(encoded);
        extra.put("internalState", "must-not-pass");

        assertThatThrownBy(() -> DurableAgentStateCodec.decode(
                        wrongVersion, RunBudget.defaults()))
                .hasMessageContaining("Unsupported Agent state schema version");
        assertThatThrownBy(() -> DurableAgentStateCodec.decode(
                        wrongPhase, RunBudget.defaults()))
                .hasMessageContaining("unresolved ToolCalls");
        assertThatThrownBy(() -> DurableAgentStateCodec.decode(
                        floatingCounter, RunBudget.defaults()))
                .hasMessageContaining("must not be floating point");
        assertThatThrownBy(() -> DurableAgentStateCodec.decode(
                        extra, RunBudget.defaults()))
                .hasMessageContaining("exactly");
    }

    @Test
    void rejectsCounterInvariantsBeforeStateCanResume() {
        Map<String, Object> encoded = DurableAgentStateCodec.encode(pendingState());
        Map<String, Object> impossibleWrites = changed(
                changed(encoded, "toolCalls", 0), "externalWrites", 1);

        assertThatThrownBy(() -> DurableAgentStateCodec.decode(
                        impossibleWrites, RunBudget.defaults()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cannot exceed tool calls");
    }

    private static AgentLoopState pendingState() {
        RunBudget budget = RunBudget.defaults();
        AgentLoopState state = AgentLoopState.start(List.of(
                        AgentMessage.system(
                                MessageId.of("system-1"), "System"),
                        AgentMessage.user(
                                MessageId.of("user-1"), "Question")))
                .beginProviderTurn(budget);
        ModelResponse response = new ModelResponse(
                AgentMessage.assistant(
                        MessageId.of("assistant-1"),
                        "",
                        List.of(new ToolCall(
                                ToolCallId.of("call-1"), "lookup", "{}"))),
                Optional.of("provider-1"),
                "tool_calls",
                ModelUsage.tokens(3, 2),
                Map.of("provider", "test"));
        AgentLoopState.RecordedResponse recorded =
                state.recordProviderResponse(response);
        AgentLoopState.AccountedResponse accounted =
                recorded.accountOutput(budget);
        accounted.enforceBudget(budget);
        return accounted.admit();
    }

    private static Map<String, Object> changed(
            Map<String, Object> source, String key, Object value) {
        Map<String, Object> changed = new LinkedHashMap<>(source);
        changed.put(key, value);
        return Map.copyOf(changed);
    }

    private static void assertPortable(Object value) {
        if (value instanceof Map<?, ?> map) {
            map.forEach((key, item) -> {
                assertThat(key).isInstanceOf(String.class);
                assertPortable(item);
            });
        } else if (value instanceof List<?> list) {
            list.forEach(DurableAgentStateCodecTest::assertPortable);
        } else {
            assertThat(value).isInstanceOfAny(
                    String.class,
                    Number.class,
                    Boolean.class);
        }
    }
}
