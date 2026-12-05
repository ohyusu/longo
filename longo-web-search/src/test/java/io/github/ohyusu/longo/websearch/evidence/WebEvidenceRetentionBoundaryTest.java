package io.github.ohyusu.longo.websearch.evidence;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.websearch.WebAdapterIdentity;
import io.github.ohyusu.longo.websearch.WebPage;
import io.github.ohyusu.longo.websearch.WebSearchExecutionMode;
import io.github.ohyusu.longo.websearch.WebSearchRequest;
import io.github.ohyusu.longo.websearch.WebSearchSource;
import java.net.URI;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WebEvidenceRetentionBoundaryTest {
    private static final int MAX_BYTES = 16 * 1_024 * 1_024;
    private static final Instant NOW = Instant.parse("2026-10-27T08:00:00Z");

    @Test
    void rejectsAnOversizedResolvedUrlWithoutReplacingTheOriginalObservation() {
        RunId run = RunId.of("web-evidence-retention-run");
        URI sourceUrl = URI.create("https://docs.example.com/source");
        WebEvidence original = WebEvidence.observed(run, ToolCallId.of("web-evidence-retention-call"), 0,
                new WebAdapterIdentity("retention-test", "1"), WebSearchRequest.of("query", 5),
                WebSearchSource.urlOnly(sourceUrl), NOW, WebSearchExecutionMode.LIVE,
                Optional.empty(), Optional.empty());
        var store = new InMemoryWebEvidenceStore(100, MAX_BYTES);
        store.retain(original);
        URI oversizedUrl = URI.create("https://docs.example.com/" + "x".repeat(MAX_BYTES));
        WebPage oversized = new WebPage(sourceUrl, oversizedUrl, "text/plain", "x", NOW.plusSeconds(1), false);

        assertThatThrownBy(() -> store.retainPage(run, original.ref(), oversized))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("retention byte bound");
        WebEvidence afterRejection = store.find(run, original.ref()).orElseThrow();
        assertThat(afterRejection.equals(original)).as("the original observation survives rejected enrichment").isTrue();
        assertThat(afterRejection.page().isEmpty()).isTrue();

        WebPage small = new WebPage(sourceUrl, sourceUrl, "text/plain", "small page", NOW.plusSeconds(2), false);
        WebEvidence retained = store.retainPage(run, original.ref(), small);
        assertThat(retained.page().orElseThrow().equals(small)).isTrue();
        assertThat(store.find(run, original.ref()).orElseThrow().equals(retained)).isTrue();
    }
}
