package io.github.ohyusu.longo.core.causal;

import java.util.Objects;
import java.util.ArrayList;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.tool.ToolCall;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Authoritative transcript shape and identity rules shared by runners.
 * Public only for sibling artifacts; not an application extension point.
 */
public final class AgentTranscript {
    private AgentTranscript() {
    }

    /**
     * Validates persisted history, which must not contain ephemeral context.
     *
     * @param messages complete persisted transcript
     * @return identities consumed by the transcript
     */
    public static Identity persisted(List<AgentMessage> messages) {
        State state = analyze(messages, false);
        if (!state.pendingToolCallIds().isEmpty()) {
            throw new IllegalArgumentException("Transcript ends with unresolved tool calls");
        }
        return state.identity();
    }

    /**
     * Validates one effective Provider request, including ephemeral context.
     *
     * @param messages effective Provider context
     */
    public static void effectiveModelContext(List<AgentMessage> messages) {
        State state = analyze(messages, true);
        if (!state.pendingToolCallIds().isEmpty()) {
            throw new IllegalArgumentException("Transcript ends with unresolved tool calls");
        }
    }

    /**
     * Validates an in-flight runner transcript. Its only open shape may be the
     * ordered ToolCall batch on the final assistant message.
     *
     * @param messages in-flight transcript
     * @return validated identity and unresolved tail state
     */
    public static State inFlight(List<AgentMessage> messages) {
        return analyze(messages, false);
    }

    /**
     * Selects the largest closed history suffix within the message budget whose raw
     * ToolCall identifiers are unique in one Provider input. Every supplied message
     * is validated before selection; neither an orphan result nor an unresolved
     * batch may be hidden by the budget or an earlier repeated call identifier.
     *
     * <p>The source owner must first verify Run provenance and reject duplicate call
     * identifiers declared by the same Run. This method has no Run identities and
     * permits identifier reuse only between otherwise closed message groups. A
     * partial leading Tool group may be removed only by a source owner that knows
     * its read began inside a bounded history window.</p>
     *
     * @param messages loaded causal history without SYSTEM or CONTEXT messages
     * @param maximumMessages nonnegative maximum size of the selected suffix
     * @return immutable suffix retaining original message identities and contents
     */
    public static List<AgentMessage> closedHistorySuffix(List<AgentMessage> messages, int maximumMessages) {
        if (maximumMessages < 0) {
            throw new IllegalArgumentException("History message bound must not be negative");
        }
        List<AgentMessage> history = List.copyOf(messages);
        Set<MessageId> messageIds = new HashSet<>();
        for (AgentMessage message : history) {
            if (!messageIds.add(message.id())) {
                throw new IllegalArgumentException("Duplicate message ID: " + message.id().value());
            }
            if (message.role() == MessageRole.SYSTEM || message.role() == MessageRole.CONTEXT) {
                throw new IllegalArgumentException("History cannot contain " + message.role() + " messages");
            }
        }
        MessageId validationId;
        int suffix = 0;
        do {
            validationId = MessageId.of("history_validation_" + suffix++);
        } while (messageIds.contains(validationId));
        Set<ToolCallId> segmentCalls = new HashSet<>();
        int segmentStart = 0;
        for (int index = 0; index < history.size(); index++) {
            List<ToolCall> calls = history.get(index).toolCalls();
            if (calls.stream().map(ToolCall::id).anyMatch(segmentCalls::contains)) {
                validateHistorySegment(history.subList(segmentStart, index), validationId);
                segmentStart = index;
                segmentCalls = new HashSet<>();
            }
            for (ToolCall call : calls) {
                segmentCalls.add(call.id());
            }
        }
        validateHistorySegment(history.subList(segmentStart, history.size()), validationId);

        int selectedStart = Math.max(0, history.size() - maximumMessages);
        while (selectedStart < history.size() && history.get(selectedStart).role() == MessageRole.TOOL) {
            selectedStart++;
        }
        Set<ToolCallId> selectedCalls = new HashSet<>();
        for (int index = history.size() - 1; index >= selectedStart; index--) {
            List<ToolCall> calls = history.get(index).toolCalls();
            if (calls.stream().anyMatch(call -> selectedCalls.contains(call.id()))) {
                selectedStart = index + calls.size() + 1;
                break;
            }
            calls.forEach(call -> selectedCalls.add(call.id()));
        }
        return List.copyOf(history.subList(selectedStart, history.size()));
    }

    private static void validateHistorySegment(List<AgentMessage> messages, MessageId validationId) {
        if (messages.isEmpty()) {
            return;
        }
        List<AgentMessage> transcript = new ArrayList<>(messages.size() + 1);
        transcript.add(AgentMessage.system(validationId, "History validation"));
        transcript.addAll(messages);
        persisted(transcript);
    }

    private static State analyze(List<AgentMessage> messages, boolean allowContext) {
        if (messages.isEmpty()) {
            throw new IllegalArgumentException("Transcript must not be empty");
        }
        Set<MessageId> messageIds = new HashSet<>();
        Set<ToolCallId> knownCalls = new HashSet<>();
        Map<ToolCallId, String> pendingCalls = new LinkedHashMap<>();
        for (int index = 0; index < messages.size(); index++) {
            AgentMessage message = messages.get(index);
            if (index == 0 && message.role() != MessageRole.SYSTEM) {
                throw new IllegalArgumentException("Transcript must start with the runtime system message");
            }
            if (index > 0
                    && (message.role() == MessageRole.SYSTEM || (!allowContext && message.role() == MessageRole.CONTEXT))) {
                throw new IllegalArgumentException("Transcript cannot contain " + message.role() + " messages");
            }
            if (!messageIds.add(message.id())) {
                throw new IllegalArgumentException("Duplicate message ID: " + message.id().value());
            }
            if (message.role() == MessageRole.TOOL) {
                ToolCallId responseTo = message.inResponseTo().orElseThrow();
                ToolCallId expected = pendingCalls.isEmpty() ? null : pendingCalls.keySet().iterator().next();
                if (!responseTo.equals(expected)) {
                    throw new IllegalArgumentException(
                            "Tool result is out of order or has no pending call: " + responseTo.value());
                }
                if (!message.toolResult().orElseThrow().toolName().equals(pendingCalls.get(responseTo))) {
                    throw new IllegalArgumentException(
                            "Tool result names a different Tool than its pending call: " + responseTo.value());
                }
                pendingCalls.remove(responseTo);
                continue;
            }
            if (!pendingCalls.isEmpty()) {
                throw new IllegalArgumentException("Non-tool message appears before all tool results");
            }
            for (ToolCall call : message.toolCalls()) {
                if (!knownCalls.add(call.id())) {
                    throw new IllegalArgumentException("Duplicate historical tool call ID: " + call.id().value());
                }
                pendingCalls.put(call.id(), call.toolName());
            }
        }
        return new State(new Identity(messageIds, knownCalls), List.copyOf(pendingCalls.keySet()));
    }

    /**
     * Immutable identities already consumed by one complete transcript.
     *
     * @param messageIds consumed message identifiers
     * @param toolCallIds consumed ToolCall identifiers
     */
    public record Identity(Set<MessageId> messageIds, Set<ToolCallId> toolCallIds) {
        /**
         * Copies transcript identities into immutable sets.
         *
         * @param messageIds consumed message identifiers
         * @param toolCallIds consumed ToolCall identifiers
         */
        public Identity {
            messageIds = Set.copyOf(messageIds);
            toolCallIds = Set.copyOf(toolCallIds);
        }
    }

    /**
     * Identity plus the exact unresolved tail of an in-flight transcript.
     *
     * @param identity consumed transcript identities
     * @param pendingToolCallIds unresolved ToolCall identifiers in Provider order
     */
    public record State(Identity identity, List<ToolCallId> pendingToolCallIds) {
        /**
         * Validates and copies one analyzed transcript state.
         *
         * @param identity consumed transcript identities
         * @param pendingToolCallIds unresolved ToolCall identifiers in Provider order
         */
        public State {
            identity = Objects.requireNonNull(identity, "identity");
            pendingToolCallIds = List.copyOf(pendingToolCallIds);
        }
    }
}
