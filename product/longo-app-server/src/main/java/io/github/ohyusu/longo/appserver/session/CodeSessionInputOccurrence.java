package io.github.ohyusu.longo.appserver.session;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import java.util.Objects;

/**
 * Exact committed USER occurrence used only for Product admission reconciliation.
 */
public record CodeSessionInputOccurrence(RunId runId, AgentMessage message) {
    /**
     * Validates the immutable causal occurrence.
     */
    public CodeSessionInputOccurrence {
        runId = Objects.requireNonNull(runId, "runId");
        message = Objects.requireNonNull(message, "message");
        if (message.role() != MessageRole.USER || !message.toolCalls().isEmpty()) {
            throw new IllegalArgumentException("Session input occurrence must be a USER message without ToolCalls");
        }
    }

    @Override
    public String toString() {
        return "CodeSessionInputOccurrence[runId=" + runId + ", messageId=" + message.id() + ']';
    }
}
