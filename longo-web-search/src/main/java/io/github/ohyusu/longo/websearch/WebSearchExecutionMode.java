package io.github.ohyusu.longo.websearch;

/**
 * Provider-reported external-access mode for one completed search occurrence.
 *
 * <p>This describes how the occurrence was executed, not when an indexed page was published or
 * last crawled. Publication freshness remains source evidence.</p>
 */
public enum WebSearchExecutionMode {
    /**
     * No external provider dispatch occurred; a retained search response was used.
     */
    CACHED,
    /**
     * The provider constrained retrieval to its maintained index rather than live external access.
     */
    INDEXED,
    /**
     * External web access was permitted during this provider occurrence.
     */
    LIVE,
    /**
     * The adapter cannot prove which external-access mode produced the response.
     */
    UNKNOWN
}
