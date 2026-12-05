package io.github.ohyusu.longo.appserver.session;

/**
 * Selects the immutable model profile bound to a new session branch.
 */
public enum CodeSessionForkModelProfile {
    /**
     * Copy the source Session's exact provider/model semantics.
     */
    INHERIT,
    /**
     * Bind the product Host's current provider/model semantics.
     */
    CURRENT
}
