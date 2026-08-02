package com.alibaba.compileflow.agent.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.ToolCallId;
import com.alibaba.compileflow.agent.api.internal.AgentTranscript;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.tool.ToolCall;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AgentTranscriptTest {

    @Test
    void acceptsOneCompleteOrderedToolBatch() {
        ToolCall first = call("call-1");
        ToolCall second = call("call-2");
        List<AgentMessage> messages = List.of(
                AgentMessage.system(id("system"), "System"),
                AgentMessage.user(id("user"), "Use tools"),
                AgentMessage.assistant(id("assistant"), "", List.of(first, second)),
                AgentMessage.tool(id("tool-1"), first.id(), "one"),
                AgentMessage.tool(id("tool-2"), second.id(), "two"));

        AgentTranscript.Identity identity = AgentTranscript.persisted(messages);

        assertThat(identity.messageIds()).hasSize(5);
        assertThat(identity.toolCallIds())
                .containsExactlyInAnyOrder(first.id(), second.id());
    }

    @Test
    void rejectsOutOfOrderToolResults() {
        ToolCall first = call("call-1");
        ToolCall second = call("call-2");
        List<AgentMessage> messages = List.of(
                AgentMessage.system(id("system"), "System"),
                AgentMessage.assistant(id("assistant"), "", List.of(first, second)),
                AgentMessage.tool(id("tool-2"), second.id(), "two"),
                AgentMessage.tool(id("tool-1"), first.id(), "one"));

        assertThatThrownBy(() -> AgentTranscript.persisted(messages))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("out of order");
    }

    @Test
    void contextIsAllowedOnlyInTheEffectiveProviderView() {
        List<AgentMessage> messages = List.of(
                AgentMessage.system(id("system"), "System"),
                AgentMessage.context(
                        id("context"), "Ephemeral", Map.of("source", "test")),
                AgentMessage.user(id("user"), "Question"));

        AgentTranscript.effectiveModelContext(messages);
        assertThatThrownBy(() -> AgentTranscript.persisted(messages))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("CONTEXT");
    }

    @Test
    void rejectsDuplicateMessageAndHistoricalToolCallIdentities() {
        ToolCall first = call("call-1");
        List<AgentMessage> duplicateMessage = List.of(
                AgentMessage.system(id("same"), "System"),
                AgentMessage.user(id("same"), "Question"));
        List<AgentMessage> duplicateCall = List.of(
                AgentMessage.system(id("system"), "System"),
                AgentMessage.assistant(id("assistant-1"), "", List.of(first)),
                AgentMessage.tool(id("tool-1"), first.id(), "one"),
                AgentMessage.assistant(
                        id("assistant-2"), "", List.of(call("call-1"))),
                AgentMessage.tool(id("tool-2"), first.id(), "two"));

        assertThatThrownBy(() -> AgentTranscript.persisted(duplicateMessage))
                .hasMessageContaining("Duplicate message ID");
        assertThatThrownBy(() -> AgentTranscript.persisted(duplicateCall))
                .hasMessageContaining("Duplicate historical tool call ID");
    }

    @Test
    void rejectsTranscriptEndingWithAnUnresolvedToolCall() {
        List<AgentMessage> messages = List.of(
                AgentMessage.system(id("system"), "System"),
                AgentMessage.assistant(
                        id("assistant"), "", List.of(call("call-1"))));

        assertThatThrownBy(() -> AgentTranscript.persisted(messages))
                .hasMessageContaining("unresolved tool calls");
        assertThat(AgentTranscript.inFlight(messages).pendingToolCallIds())
                .containsExactly(ToolCallId.of("call-1"));
    }

    private static ToolCall call(String id) {
        return new ToolCall(ToolCallId.of(id), "lookup", "{}");
    }

    private static MessageId id(String value) {
        return MessageId.of(value);
    }
}
