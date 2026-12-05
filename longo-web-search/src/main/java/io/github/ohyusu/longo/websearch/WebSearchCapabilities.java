package io.github.ohyusu.longo.websearch;

import java.util.Objects;

/**
 * Exact portable constraints implemented by one search adapter.
 *
 * @param maxResults maximum results accepted per request
 * @param allowedDomains whether exact domain restriction is supported
 * @param publishedAfter whether an exact inclusive publication lower bound is supported
 * @param sourceContent exact source-content availability guarantee
 */
public record WebSearchCapabilities(int maxResults, boolean allowedDomains, boolean publishedAfter,
        WebSourceContentMode sourceContent) {
    private static final int ABSOLUTE_MAX_RESULTS = 100;

    /**
     * Validates bounded adapter capabilities.
     *
     * @param maxResults maximum results accepted per request
     * @param allowedDomains whether exact domain restriction is supported
     * @param publishedAfter whether an exact inclusive publication lower bound is supported
     * @param sourceContent exact source-content availability guarantee
     */
    public WebSearchCapabilities {
        if (maxResults < 1 || maxResults > ABSOLUTE_MAX_RESULTS) {
            throw new IllegalArgumentException("maxResults must be in the interval [1, 100]");
        }
        sourceContent = Objects.requireNonNull(sourceContent, "sourceContent");
    }

    /**
     * Creates capabilities for a backend that supports only query and result count.
     *
     * @param maxResults maximum results accepted per request
     * @return basic capabilities
     */
    public static WebSearchCapabilities basic(int maxResults) {
        return new WebSearchCapabilities(maxResults, false, false, WebSourceContentMode.NONE);
    }
}
