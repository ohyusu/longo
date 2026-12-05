package io.github.ohyusu.longo.websearch;

import java.net.URI;
import java.util.concurrent.CompletionStage;

/**
 * Optional adapter that retrieves the text of a source already discovered by search.
 *
 * <p>Implementations own DNS resolution and connection establishment and must enforce public-network
 * policy against every resolved address and redirect. URI validation in the capability module is
 * not an SSRF defense. Implementations must not send ambient browser cookies or Host credentials.</p>
 */
public interface WebPageFetcher {
    /**
     * @return immutable adapter identity and executable revision
     */
    WebAdapterIdentity identity();

    /**
     * Retrieves one already-authorized source without hidden retry.
     *
     * @param sourceUrl exact source URL discovered by search
     * @param context deadline and cooperative cancellation
     * @return non-null stage with bounded text evidence
     */
    CompletionStage<WebPage> fetch(URI sourceUrl, WebSearchContext context);
}
