package io.github.ohyusu.longo.harness.session;

/**
 * Knowledge of control application, independent of admission and Turn outcome.
 */
public enum ControlApplicationStatus {
    /**
     * Application has not yet been resolved by the available observation.
     */
    PENDING,
    /**
     * Control application is known; this does not establish physical stop or Turn outcome.
     */
    APPLIED,
    /**
     * Control is known not to have been applied.
     */
    NOT_APPLIED,
    /**
     * Available acknowledgement does not determine whether control was applied.
     */
    UNKNOWN
}
