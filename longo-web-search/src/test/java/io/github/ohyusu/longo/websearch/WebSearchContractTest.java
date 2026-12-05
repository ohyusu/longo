package io.github.ohyusu.longo.websearch;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WebSearchContractTest {
    private static final Instant NOW = Instant.parse("2026-08-30T08:00:00Z");

    @Test
    void normalizesExactDomainConstraintsAndRejectsAmbiguity() {
        WebSearchRequest request =
                new WebSearchRequest(" current JVM agents ", 8, List.of("WWW.Exämple.com."), Optional.of(NOW));

        assertThat(request.query()).isEqualTo("current JVM agents");
        assertThat(request.allowedDomains()).containsExactly("www.xn--exmple-cua.com");
        assertThatThrownBy(() -> new WebSearchRequest("query", 8, List.of("Example.com", "example.com."),
                Optional.empty()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("duplicate normalized domain");
        assertThatThrownBy(() -> new WebSearchRequest("query", 8, List.of("localhost"), Optional.empty()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("valid DNS name");
    }

    @Test
    void acceptsOnlyBoundedDistinctHttpSources() {
        WebSearchSource source =
                WebSearchSource.summary(URI.create("https://example.com/a"), "A", "summary", Optional.of(NOW));

        assertThatThrownBy(() -> WebSearchSource.summary(URI.create("file:///etc/passwd"), "A", "summary",
                Optional.empty()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("HTTP(S)");
        assertThatThrownBy(() -> WebSearchSource.summary(URI.create("https://user@example.com/a"), "A", "summary",
                Optional.empty()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("user information");
        assertThatThrownBy(() -> new WebSearchResponse(List.of(source, source), NOW, Optional.empty()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("duplicate URLs");
    }

    @Test
    void acceptsUrlOnlySourcesWithoutInventingProviderEvidence() {
        WebSearchSource source = WebSearchSource.urlOnly(URI.create("https://example.com/url-only"));

        assertThat(source.title()).isEmpty();
        assertThat(source.snippet()).isEmpty();
        assertThat(new WebSearchResponse(List.of(source), NOW, Optional.empty()).sources()).containsExactly(source);
    }

    @Test
    void keepsProviderTokenDimensionsIndependent() {
        WebSearchUsage usage =
                new WebSearchUsage(OptionalLong.of(1), OptionalLong.of(2), OptionalLong.of(3), OptionalLong.of(5));

        assertThat(usage.cacheReadTokens()).hasValue(5);
    }
}
