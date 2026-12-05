package io.github.ohyusu.longo.core.causal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AgentTranscriptTest {
    @Test
    void acceptsOneCompleteOrderedToolBatch() {
        ToolCall first = call("call-1");
        ToolCall second = call("call-2");
        List<AgentMessage> messages = List.of(AgentMessage.system(id("system"), "System"),
                AgentMessage.user(id("user"), "Use tools"),
                AgentMessage.assistant(id("assistant"), "", List.of(first, second)), tool("tool-1", first, "one"),
                tool("tool-2", second, "two"));

        AgentTranscript.Identity identity = AgentTranscript.persisted(messages);

        assertThat(identity.messageIds()).hasSize(5);
        assertThat(identity.toolCallIds()).containsExactlyInAnyOrder(first.id(), second.id());
    }

    @Test
    void rejectsOutOfOrderToolResults() {
        ToolCall first = call("call-1");
        ToolCall second = call("call-2");
        List<AgentMessage> messages = List.of(AgentMessage.system(id("system"), "System"),
                AgentMessage.assistant(id("assistant"), "", List.of(first, second)), tool("tool-2", second, "two"),
                tool("tool-1", first, "one"));

        assertThatThrownBy(() -> AgentTranscript.persisted(messages))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("out of order");
    }

    @Test
    void contextIsAllowedOnlyInTheEffectiveProviderView() {
        List<AgentMessage> messages = List.of(AgentMessage.system(id("system"), "System"),
                AgentMessage.context(id("context"), "Ephemeral", Map.of("source", "test")),
                AgentMessage.user(id("user"), "Question"));

        AgentTranscript.effectiveModelContext(messages);
        assertThatThrownBy(() -> AgentTranscript.persisted(messages))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("CONTEXT");
    }

    @Test
    void rejectsDuplicateMessageAndHistoricalToolCallIdentities() {
        ToolCall first = call("call-1");
        List<AgentMessage> duplicateMessage =
                List.of(AgentMessage.system(id("same"), "System"), AgentMessage.user(id("same"), "Question"));
        List<AgentMessage> duplicateCall = List.of(AgentMessage.system(id("system"), "System"),
                AgentMessage.assistant(id("assistant-1"), "", List.of(first)), tool("tool-1", first, "one"),
                AgentMessage.assistant(id("assistant-2"), "", List.of(call("call-1"))), tool("tool-2", first, "two"));

        assertThatThrownBy(() -> AgentTranscript.persisted(duplicateMessage)).hasMessageContaining(
                "Duplicate message ID");
        assertThatThrownBy(() -> AgentTranscript.persisted(duplicateCall))
            .hasMessageContaining("Duplicate historical tool call ID");
    }

    @Test
    void rejectsTranscriptEndingWithAnUnresolvedToolCall() {
        List<AgentMessage> messages = List.of(AgentMessage.system(id("system"), "System"),
                AgentMessage.assistant(id("assistant"), "", List.of(call("call-1"))));

        assertThatThrownBy(() -> AgentTranscript.persisted(messages)).hasMessageContaining("unresolved tool calls");
        assertThat(AgentTranscript.inFlight(messages).pendingToolCallIds()).containsExactly(ToolCallId.of("call-1"));
    }

    private static ToolCall call(String id) {
        return new ToolCall(ToolCallId.of(id), "lookup", "{}");
    }

    @Test
    void historySelectsTheLargestClosedUniqueSuffixWithoutChangingOriginalMessages() {
        ToolCall shared = call("shared");
        ToolCall other = call("other");
        List<AgentMessage> history = List.of(AgentMessage.user(id("old_user"), "Before"),
                AgentMessage.assistant(id("old_call"), "", List.of(shared, other)),
                tool("old_shared", shared, "one"), tool("old_other", other, "two"),
                AgentMessage.assistant(id("old_final"), "Earlier answer", List.of()),
                AgentMessage.user(id("new_user"), "After"),
                AgentMessage.assistant(id("new_call"), "", List.of(shared)),
                tool("new_result", shared, "three"), AgentMessage.assistant(id("new_final"), "Done", List.of()));
        assertThat(AgentTranscript.closedHistorySuffix(history, 20)).containsExactlyElementsOf(history.subList(4, 9));
        assertThat(AgentTranscript.closedHistorySuffix(history, 5)).containsExactlyElementsOf(history.subList(4, 9));
        assertThat(AgentTranscript.closedHistorySuffix(history, 4)).containsExactlyElementsOf(history.subList(5, 9));
        assertThat(AgentTranscript.closedHistorySuffix(history, 3)).containsExactlyElementsOf(history.subList(6, 9));
        assertThat(AgentTranscript.closedHistorySuffix(history, 2)).containsExactly(history.get(8));
        assertThat(AgentTranscript.closedHistorySuffix(history, 0)).isEmpty();
        assertThat(history).hasSize(9);
        assertThat(history.get(1).toolCalls()).containsExactly(shared, other);
        assertThatThrownBy(() -> AgentTranscript.closedHistorySuffix(history, -1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void historyRejectsDuplicateMessagesBeforeDiscardingTheirPrefix() {
        var first = AgentMessage.user(id("repeated_message"), "One");
        var second = AgentMessage.user(first.id(), "Two");
        var answer = AgentMessage.assistant(id("answer"), "Done", List.of());
        assertThatThrownBy(() -> AgentTranscript.closedHistorySuffix(List.of(first, second, answer), 1))
                .hasMessageContaining("Duplicate message ID");
    }

    @Test
    void historyCannotHideAnOpenBatchAtARepeatedDeclarationOrAtTheBudgetBoundary() {
        ToolCall shared = call("shared");
        var open = AgentMessage.assistant(id("open"), "", List.of(shared, call("unresolved")));
        var partial = tool("partial", shared, "one");
        var later = AgentMessage.assistant(id("later"), "", List.of(shared));
        assertThatThrownBy(() -> AgentTranscript.closedHistorySuffix(
                List.of(open, partial, later, tool("later_result", shared, "two")), 1))
                .hasMessageContaining("unresolved tool calls");
        assertThatThrownBy(() -> AgentTranscript.closedHistorySuffix(List.of(later), 0))
                .hasMessageContaining("unresolved tool calls");
        assertThatThrownBy(() -> AgentTranscript.closedHistorySuffix(
                List.of(partial, AgentMessage.user(id("after_orphan"), "After")), 1))
                .hasMessageContaining("no pending call");
    }

    @Test
    void historyRejectsNonCausalRolesEvenOutsideItsSelectedSuffix() {
        var user = AgentMessage.user(id("user"), "Question");
        assertThatThrownBy(() -> AgentTranscript.closedHistorySuffix(
                List.of(AgentMessage.system(id("system"), "System"), user), 1))
                .hasMessageContaining("SYSTEM");
        assertThatThrownBy(() -> AgentTranscript.closedHistorySuffix(
                List.of(AgentMessage.context(id("context"), "Temporary", Map.of()), user), 1))
                .hasMessageContaining("CONTEXT");
    }

    @Test
    void historyValidationNeverReservesAnApplicationMessageIdentity() {
        var history = List.of(AgentMessage.user(id("history_validation_0"), "One"),
                AgentMessage.user(id("history_validation_1"), "Two"));
        assertThat(AgentTranscript.closedHistorySuffix(history, 10)).containsExactlyElementsOf(history);
        assertThat(AgentTranscript.closedHistorySuffix(List.of(), 0)).isEmpty();
    }

    @Test
    void overlappingBatchesAreTrimmedWholeAndTheLaterBatchRemainsOrdered() {
        ToolCall a = call("a"), b = call("b"), c = call("c");
        var history = List.of(AgentMessage.assistant(id("earlier"), "", List.of(a, b)),
                tool("earlier_a", a, "A"), tool("earlier_b", b, "B"),
                AgentMessage.assistant(id("later"), "", List.of(b, c)),
                tool("later_b", b, "B again"), tool("later_c", c, "C"));
        assertThat(AgentTranscript.closedHistorySuffix(history, 10)).containsExactlyElementsOf(history.subList(3, 6));
        var duplicateBatch = List.of(AgentMessage.assistant(id("bad_batch"), "", List.of(b, b)),
                tool("bad_b_1", b, "One"), tool("bad_b_2", b, "Two"));
        assertThatThrownBy(() -> AgentTranscript.closedHistorySuffix(duplicateBatch, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void toolResultNameMustMatchItsOriginalCallAtEveryTranscriptBoundary() {
        ToolCall original = call("original-call");
        AgentMessage proposal = AgentMessage.assistant(id("proposal"), "", List.of(original));
        AgentMessage mismatched = AgentMessage.tool(id("result"), original.id(), "completed",
                ToolResultFact.from("another-tool", ToolResult.success("completed")), Map.of());
        List<AgentMessage> transcript = List.of(AgentMessage.system(id("system"), "System"), proposal, mismatched);
        org.junit.jupiter.api.Assertions.assertAll(
                () -> assertThatThrownBy(() -> AgentTranscript.persisted(transcript))
                        .isInstanceOf(IllegalArgumentException.class),
                () -> assertThatThrownBy(() -> AgentTranscript.inFlight(transcript))
                        .isInstanceOf(IllegalArgumentException.class),
                () -> assertThatThrownBy(() -> AgentTranscript.effectiveModelContext(transcript))
                        .isInstanceOf(IllegalArgumentException.class),
                () -> assertThatThrownBy(() -> AgentTranscript.closedHistorySuffix(List.of(proposal, mismatched), 0))
                        .isInstanceOf(IllegalArgumentException.class));
    }

    private static AgentMessage tool(String id, ToolCall call, String content) {
        ToolResult result = ToolResult.success(content);
        return AgentMessage.tool(AgentTranscriptTest.id(id), call.id(), content,
                ToolResultFact.from(call.toolName(), result), Map.of());
    }

    private static MessageId id(String value) {
        return MessageId.of(value);
    }
}
