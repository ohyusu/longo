package io.github.ohyusu.longo.appserver.task;

/**
 * Explicit admission intent for one coding run.
 */
public enum CodeRunIntent {
    /**
     * Start or continue only from a new or completed Session boundary.
     */
    NORMAL,
    /**
     * Consume one fresh recovery branch created from an incomplete Session.
     */
    RECOVERY,
    /**
     * Prove or repair exact outstanding changes from a prior partial delivery.
     */
    DELIVERY_RECOVERY
}
