package io.github.ohyusu.longo.api.event;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.validation.ApiValues;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Ordered, replayable fact emitted by an AgentRunner.
 *
 * @param schemaVersion event envelope version
 * @param eventId globally unique event identity
 * @param runId owning run identity
 * @param sequence one-based sequence within the run
 * @param occurredAt event timestamp
 * @param code stable event code
 * @param turnId optional correlated turn
 * @param toolCallId optional correlated tool call
 * @param attributes bounded event facts
 */
public record AgentEvent(int schemaVersion, String eventId, RunId runId, long sequence, Instant occurredAt,
        EventCode code, Optional<TurnId> turnId, Optional<ToolCallId> toolCallId, Map<String, String> attributes) {
    /**
     * Current shape version of runtime events.
     */
    public static final int CURRENT_SCHEMA_VERSION = 2;

    /**
     * Validates sequence, correlation identities and bounded attributes.
     *
     * @param schemaVersion event envelope version
     * @param eventId globally unique event identity
     * @param runId owning run identity
     * @param sequence one-based sequence within the run
     * @param occurredAt event timestamp
     * @param code stable event code
     * @param turnId optional correlated turn
     * @param toolCallId optional correlated tool call
     * @param attributes bounded event facts
     */
    public AgentEvent {
        if (schemaVersion < 1) {
            throw new IllegalArgumentException("schemaVersion must be positive");
        }
        eventId = ApiValues.requireText(eventId, "eventId", 160);
        runId = Objects.requireNonNull(runId, "runId");
        if (sequence < 1) {
            throw new IllegalArgumentException("sequence must be positive");
        }
        occurredAt = Objects.requireNonNull(occurredAt, "occurredAt");
        code = Objects.requireNonNull(code, "code");
        turnId = Objects.requireNonNull(turnId, "turnId");
        toolCallId = Objects.requireNonNull(toolCallId, "toolCallId");
        attributes = ApiValues.immutableStringMap(attributes, "attributes");
    }

    /**
     * Creates an event using the current event schema.
     *
     * @param eventId globally unique event identity
     * @param runId owning run identity
     * @param sequence one-based sequence within the run
     * @param occurredAt event timestamp
     * @param code stable event code
     * @param turnId optional correlated turn
     * @param toolCallId optional correlated tool call
     * @param attributes bounded event facts
     */
    public AgentEvent(String eventId, RunId runId, long sequence, Instant occurredAt, EventCode code,
            Optional<TurnId> turnId, Optional<ToolCallId> toolCallId, Map<String, String> attributes) {
        this(CURRENT_SCHEMA_VERSION, eventId, runId, sequence, occurredAt, code, turnId, toolCallId, attributes);
    }

    @Override
    public String toString() {
        return "AgentEvent[schemaVersion=" + schemaVersion + ", eventId=" + eventId + ", runId=" + runId + ", sequence="
                + sequence + ", code=" + code + ", turnId=" + turnId.isPresent() + ", toolCallId="
                + toolCallId.isPresent() + ", attributes=" + attributes.size() + ']';
    }
}
