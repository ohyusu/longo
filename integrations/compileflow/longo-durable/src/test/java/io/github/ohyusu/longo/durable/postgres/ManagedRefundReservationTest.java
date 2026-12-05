package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.protocol.DurableAgentOutcome;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.core.causal.AgentLoopState;
import io.github.ohyusu.longo.durable.DurableAgentInvocationHistory;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.durable.protocol.DurableAgentInteractions;
import io.github.ohyusu.longo.protocol.runtime.AgentRunLimitsCodec;
import io.github.ohyusu.longo.durable.protocol.DurableAgentStateCodec;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Pure reservation-boundary negative cases. These synthetic frames do not establish native admission.
 */
class ManagedRefundReservationTest {
    private static final ToolCall FIRST = new ToolCall(ToolCallId.of("first"), "refund", "{\"orderId\":\"one\"}");
    private static final ToolCall SECOND =
            new ToolCall(ToolCallId.of("second"), "refund", "{\"orderId\":" + "\"two\"}");

    @Test
    void acceptsTheExactMemberOfAnAlreadyReservedBatch() {
        DurableAgentFrame frame = frame(2, 2, 0, List.of(FIRST, SECOND));
        assertThatCode(() -> PostgresManagedRefundRuntime.validateReservation(frame, FIRST)).doesNotThrowAnyException();
        assertThatCode(() -> PostgresManagedRefundRuntime.validateReservation(frame, FIRST)).doesNotThrowAnyException();
    }

    @Test
    void rejectsTheBatchBeforeItsToolUnitsHaveBeenReserved() {
        assertThatThrownBy(() -> PostgresManagedRefundRuntime.validateReservation(frame(1, 2, 0, List.of(FIRST, SECOND)),
                FIRST))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("reservation");
    }

    @Test
    void rejectsReservedCountBeyondTheOriginalRunLimit() {
        assertThatThrownBy(() -> PostgresManagedRefundRuntime.validateReservation(frame(3, 2, 0, List.of(FIRST)), FIRST))
            .isInstanceOf(RuntimeException.class);
    }

    @Test
    void rejectsAnotherMemberAtTheWrongAdmissionIndex() {
        assertThatThrownBy(() -> PostgresManagedRefundRuntime.validateReservation(frame(2, 2, 0, List.of(FIRST, SECOND)),
                SECOND))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("admission");
    }

    @Test
    void rejectsAnUnreservedCallEvenWhenTheTotalCountWouldPermitIt() {
        var stranger = new ToolCall(ToolCallId.of("stranger"), "refund", FIRST.input().raw());
        assertThatThrownBy(() -> PostgresManagedRefundRuntime.validateReservation(frame(2, 2, 0, List.of(FIRST, SECOND)),
                stranger))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("batch member");
    }

    @Test
    void rejectsChangedInputForTheSameOriginalCallIdentity() {
        var changed = new ToolCall(FIRST.id(), FIRST.toolName(), "{\"orderId\":\"different\"}");
        assertThatThrownBy(() -> PostgresManagedRefundRuntime.validateReservation(frame(1, 2, 0, List.of(FIRST)),
                changed))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("batch member");
    }

    private static DurableAgentFrame frame(int reserved, int maximum, int index, List<ToolCall> calls) {
        var limits = RunLimits.builder().maxToolCalls(maximum).build();
        var state = AgentLoopState.restore(List.of(AgentMessage.system(MessageId.of("system"),
                                "Execute approved refunds"), AgentMessage.user(MessageId.of("user"), "refund"),
                        AgentMessage.assistant(MessageId.of("batch"), "", calls)), ModelUsage.zero(), 1, reserved, 0,
                AgentLoopState.Phase.TOOLS_PENDING);
        return new DurableAgentFrame(DurableAgentFrame.SCHEMA_VERSION, "a".repeat(64),
                DurableAgentStateCodec.encode(state), "00000000-0000-0000-0000-000000000001",
                "2026-10-25T00:05:00.000000Z", AgentRunLimitsCodec.encode(limits), Map.of(), Map.of(), Map.of(),
                Map.of(), Map.of(), false, false, index, Map.of(), 0, Map.of(), Map.of(), List.of(),
                DurableAgentOutcome.active(),
                new DurableAgentInvocationHistory.Descriptor("session", 0, 0), "2026-10-25T00:00:00.000000Z",
                new DurableAgentInteractions(0, Map.of()));
    }
}
