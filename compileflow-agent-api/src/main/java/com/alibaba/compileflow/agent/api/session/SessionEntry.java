package com.alibaba.compileflow.agent.api.session;

import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.internal.AgentApiValues;
import com.alibaba.compileflow.agent.api.message.AgentMessage;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/** One append-only message entry in a conversation session. */
public record SessionEntry(
        long sequence,
        RunId runId,
        AgentMessage message,
        Instant createdAt,
        Map<String, String> metadata) {

    public SessionEntry {
        if (sequence < 1) {
            throw new IllegalArgumentException("sequence must be positive");
        }
        runId = Objects.requireNonNull(runId, "runId");
        message = Objects.requireNonNull(message, "message");
        createdAt = Objects.requireNonNull(createdAt, "createdAt");
        metadata = AgentApiValues.immutableStringMap(metadata, "metadata");
    }
}
