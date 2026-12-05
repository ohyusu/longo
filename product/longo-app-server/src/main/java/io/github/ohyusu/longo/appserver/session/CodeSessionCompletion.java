package io.github.ohyusu.longo.appserver.session;

/**
 * Shape of the committed tail of one persisted coding Session.
 */
public enum CodeSessionCompletion {
    /**
     * The committed tail is a visible assistant answer without ToolCalls.
     */
    COMPLETED,
    /**
     * The committed tail is not a completed visible assistant boundary.
     */
    INCOMPLETE
}
