package io.github.ohyusu.longo.durable;

import io.github.ohyusu.longo.durable.DurableAgentInvocationHistory;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DurableAgentInvocationHistoryTest {
    @Test
    void rejectsOpenToolBatchesAndNonCausalRoles() {
        var call = new ToolCall(ToolCallId.of("pending"), "lookup", "{}");
        var open = AgentMessage.assistant(MessageId.of("plan"), "", List.of(call));
        assertThatThrownBy(() -> new DurableAgentInvocationHistory(SessionId.of("s"), 1, List.of(open)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("unresolved tool calls");
        assertThatThrownBy(() -> new DurableAgentInvocationHistory(SessionId.of("s"), 1,
                List.of(AgentMessage.system(MessageId.of("other-system"), "Different authority"))))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("non-causal role");
    }

    @Test
    void freezesMessagesAndDoesNotConfuseFactPositionsWithMessageCounts() {
        var messages = new ArrayList<>(List.of(AgentMessage.user(MessageId.of("a"), "First"),
                AgentMessage.user(MessageId.of("b"), "Second")));
        var history = new DurableAgentInvocationHistory(SessionId.of("s"), 1, messages);
        messages.clear();
        assertThat(history.messages()).hasSize(2);
        assertThat(history.descriptor().initialHistoryMessageCount()).isEqualTo(2);
        assertThat(history.descriptor().snapshotHead()).isEqualTo(1);
        assertThatThrownBy(() -> history.messages().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void rejectsInvalidSnapshotAndMessageBounds() {
        for (long head : List.of(-1L, Long.MAX_VALUE)) {
            assertThatThrownBy(() -> new DurableAgentInvocationHistory(SessionId.of("s"), head, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new DurableAgentInvocationHistory.Descriptor("s", 1, 65_537))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DurableAgentInvocationHistory(SessionId.of("s"), 0,
                List.of(AgentMessage.user(MessageId.of("a"), "Unexpected history"))))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
