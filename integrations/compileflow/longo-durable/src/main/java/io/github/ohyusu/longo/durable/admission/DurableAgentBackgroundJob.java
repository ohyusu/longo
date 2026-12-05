package io.github.ohyusu.longo.durable.admission;

import io.github.ohyusu.longo.api.identity.RunId;
import java.time.Instant;

/**
 * Committed provenance of detached Agent work; completion and notification are separate facts.
 */
public record DurableAgentBackgroundJob(RunId jobRef, RunId parentRunId, String logicalCallId, String targetSessionId,
        Instant acceptedAt) {}
