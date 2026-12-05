package io.github.ohyusu.longo.appserver.session;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * One stable newest-first page from the Java-authoritative task directory.
 */
public record CodeSessionListPage(List<CodeSessionSummary> sessions, String nextCursor, int totalSessions) {
    public CodeSessionListPage {
        sessions = List.copyOf(Objects.requireNonNull(sessions, "sessions"));
        nextCursor = Objects.requireNonNull(nextCursor, "nextCursor");
        if (sessions.size() > 100) {
            throw new IllegalArgumentException("sessions must contain at most 100 entries");
        }
        if (totalSessions < sessions.size() || totalSessions > 20_000) {
            throw new IllegalArgumentException("totalSessions must bound the page within the catalog limit");
        }
        if (sessions.isEmpty() && !nextCursor.isEmpty()) {
            throw new IllegalArgumentException("an empty page cannot continue");
        }
        if (!nextCursor.isEmpty() && sessions.size() == totalSessions) {
            throw new IllegalArgumentException("a complete page cannot continue");
        }
        Set<String> identities = new HashSet<>();
        Instant previous = null;
        String previousIdentity = "";
        for (CodeSessionSummary session : sessions) {
            Objects.requireNonNull(session, "sessions item");
            if (!identities.add(session.sessionId().value())) {
                throw new IllegalArgumentException("sessions must have unique identities");
            }
            if (previous != null
                    && (session.updatedAt().isAfter(previous)
                    || session.updatedAt().equals(previous)
                    && session.sessionId().value().compareTo(previousIdentity) <= 0)) {
                throw new IllegalArgumentException("sessions must use stable newest-first ordering");
            }
            previous = session.updatedAt();
            previousIdentity = session.sessionId().value();
        }
    }

    public boolean hasMore() {
        return !nextCursor.isEmpty();
    }
}
