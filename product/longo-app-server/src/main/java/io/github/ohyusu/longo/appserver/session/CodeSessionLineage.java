package io.github.ohyusu.longo.appserver.session;

import io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * One bounded, parent-closed project Session family rooted at an immutable
 * original Session. Entries are ordered parent-before-child so clients can
 * render a tree without guessing from a recent-session window.
 */
public record CodeSessionLineage(SessionId selectedSessionId, SessionId rootSessionId, int totalSessions,
        boolean truncated, List<CodeSessionSummary> sessions) {
    /**
     * Validates exact identity, closure and truncation facts.
     */
    public CodeSessionLineage {
        selectedSessionId = Objects.requireNonNull(selectedSessionId, "selectedSessionId");
        rootSessionId = Objects.requireNonNull(rootSessionId, "rootSessionId");
        sessions = List.copyOf(Objects.requireNonNull(sessions, "sessions"));
        if (sessions.isEmpty() || sessions.size() > AppProtocolLimits.MAX_SESSION_LINEAGE_ENTRIES) {
            throw new IllegalArgumentException("sessions must contain 1-512 entries");
        }
        if (totalSessions < sessions.size() || truncated != (totalSessions > sessions.size())) {
            throw new IllegalArgumentException("totalSessions and truncated must describe the bounded result");
        }
        CodeSessionSummary root = sessions.get(0);
        if (!root.sessionId().equals(rootSessionId) || root.forkedFromSessionId().isPresent()) {
            throw new IllegalArgumentException("the first Session must be the requested family root");
        }
        Set<SessionId> admitted = new HashSet<>();
        boolean selected = false;
        for (CodeSessionSummary session : sessions) {
            Objects.requireNonNull(session, "sessions item");
            if (!admitted.add(session.sessionId())) {
                throw new IllegalArgumentException("sessions must have unique identities");
            }
            if (session.forkedFromSessionId().isPresent()
                    && !admitted.contains(session.forkedFromSessionId().orElseThrow())) {
                throw new IllegalArgumentException("sessions must be parent-closed and parent-before-child");
            }
            selected |= session.sessionId().equals(selectedSessionId);
        }
        if (!selected) {
            throw new IllegalArgumentException("sessions must contain selectedSessionId");
        }
    }
}
