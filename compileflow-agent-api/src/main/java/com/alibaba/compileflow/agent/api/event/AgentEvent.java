package com.alibaba.compileflow.agent.api.event;

import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.ToolCallId;
import com.alibaba.compileflow.agent.api.identity.TurnId;
import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Ordered, replayable fact emitted by an AgentRunner. */
public record AgentEvent(
        int schemaVersion,
        String eventId,
        RunId runId,
        long sequence,
        Instant occurredAt,
        EventCode code,
        Optional<TurnId> turnId,
        Optional<ToolCallId> toolCallId,
        Map<String, String> attributes) {

    /** Current shape version of runtime events. */
    public static final int CURRENT_SCHEMA_VERSION = 1;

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
            throw new IllegalArgumentException(
                    "schemaVersion must be positive");
        }
        eventId = AgentApiValues.requireText(eventId, "eventId", 160);
        runId = Objects.requireNonNull(runId, "runId");
        if (sequence < 1) {
            throw new IllegalArgumentException("sequence must be positive");
        }
        occurredAt = Objects.requireNonNull(occurredAt, "occurredAt");
        code = Objects.requireNonNull(code, "code");
        turnId = Objects.requireNonNull(turnId, "turnId");
        toolCallId = Objects.requireNonNull(toolCallId, "toolCallId");
        attributes = AgentApiValues.immutableStringMap(
                attributes, "attributes");
    }

    /** Creates an event using the current event schema. */
    public AgentEvent(
            String eventId,
            RunId runId,
            long sequence,
            Instant occurredAt,
            EventCode code,
            Optional<TurnId> turnId,
            Optional<ToolCallId> toolCallId,
            Map<String, String> attributes) {
        this(
                CURRENT_SCHEMA_VERSION,
                eventId,
                runId,
                sequence,
                occurredAt,
                code,
                turnId,
                toolCallId,
                attributes);
    }
}
