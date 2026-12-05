package io.github.ohyusu.longo.appserver.session;

/**
 * Java-authoritative next action for one persisted coding Session.
 */
public enum CodeSessionContinuation {
    /**
     * The next turn, if any, must use ordinary NORMAL admission.
     */
    NORMAL,
    /**
     * This Host-issued recovery package can be consumed once with RECOVERY.
     */
    RECOVERY,
    /**
     * Preserve the current incomplete boundary with session/recover first.
     */
    RECOVERY_REQUIRED
}
