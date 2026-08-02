package com.alibaba.compileflow.agent.api.internal;

import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.ToolCallId;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.message.MessageRole;
import com.alibaba.compileflow.agent.api.tool.ToolCall;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Authoritative transcript shape and identity rules shared by runners.
 * Public only for sibling artifacts; not an application extension point.
 */
public final class AgentTranscript {

    private AgentTranscript() {
    }

    /** Validates persisted history, which must not contain ephemeral context. */
    public static Identity persisted(List<AgentMessage> messages) {
        State state = analyze(messages, false);
        if (!state.pendingToolCallIds().isEmpty()) {
            throw new IllegalArgumentException(
                    "Transcript ends with unresolved tool calls");
        }
        return state.identity();
    }

    /** Validates one effective Provider request, including ephemeral context. */
    public static void effectiveModelContext(List<AgentMessage> messages) {
        State state = analyze(messages, true);
        if (!state.pendingToolCallIds().isEmpty()) {
            throw new IllegalArgumentException(
                    "Transcript ends with unresolved tool calls");
        }
    }

    /**
     * Validates an in-flight runner transcript. Its only open shape may be the
     * ordered ToolCall batch on the final assistant message.
     */
    public static State inFlight(List<AgentMessage> messages) {
        return analyze(messages, false);
    }

    private static State analyze(
            List<AgentMessage> messages, boolean allowContext) {
        if (messages.isEmpty()) {
            throw new IllegalArgumentException("Transcript must not be empty");
        }
        Set<MessageId> messageIds = new HashSet<>();
        Set<ToolCallId> knownCalls = new HashSet<>();
        Set<ToolCallId> pendingCalls = new LinkedHashSet<>();
        for (int index = 0; index < messages.size(); index++) {
            AgentMessage message = messages.get(index);
            if (index == 0 && message.role() != MessageRole.SYSTEM) {
                throw new IllegalArgumentException(
                        "Transcript must start with the runtime system message");
            }
            if (index > 0 && (message.role() == MessageRole.SYSTEM
                    || (!allowContext
                    && message.role() == MessageRole.CONTEXT))) {
                throw new IllegalArgumentException(
                        "Transcript cannot contain "
                                + message.role() + " messages");
            }
            if (!messageIds.add(message.id())) {
                throw new IllegalArgumentException(
                        "Duplicate message ID: " + message.id().value());
            }
            if (message.role() == MessageRole.TOOL) {
                ToolCallId responseTo = message.inResponseTo().orElseThrow();
                ToolCallId expected = pendingCalls.isEmpty()
                        ? null
                        : pendingCalls.iterator().next();
                if (!responseTo.equals(expected)) {
                    throw new IllegalArgumentException(
                            "Tool result is out of order or has no pending call: "
                                    + responseTo.value());
                }
                pendingCalls.remove(responseTo);
                continue;
            }
            if (!pendingCalls.isEmpty()) {
                throw new IllegalArgumentException(
                        "Non-tool message appears before all tool results");
            }
            for (ToolCall call : message.toolCalls()) {
                if (!knownCalls.add(call.id())) {
                    throw new IllegalArgumentException(
                            "Duplicate historical tool call ID: "
                                    + call.id().value());
                }
                pendingCalls.add(call.id());
            }
        }
        return new State(
                new Identity(messageIds, knownCalls),
                List.copyOf(pendingCalls));
    }

    /** Immutable identities already consumed by one complete transcript. */
    public record Identity(
            Set<MessageId> messageIds,
            Set<ToolCallId> toolCallIds) {

        public Identity {
            messageIds = Set.copyOf(messageIds);
            toolCallIds = Set.copyOf(toolCallIds);
        }
    }

    /** Identity plus the exact unresolved tail of an in-flight transcript. */
    public record State(
            Identity identity,
            List<ToolCallId> pendingToolCallIds) {

        public State {
            identity = java.util.Objects.requireNonNull(identity, "identity");
            pendingToolCallIds = List.copyOf(pendingToolCallIds);
        }
    }
}
