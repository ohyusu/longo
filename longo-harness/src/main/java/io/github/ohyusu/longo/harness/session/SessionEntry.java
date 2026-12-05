package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.validation.ApiValues;
import io.github.ohyusu.longo.api.message.AgentMessage;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * One append-only message entry in a conversation session.
 *
 * @param sequence one-based sequence within the session
 * @param runId run that committed the message
 * @param message committed conversation message
 * @param createdAt commit timestamp supplied by the runtime
 * @param metadata bounded commit provenance
 */
public record SessionEntry(long sequence, RunId runId, AgentMessage message, Instant createdAt,
        Map<String, String> metadata) {
    /**
     * Validates one immutable entry in the session's append order.
     *
     * @param sequence one-based sequence within the session
     * @param runId run that committed the message
     * @param message committed conversation message
     * @param createdAt commit timestamp supplied by the runtime
     * @param metadata bounded commit provenance
     */
    public SessionEntry {
        if (sequence < 1) {
            throw new IllegalArgumentException("sequence must be positive");
        }
        runId = Objects.requireNonNull(runId, "runId");
        message = Objects.requireNonNull(message, "message");
        createdAt = Objects.requireNonNull(createdAt, "createdAt");
        metadata = ApiValues.immutableStringMap(metadata, "metadata");
    }
}
