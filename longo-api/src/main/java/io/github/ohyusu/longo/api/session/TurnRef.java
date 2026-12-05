package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;

/**
 * Complete identity of a submitted Turn, including its Session.
 *
 * <p>Construction validates exact opaque syntax only. It establishes neither
 * existence, ancestry authorization nor permission to access the target.</p>
 */
public final class TurnRef {
    private final SessionRef sessionRef;
    private final String turnId;

    private TurnRef(SessionRef sessionRef, String turnId) {
        this.sessionRef = Objects.requireNonNull(sessionRef, "sessionRef");
        this.turnId = WireScalars.opaqueRef(turnId, "turnId");
    }

    /**
     * Creates an exact identity without parsing meaning from its components.
     *
     * @param sessionRef complete parent identity
     * @param turnId exact opaque local identity
     * @return immutable complete identity
     */
    public static TurnRef of(SessionRef sessionRef, String turnId) {
        return new TurnRef(sessionRef, turnId);
    }

    /**
     * Returns the complete Session identity containing this Turn.
     *
     * @return exact parent identity
     */
    public SessionRef sessionRef() {
        return sessionRef;
    }

    /**
     * Returns the opaque Turn identity within its declared Session.
     *
     * @return exact opaque local identity
     */
    public String turnId() {
        return turnId;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof TurnRef that && sessionRef.equals(that.sessionRef) && turnId.equals(that.turnId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(sessionRef, turnId);
    }

    @Override
    public String toString() {
        return "TurnRef[redacted]";
    }
}
