package io.github.ohyusu.longo.api.runtime;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.validation.ApiValues;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable input, invocation limits and request-scoped metadata.
 */
public final class AgentRequest {
    private static final int MAX_REQUEST_MESSAGES = 4_096;
    private final List<AgentMessage> messages;
    private final Map<String, String> metadata;
    private final RunLimits limits;

    /**
     * Creates a request with conservative default invocation limits.
     *
     * @param messages non-empty USER messages
     * @param metadata bounded request-scoped metadata
     */
    public AgentRequest(List<AgentMessage> messages, Map<String, String> metadata) {
        this(messages, metadata, RunLimits.defaults());
    }

    /**
     * Creates a request with exact invocation limits.
     *
     * @param messages non-empty USER messages
     * @param metadata bounded request-scoped metadata
     * @param limits exact limits for this invocation
     */
    public AgentRequest(List<AgentMessage> messages, Map<String, String> metadata, RunLimits limits) {
        Objects.requireNonNull(messages, "messages");
        if (messages.size() > MAX_REQUEST_MESSAGES) {
            throw new IllegalArgumentException("Agent request must contain at most 4096 messages");
        }
        this.messages = ApiValues.immutableList(messages, "messages");
        if (this.messages.size() > MAX_REQUEST_MESSAGES) {
            throw new IllegalArgumentException("Agent request must contain at most 4096 messages");
        }
        this.metadata = ApiValues.immutableStringMap(metadata, "metadata");
        this.limits = Objects.requireNonNull(limits, "limits");
        if (this.messages.isEmpty()) {
            throw new IllegalArgumentException("messages must not be empty");
        }
        if (this.messages
            .stream()
            .anyMatch(message -> message.role() != MessageRole.USER)) {
            throw new IllegalArgumentException("Agent request messages must all have USER role");
        }
    }

    /**
     * {@return immutable initial USER messages}
     */
    public List<AgentMessage> messages() {
        return messages;
    }

    /**
     * {@return immutable request-scoped metadata}
     */
    public Map<String, String> metadata() {
        return metadata;
    }

    /**
     * {@return exact invocation limits}
     */
    public RunLimits limits() {
        return limits;
    }

    /**
     * Creates a one-message stateless request with a generated message ID.
     *
     * @param text user input
     * @return stateless request
     */
    public static AgentRequest text(String text) {
        return new AgentRequest(List.of(AgentMessage.user(MessageId.of("msg_" + UUID.randomUUID()), text)), Map.of());
    }

    /**
     * Returns a copy with exact invocation limits.
     *
     * @param value replacement invocation limits
     * @return copied request
     */
    public AgentRequest withLimits(RunLimits value) {
        return new AgentRequest(messages, metadata, value);
    }
}
