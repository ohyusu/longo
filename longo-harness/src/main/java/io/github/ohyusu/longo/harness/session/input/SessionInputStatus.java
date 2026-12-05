package io.github.ohyusu.longo.harness.session.input;

/**
 * Authoritative lifecycle of one exact retained Session input.
 */
public enum SessionInputStatus {
    /**
     * Accepted and available for an atomic run-boundary claim.
     */
    PENDING,
    /**
     * Claimed by the target run but not yet proven in the Session journal.
     */
    CLAIMED,
    /**
     * A terminal boundary requires exact Session reconciliation.
     */
    RECONCILING,
    /**
     * The exact message occurrence was committed to the Session journal.
     */
    CONSUMED,
    /**
     * An unapplied follow-up was retained after its target run stopped.
     */
    PAUSED,
    /**
     * A run-specific steering input was proven not to have been applied.
     */
    NOT_APPLIED,
    /**
     * The user explicitly removed an input before it was consumed.
     */
    DISCARDED;
    /**
     * {@return whether this status may still produce a future USER occurrence}
     */
    public boolean active() {
        return this == PENDING || this == CLAIMED || this == RECONCILING || this == PAUSED;
    }
}
