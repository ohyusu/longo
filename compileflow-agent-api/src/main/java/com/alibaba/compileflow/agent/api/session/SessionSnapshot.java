package com.alibaba.compileflow.agent.api.session;

import com.alibaba.compileflow.agent.api.identity.SessionId;
import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

import java.util.List;
import java.util.Objects;

/** Versioned immutable view used for optimistic append. */
public record SessionSnapshot(
        SessionId sessionId,
        long version,
        List<SessionEntry> entries) {

    public SessionSnapshot {
        sessionId = Objects.requireNonNull(sessionId, "sessionId");
        if (version < 0) {
            throw new IllegalArgumentException("version must be non-negative");
        }
        entries = AgentApiValues.immutableList(entries, "entries");
        if (version != entries.size()) {
            throw new IllegalArgumentException(
                    "Session version must equal append-only entry count");
        }
    }

    public static SessionSnapshot empty(SessionId id) {
        return new SessionSnapshot(id, 0, List.of());
    }
}
