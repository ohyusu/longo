package io.github.ohyusu.longo.harness.session.input;

/**
 * User-selected placement of a retained input relative to one active run.
 */
public enum SessionInputPlacement {
    /**
     * Apply at the next safe Provider boundary of the target run.
     */
    STEERING,
    /**
     * Apply after the target run's current candidate answer.
     */
    FOLLOW_UP
}
