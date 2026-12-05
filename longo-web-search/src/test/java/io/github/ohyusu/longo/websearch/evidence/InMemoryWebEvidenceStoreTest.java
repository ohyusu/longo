package io.github.ohyusu.longo.websearch.evidence;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.websearch.WebAdapterIdentity;
import io.github.ohyusu.longo.websearch.WebPage;
import io.github.ohyusu.longo.websearch.WebSearchRequest;
import io.github.ohyusu.longo.websearch.WebSearchExecutionMode;
import io.github.ohyusu.longo.websearch.WebSearchSource;
import java.net.URI;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InMemoryWebEvidenceStoreTest {
    private static final Instant NOW = Instant.parse("2026-08-30T08:00:00Z");
    private static final RunId RUN = RunId.of("run-web-1");

    @Test
    void referencesAreDeterministicRunScopedAndFirstPageWins() {
        WebEvidence evidence = evidence(RUN, ToolCallId.of("call-search-1"));
        WebEvidence duplicate = evidence(RUN, ToolCallId.of("call-search-1"));
        InMemoryWebEvidenceStore store = new InMemoryWebEvidenceStore();

        assertThat(evidence.ref()).isEqualTo(duplicate.ref());
        assertThat(store.retain(evidence)).isEqualTo(evidence);
        assertThat(store.find(RUN, evidence.ref())).contains(evidence);
        assertThat(store.find(RunId.of("run-web-2"), evidence.ref())).isEmpty();

        WebPage first = new WebPage(evidence.source().url(), evidence.source().url(), "text/plain", "first body",
                NOW.plusSeconds(1), false);
        WebPage later = new WebPage(evidence.source().url(), evidence.source().url(), "text/plain", "later body",
                NOW.plusSeconds(2), false);
        WebEvidence retained = store.retainPage(RUN, evidence.ref(), first);
        WebEvidence afterRace = store.retainPage(RUN, evidence.ref(), later);

        assertThat(store.retain(duplicate)).isEqualTo(retained);
        WebEvidence forged = new WebEvidence(evidence.ref(), evidence.runId(), evidence.searchCallId(),
                evidence.sourceIndex(), evidence.backend(), WebSearchRequest.of("different", 5), evidence.source(),
                evidence.observedAt(), evidence.executionMode(), evidence.providerRequestId(), evidence.usage(),
                evidence.observationSha256(), Optional.empty(), Optional.empty());
        assertThatThrownBy(() -> store.retain(forged)).isInstanceOf(IllegalStateException.class);
        assertThat(afterRace).isEqualTo(retained);
        assertThat(afterRace.page()).contains(first);
        assertThat(afterRace.pageContentSha256()).hasValueSatisfying(value -> assertThat(value).hasSize(64));
    }

    private static WebEvidence evidence(RunId runId, ToolCallId callId) {
        WebSearchSource source = WebSearchSource.summary(URI.create("https://docs.example.com/source"), "Source",
                "evidence", Optional.of(NOW.minusSeconds(60)));
        return WebEvidence.observed(runId, callId, 0, new WebAdapterIdentity("test-search", "1"),
                WebSearchRequest.of("query", 5), source, NOW, WebSearchExecutionMode.LIVE,
                Optional.of("provider-request-1"), Optional.empty());
    }
}
