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
        return analyze(messages, false);
    }

    /** Validates one effective Provider request, including ephemeral context. */
    public static void effectiveModelContext(List<AgentMessage> messages) {
        analyze(messages, true);
    }

    private static Identity analyze(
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
        if (!pendingCalls.isEmpty()) {
            throw new IllegalArgumentException(
                    "Transcript ends with unresolved tool calls");
        }
        return new Identity(messageIds, knownCalls);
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
}
