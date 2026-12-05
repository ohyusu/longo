package io.github.ohyusu.longo.harness.session;

/**
 * Public business-turn lifecycle, independent of Provider response turns.
 */
public enum TurnStatus {
    /**
     * Accepted and waiting for its predecessor.
     */
    QUEUED,
    /**
     * Executing through the shared Harness runner.
     */
    RUNNING,
    /**
     * The runtime admitted its final answer; no external verification is implied.
     */
    SUCCEEDED,
    /**
     * Cancelled before execution or by the runtime.
     */
    CANCELLED,
    /**
     * Ended with a known failure.
     */
    FAILED,
    /**
     * An execution or commit outcome remains uncertain.
     */
    UNKNOWN;
    /**
     * {@return whether execution is no longer queued or running}
     */
    public boolean terminal() {
        return this != QUEUED && this != RUNNING;
    }
}
