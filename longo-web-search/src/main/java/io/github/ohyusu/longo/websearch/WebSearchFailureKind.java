package io.github.ohyusu.longo.websearch;

/**
 * Knowledge about the external outcome of a web adapter attempt.
 */
public enum WebSearchFailureKind {
    /**
     * The adapter proved the attempt did not complete successfully.
     */
    KNOWN_FAILURE,
    /**
     * Provider acceptance, charging or observation cannot be proven.
     */
    UNKNOWN
}
