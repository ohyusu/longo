package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;

/**
 * Complete identity of an Interaction, including its Turn and Session.
 *
 * <p>Construction validates exact opaque syntax only. It establishes neither
 * existence, ancestry authorization nor permission to access the target.</p>
 */
public final class InteractionRef {
    private final TurnRef turnRef;
    private final String interactionId;

    private InteractionRef(TurnRef turnRef, String interactionId) {
        this.turnRef = Objects.requireNonNull(turnRef, "turnRef");
        this.interactionId = WireScalars.opaqueRef(interactionId, "interactionId");
    }

    /**
     * Creates an exact identity without parsing meaning from its components.
     *
     * @param turnRef complete parent identity
     * @param interactionId exact opaque local identity
     * @return immutable complete identity
     */
    public static InteractionRef of(TurnRef turnRef, String interactionId) {
        return new InteractionRef(turnRef, interactionId);
    }

    /**
     * Returns the exact parent identity.
     *
     * @return the exact parent identity
     */
    public TurnRef turnRef() {
        return turnRef;
    }

    /**
     * Returns the exact opaque local identity.
     *
     * @return the exact opaque local identity
     */
    public String interactionId() {
        return interactionId;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof InteractionRef that && turnRef.equals(that.turnRef)
                && interactionId.equals(that.interactionId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(turnRef, interactionId);
    }

    @Override
    public String toString() {
        return "InteractionRef[redacted]";
    }
}
