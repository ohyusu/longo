package io.github.ohyusu.longo.websearch;

import io.github.ohyusu.longo.api.validation.ApiValues;
import java.net.URI;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * One normalized source observation returned by a search adapter.
 *
 * <p>All text is untrusted external data. Optional content is retained as evidence but is not
 * automatically projected into the model-visible search result.</p>
 *
 * @param url observed source URL
 * @param title optional bounded source title
 * @param snippet optional bounded search-result excerpt
 * @param publishedAt optional source publication time
 * @param content optional adapter-retrieved source content
 */
public record WebSearchSource(URI url, Optional<String> title, Optional<String> snippet, Optional<Instant> publishedAt,
        Optional<String> content) {
    /**
     * Validates a bounded source observation.
     *
     * @param url observed source URL
     * @param title optional bounded source title
     * @param snippet optional bounded search-result excerpt
     * @param publishedAt optional source publication time
     * @param content optional adapter-retrieved source content
     */
    public WebSearchSource {
        url = WebUris.requireHttpUri(url, "url");
        title = Objects
            .requireNonNull(title, "title")
            .map(value -> ApiValues.requireText(value, "title", 2_048));
        snippet = Objects
            .requireNonNull(snippet, "snippet")
            .map(value -> ApiValues.requireContent(value, "snippet", 16_384));
        publishedAt = Objects.requireNonNull(publishedAt, "publishedAt");
        content = Objects
            .requireNonNull(content, "content")
            .map(value -> ApiValues.requireContent(value, "content", 1_048_576));
    }

    /**
     * Creates a source without full content.
     *
     * @param url observed URL
     * @param title source title
     * @param snippet result excerpt
     * @param publishedAt optional publication time
     * @return source observation
     */
    public static WebSearchSource summary(URI url, String title, String snippet, Optional<Instant> publishedAt) {
        return new WebSearchSource(url, Optional.of(title), Optional.of(snippet), publishedAt, Optional.empty());
    }

    /**
     * Creates the minimum portable source shape returned by URL-only providers.
     *
     * @param url observed URL
     * @return URL-only source observation
     */
    public static WebSearchSource urlOnly(URI url) {
        return new WebSearchSource(url, Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty());
    }
}
