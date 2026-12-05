package io.github.ohyusu.longo.api.session;

import java.util.Objects;

/**
 * Exact USER pause identity assigned by the original PAUSE_TURN command.
 *
 * @param turnRef complete Turn identity targeted by the pause
 * @param pauseCommandRef identity of the original pause command in the same Session scope
 */
public record PauseCauseRef(TurnRef turnRef, CommandRef pauseCommandRef) {
    /**
     * Checks that the pause command and Turn belong to the same Session authority scope.
     *
     * @param turnRef complete Turn identity
     * @param pauseCommandRef original pause command identity
     */
    public PauseCauseRef {
        Objects.requireNonNull(turnRef, "turnRef"); Objects.requireNonNull(pauseCommandRef, "pauseCommandRef");
        if (!turnRef.sessionRef().scope().equals(pauseCommandRef.scope()))
            throw new IllegalArgumentException("Pause cause belongs to another Session scope");
    }
    /**
     * Creates the exact identity of an original USER pause cause.
     *
     * @param turn complete Turn identity
     * @param command original PAUSE_TURN command in the same scope
     * @return immutable pause cause reference
     */
    public static PauseCauseRef of(TurnRef turn, CommandRef command) { return new PauseCauseRef(turn, command); }
    @Override public String toString() { return "PauseCauseRef[redacted]"; }
}
