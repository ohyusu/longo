package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.harness.session.SessionId;
import java.util.Objects;

/**
 * Cursor bound to one immutable version of an append-only session journal.
 *
 * @param sessionId owning session identity
 * @param snapshotVersion fixed journal version, or {@link #UNBOUND_VERSION}
 * @param nextSequence one-based sequence to read next
 */
public record SessionCursor(SessionId sessionId, long snapshotVersion, long nextSequence) {
    /**
     * Marker used only by {@link #start(SessionId)} before a snapshot is selected.
     */
    public static final long UNBOUND_VERSION = -1;

    /**
     * Validates one initial or snapshot-bound cursor.
     *
     * @param sessionId owning session identity
     * @param snapshotVersion fixed journal version, or {@link #UNBOUND_VERSION}
     * @param nextSequence one-based sequence to read next
     */
    public SessionCursor {
        sessionId = Objects.requireNonNull(sessionId, "sessionId");
        if (snapshotVersion == UNBOUND_VERSION) {
            if (nextSequence != 1) {
                throw new IllegalArgumentException("an unbound cursor must start at sequence 1");
            }
        } else {
            if (snapshotVersion < 0) {
                throw new IllegalArgumentException("snapshotVersion must be non-negative or UNBOUND_VERSION");
            }
            long upperBound;
            try {
                upperBound = Math.addExact(snapshotVersion, 1);
            } catch (ArithmeticException overflow) {
                throw new IllegalArgumentException("snapshotVersion cannot be Long.MAX_VALUE", overflow);
            }
            if (nextSequence < 1 || nextSequence > upperBound) {
                throw new IllegalArgumentException("nextSequence must be within the selected snapshot");
            }
        }
    }

    /**
     * Creates an initial cursor that selects a committed journal snapshot on its first read.
     *
     * @param sessionId owning session identity
     * @return a cursor that selects the current committed snapshot on first read
     */
    public static SessionCursor start(SessionId sessionId) {
        return new SessionCursor(sessionId, UNBOUND_VERSION, 1);
    }

    /**
     * {@return whether this cursor has selected an immutable snapshot version}
     */
    public boolean bound() {
        return snapshotVersion != UNBOUND_VERSION;
    }

    /**
     * Selects a snapshot for an initial cursor.
     *
     * @param version current committed journal version, from zero through Long.MAX_VALUE - 1
     * @return cursor bound to {@code version}
     * @throws IllegalArgumentException if an initial cursor is given an invalid version
     * @throws IllegalStateException if already bound to a different version
     */
    public SessionCursor bind(long version) {
        if (bound()) {
            if (snapshotVersion != version) {
                throw new IllegalStateException("cursor is already bound to another snapshot");
            }
            return this;
        }
        if (version == UNBOUND_VERSION) {
            throw new IllegalArgumentException("Cannot bind to the unbound snapshot version");
        }
        return new SessionCursor(sessionId, version, nextSequence);
    }
}
