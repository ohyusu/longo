package io.github.ohyusu.longo.websearch;

import java.util.Locale;
import io.github.ohyusu.longo.api.validation.ApiValues;
import java.net.URI;
import java.time.Instant;
import java.util.Objects;

/**
 * Exact bounded text snapshot retrieved for one discovered source.
 *
 * @param requestedUrl source URL passed to the fetch adapter
 * @param resolvedUrl final URL after validated redirects
 * @param mediaType normalized response media type
 * @param content exact extracted text retained as untrusted evidence
 * @param retrievedAt time retrieval completed
 * @param truncated whether the adapter omitted source bytes or extracted text
 */
public record WebPage(URI requestedUrl, URI resolvedUrl, String mediaType, String content, Instant retrievedAt,
        boolean truncated) {
    /**
     * Validates a bounded page snapshot.
     *
     * @param requestedUrl source URL passed to the fetch adapter
     * @param resolvedUrl final URL after validated redirects
     * @param mediaType normalized response media type
     * @param content exact extracted text retained as untrusted evidence
     * @param retrievedAt time retrieval completed
     * @param truncated whether the adapter omitted source bytes or extracted text
     */
    public WebPage {
        requestedUrl = WebUris.requireHttpUri(requestedUrl, "requestedUrl");
        resolvedUrl = WebUris.requireHttpUri(resolvedUrl, "resolvedUrl");
        mediaType = ApiValues.requireText(mediaType, "mediaType", 256).toLowerCase(Locale.ROOT);
        content = ApiValues.requireContent(content, "content", 4_194_304);
        retrievedAt = Objects.requireNonNull(retrievedAt, "retrievedAt");
    }
}
