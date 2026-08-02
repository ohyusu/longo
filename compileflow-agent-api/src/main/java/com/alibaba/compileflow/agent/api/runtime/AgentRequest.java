package com.alibaba.compileflow.agent.api.runtime;

import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.SessionId;
import com.alibaba.compileflow.agent.api.internal.AgentApiValues;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.message.MessageRole;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Input messages, optional session identity and request-scoped metadata. */
public record AgentRequest(
        List<AgentMessage> messages,
        Optional<SessionId> sessionId,
        Map<String, String> metadata) {

    private static final int MAX_REQUEST_MESSAGES = 4_096;

    /**
     * Validates unprivileged user input and freezes request metadata.
     *
     * @param messages one or more USER messages
     * @param sessionId optional conversation identity
     * @param metadata bounded host metadata
     */
    public AgentRequest {
        messages = AgentApiValues.immutableList(messages, "messages");
        sessionId = Objects.requireNonNull(sessionId, "sessionId");
        metadata = AgentApiValues.immutableStringMap(metadata, "metadata");
        if (messages.isEmpty()) {
            throw new IllegalArgumentException("messages must not be empty");
        }
        if (messages.size() > MAX_REQUEST_MESSAGES) {
            throw new IllegalArgumentException(
                    "Agent request must contain at most 4096 messages");
        }
        if (messages.stream().anyMatch(
                message -> message.role() != MessageRole.USER)) {
            throw new IllegalArgumentException(
                    "Agent request messages must all have USER role");
        }
    }

    /**
     * Creates a one-message stateless request with a generated message ID.
     *
     * @param text user input
     * @return stateless request
     */
    public static AgentRequest text(String text) {
        return new AgentRequest(
                List.of(AgentMessage.user(
                        MessageId.of("msg_" + UUID.randomUUID()), text)),
                Optional.empty(),
                Map.of());
    }

    /**
     * Copies this request with a session identity.
     *
     * @param id session identity
     * @return session-bound request
     */
    public AgentRequest inSession(SessionId id) {
        return new AgentRequest(messages, Optional.of(id), metadata);
    }
}
