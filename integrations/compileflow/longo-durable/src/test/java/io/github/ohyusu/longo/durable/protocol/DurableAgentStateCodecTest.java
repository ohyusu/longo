package io.github.ohyusu.longo.durable.protocol;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.core.causal.AgentLoopState;
import io.github.ohyusu.longo.api.tool.ToolCall;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DurableAgentStateCodecTest {
    @Test
    void roundTripsPendingStateWithoutPersistingDerivedIndexes() {
        AgentLoopState state = pendingState();

        Map<String, Object> encoded = DurableAgentStateCodec.encode(state);
        AgentLoopState decoded = DurableAgentStateCodec.decode(encoded, RunLimits.defaults());

        assertThat(decoded.messages()).isEqualTo(state.messages());
        assertThat(decoded.phase()).isEqualTo(AgentLoopState.Phase.TOOLS_PENDING);
        assertThat(decoded.pendingToolCallIds()).containsExactly(ToolCallId.of("call-1"));
        assertThat(encoded).doesNotContainKeys("messageIds", "toolCallIds", "externalWrites", "approvalRequests");
        assertPortable(encoded);
    }

    @Test
    void rejectsSchemaPhaseAndUnknownFieldTampering() {
        Map<String, Object> encoded = DurableAgentStateCodec.encode(pendingState());
        Map<String, Object> version = changed(encoded, "schemaVersion", 3);
        Map<String, Object> phase = changed(encoded, "phase", AgentLoopState.Phase.READY_FOR_PROVIDER.name());
        Map<String, Object> extra = new LinkedHashMap<>(encoded);
        extra.put("runtimeObject", "forbidden");

        assertThatThrownBy(() -> DurableAgentStateCodec.decode(version, RunLimits.defaults()))
            .hasMessageContaining("Unsupported Agent state schema version");
        assertThatThrownBy(() -> DurableAgentStateCodec.decode(phase, RunLimits.defaults()))
            .hasMessageContaining("unresolved ToolCalls");
        assertThatThrownBy(() -> DurableAgentStateCodec.decode(extra, RunLimits.defaults())).hasMessageContaining(
                "exactly");
    }

    @Test
    void revalidatesReservedWorkAgainstCurrentPlanLimits() {
        AgentLoopState reserved = pendingState().reserveToolCalls(RunLimits.defaults());
        RunLimits noTools = RunLimits.builder().maxToolCalls(0).build();

        assertThatThrownBy(() -> DurableAgentStateCodec.decode(DurableAgentStateCodec.encode(reserved), noTools))
            .isInstanceOf(AgentLoopState.Failure.class)
            .hasMessageContaining("Tool call budget");
    }

    private static AgentLoopState pendingState() {
        RunLimits limits = RunLimits.defaults();
        AgentLoopState started = AgentLoopState
            .start(List.of(AgentMessage.system(MessageId.of("system-1"), "System"),
                    AgentMessage.user(MessageId.of("user-1"), "Question")))
            .beginProviderTurn(limits);
        return started.acceptProviderResponse(ModelResponse.completed(AgentMessage.assistant(MessageId.of("assistant-1"),
                        "", List.of(new ToolCall(ToolCallId.of("call-1"), "lookup", "{}")))), limits);
    }

    private static Map<String, Object> changed(Map<String, Object> source, String key, Object value) {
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
            assertThat(value).isInstanceOfAny(String.class, Number.class, Boolean.class);
        }
    }
}
