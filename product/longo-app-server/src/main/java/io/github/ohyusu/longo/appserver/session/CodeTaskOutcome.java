package io.github.ohyusu.longo.appserver.session;

/**
 * User-facing disposition of the latest terminal task in a persisted Session.
 * This is a read-only Product projection; Session and Run remain authoritative.
 */
public enum CodeTaskOutcome {
    /**
     * No compatible retained terminal evidence is available.
     */
    UNAVAILABLE,
    /**
     * A read-only answer is ready.
     */
    ANSWERED,
    /**
     * Verified workspace changes are ready for review and handoff.
     */
    CHANGES_READY,
    /**
     * Workspace changes exist, but current verification is missing, stale, or
     * does not cover the complete change set.
     */
    CHANGES_NEED_VERIFICATION,
    /**
     * The latest verification relevant to the current changes failed.
     */
    CHANGES_VERIFICATION_FAILED,
    /**
     * The reviewed Build result has been committed by Product-owned Git
     * delivery and no longer needs attention in the Work inbox.
     */
    DELIVERED,
    /**
     * Product safely restored the exact outstanding change set to its
     * pre-task file contents. Historical review evidence remains immutable.
     */
    REVERTED,
    /**
     * Work ended without a complete product result.
     */
    INCOMPLETE,
    /**
     * A dispatched effect has no trustworthy final outcome yet.
     */
    UNKNOWN,
    CANCELLED,
    /**
     * The task failed without an unresolved effect.
     */
    FAILED;

    /** Whether this terminal outcome requires continuing on a recovery branch. */
    public boolean requiresRecovery(boolean runtimeCompleted) {
        return this == INCOMPLETE || this == CANCELLED || (this == UNKNOWN && !runtimeCompleted);
    }
}
