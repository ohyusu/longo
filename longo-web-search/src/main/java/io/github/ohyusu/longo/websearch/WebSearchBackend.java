package io.github.ohyusu.longo.websearch;

import java.util.concurrent.CompletionStage;

/**
 * Exclusive provider-neutral strategy for one web search attempt.
 *
 * <p>An adapter must not silently ignore requested constraints or retry a request. It must classify
 * uncertain provider acceptance or charging with {@link WebSearchFailureKind#UNKNOWN}.</p>
 */
public interface WebSearchBackend {
    /**
     * @return immutable adapter identity and executable revision
     */
    WebAdapterIdentity identity();

    /**
     * @return exact portable constraints implemented by this adapter
     */
    WebSearchCapabilities capabilities();

    /**
     * Executes one bounded search attempt.
     *
     * @param request validated exact request
     * @param context deadline and cooperative cancellation
     * @return non-null stage with normalized source observations
     */
    CompletionStage<WebSearchResponse> search(WebSearchRequest request, WebSearchContext context);
}
