package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.harness.session.SessionId;
import java.util.Objects;

/**
 * Immutable optimistic-concurrency head of one append-only session journal.
 *
 * @param sessionId owning session identity
 * @param version latest committed journal version
 */
public record SessionHead(SessionId sessionId, long version) {
    /**
     * Validates one session head.
     *
     * @param sessionId owning session identity
     * @param version latest committed journal version
     */
    public SessionHead {
        sessionId = Objects.requireNonNull(sessionId, "sessionId");
        if (version < 0 || version == Long.MAX_VALUE) {
            throw new IllegalArgumentException("version must be between zero and Long.MAX_VALUE - 1");
        }
    }

    /**
     * Creates the version-zero head of an empty conversation journal.
     *
     * @param sessionId owning session identity
     * @return an empty version-zero head
     */
    public static SessionHead empty(SessionId sessionId) {
        return new SessionHead(sessionId, 0);
    }
}
