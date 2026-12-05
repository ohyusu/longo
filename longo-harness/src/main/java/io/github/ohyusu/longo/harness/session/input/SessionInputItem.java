package io.github.ohyusu.longo.harness.session.input;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.time.Instant;
import java.util.Objects;

/**
 * One immutable, revisioned input occurrence retained by the Harness.
 *
 * @param sessionId owning Session
 * @param targetRunId run that may consume the input
 * @param placement requested causal placement
 * @param message exact retained USER message
 * @param status authoritative lifecycle status
 * @param ordinal positive FIFO ordinal within the Session
 * @param revision positive optimistic mutation revision
 * @param createdAt original retention time
 * @param updatedAt latest authoritative transition time
 */
public record SessionInputItem(SessionId sessionId, RunId targetRunId, SessionInputPlacement placement,
        AgentMessage message, SessionInputStatus status, long ordinal, long revision, Instant createdAt,
        Instant updatedAt) {
    /**
     * Validates stable identity, USER shape, ordering and time facts.
     *
     * @param sessionId owning Session
     * @param targetRunId run that may consume the input
     * @param placement requested causal placement
     * @param message exact retained USER message
     * @param status authoritative lifecycle status
     * @param ordinal positive FIFO ordinal within the Session
     * @param revision positive optimistic mutation revision
     * @param createdAt original retention time
     * @param updatedAt latest authoritative transition time
     */
    public SessionInputItem {
        sessionId = Objects.requireNonNull(sessionId, "sessionId");
        targetRunId = Objects.requireNonNull(targetRunId, "targetRunId");
        placement = Objects.requireNonNull(placement, "placement");
        message = Objects.requireNonNull(message, "message");
        status = Objects.requireNonNull(status, "status");
        createdAt = Objects.requireNonNull(createdAt, "createdAt");
        updatedAt = Objects.requireNonNull(updatedAt, "updatedAt");
        if (message.role() != MessageRole.USER) {
            throw new IllegalArgumentException("Session input message must have USER role");
        }
        if (ordinal < 1 || revision < 1) {
            throw new IllegalArgumentException("ordinal and revision must be positive");
        }
        if (updatedAt.isBefore(createdAt)) {
            throw new IllegalArgumentException("updatedAt cannot precede createdAt");
        }
    }
}
