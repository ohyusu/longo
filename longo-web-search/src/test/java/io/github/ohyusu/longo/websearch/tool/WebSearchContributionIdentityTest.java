package io.github.ohyusu.longo.websearch.tool;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessRuntimeIdentity;
import io.github.ohyusu.longo.websearch.WebAdapterIdentity;
import io.github.ohyusu.longo.websearch.WebPage;
import io.github.ohyusu.longo.websearch.WebPageFetcher;
import io.github.ohyusu.longo.websearch.WebSearchBackend;
import io.github.ohyusu.longo.websearch.WebSearchCapabilities;
import io.github.ohyusu.longo.websearch.WebSearchContext;
import io.github.ohyusu.longo.websearch.WebSearchRequest;
import io.github.ohyusu.longo.websearch.WebSearchResponse;
import io.github.ohyusu.longo.websearch.evidence.InMemoryWebEvidenceStore;
import io.github.ohyusu.longo.websearch.evidence.WebEvidence;
import io.github.ohyusu.longo.websearch.evidence.WebEvidenceRef;
import io.github.ohyusu.longo.websearch.evidence.WebEvidenceStore;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class WebSearchContributionIdentityTest {
    private static final Instant NOW = Instant.parse("2026-11-18T00:00:00Z");

    @Test
    void distinctAcceptedBackendRevisionsRemainDistinctInHarness() {
        List<HarnessRuntimeIdentity> identities = List.of(
                String.valueOf((char) 0xd800), String.valueOf((char) 0xd801), "?").stream()
                .map(revision -> runtime(WebSearchToolProvider.builder(backend(revision)).build()))
                .toList();

        assertThat(identities).doesNotHaveDuplicates();
    }

    @Test
    void fetcherIdentityFieldsRetainTheirBoundariesInHarness() {
        WebAdapterIdentity left = new WebAdapterIdentity("fetch, revision=one", "two");
        WebAdapterIdentity right = new WebAdapterIdentity("fetch", "one, revision=two");
        assertThat(left).isNotEqualTo(right);
        WebSearchToolProvider first = WebSearchToolProvider.builder(backend("v1"))
                .pageFetcher(fetcher(left)).build();
        WebSearchToolProvider second = WebSearchToolProvider.builder(backend("v1"))
                .pageFetcher(fetcher(right)).build();

        assertThat(runtime(first)).isNotEqualTo(runtime(second));
    }

    @Test
    void evidenceStoreIdentityFieldsRetainTheirBoundariesInHarness() {
        WebAdapterIdentity left = new WebAdapterIdentity("store, revision=one", "two");
        WebAdapterIdentity right = new WebAdapterIdentity("store", "one, revision=two");
        assertThat(left).isNotEqualTo(right);
        WebSearchToolProvider first = WebSearchToolProvider.builder(backend("v1"))
                .evidenceStore(new IdentifiedStore(left)).build();
        WebSearchToolProvider second = WebSearchToolProvider.builder(backend("v1"))
                .evidenceStore(new IdentifiedStore(right)).build();

        assertThat(runtime(first)).isNotEqualTo(runtime(second));
    }

    @Test
    void equalExactCompositionHasTheSameHarnessIdentity() {
        WebAdapterIdentity page = new WebAdapterIdentity("fetch", "revision:one\n[fields]");
        WebAdapterIdentity store = new WebAdapterIdentity("store", "revision:two\n[fields]");
        WebSearchToolProvider first = WebSearchToolProvider.builder(backend("v1"))
                .pageFetcher(fetcher(page)).evidenceStore(new IdentifiedStore(store)).build();
        WebSearchToolProvider second = WebSearchToolProvider.builder(backend("v1"))
                .pageFetcher(fetcher(page)).evidenceStore(new IdentifiedStore(store)).build();

        assertThat(runtime(first)).isEqualTo(runtime(second));
    }

    private static HarnessRuntimeIdentity runtime(WebSearchToolProvider provider) {
        AgentHarness harness = AgentHarness.builder().toolProvider(provider).runtimeGeneration(1).build();
        return harness.runtimeIdentity();
    }

    private static WebSearchBackend backend(String revision) {
        WebAdapterIdentity identity = new WebAdapterIdentity("search", revision);
        return new WebSearchBackend() {
            @Override public WebAdapterIdentity identity() { return identity; }
            @Override public WebSearchCapabilities capabilities() { return WebSearchCapabilities.basic(10); }
            @Override public CompletionStage<WebSearchResponse> search(
                    WebSearchRequest request, WebSearchContext context) {
                return CompletableFuture.completedFuture(
                        new WebSearchResponse(List.of(), NOW, Optional.empty()));
            }
        };
    }

    private static WebPageFetcher fetcher(WebAdapterIdentity identity) {
        return new WebPageFetcher() {
            @Override public WebAdapterIdentity identity() { return identity; }
            @Override public CompletionStage<WebPage> fetch(URI url, WebSearchContext context) {
                return CompletableFuture.completedFuture(new WebPage(url, url, "text/plain", "retained", NOW, false));
            }
        };
    }

    private static final class IdentifiedStore implements WebEvidenceStore {
        private final WebAdapterIdentity identity;
        private final WebEvidenceStore delegate = new InMemoryWebEvidenceStore();

        private IdentifiedStore(WebAdapterIdentity identity) { this.identity = identity; }
        @Override public WebAdapterIdentity identity() { return identity; }
        @Override public WebEvidence retain(WebEvidence evidence) { return delegate.retain(evidence); }
        @Override public Optional<WebEvidence> find(RunId run, WebEvidenceRef ref) { return delegate.find(run, ref); }
        @Override public WebEvidence retainPage(RunId run, WebEvidenceRef ref, WebPage page) {
            return delegate.retainPage(run, ref, page);
        }
    }
}
