package io.github.ohyusu.longo.websearch.evidence;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.websearch.WebAdapterIdentity;
import io.github.ohyusu.longo.websearch.WebPage;
import io.github.ohyusu.longo.websearch.WebSearchExecutionMode;
import io.github.ohyusu.longo.websearch.WebSearchRequest;
import io.github.ohyusu.longo.websearch.WebSearchSource;
import io.github.ohyusu.longo.websearch.WebSearchUsage;
import java.net.URI;
import java.time.Instant;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WebEvidenceIdentityTest {
    private static final Instant NOW = Instant.parse("2026-10-27T08:00:00Z");
    private static final RunId RUN = RunId.of("web-evidence-identity-run");
    private static final ToolCallId CALL = ToolCallId.of("web-evidence-identity-call");
    private static final URI URL = URI.create("https://docs.example.com/source");

    @Test
    void absentAndPresentEmptyContentHaveDistinctObservationIdentities() {
        WebEvidence absent = evidence(Optional.empty(), Optional.empty());
        WebEvidence empty = evidence(Optional.empty(), Optional.of(""));

        assertThat(empty.observationSha256()).isNotEqualTo(absent.observationSha256());
        assertThat(empty.ref()).isNotEqualTo(absent.ref());
        var store = new InMemoryWebEvidenceStore();
        assertThat(store.retain(absent)).isEqualTo(absent);
        assertThat(store.retain(empty)).isEqualTo(empty);
        assertThat(store.find(RUN, absent.ref())).contains(absent);
        assertThat(store.find(RUN, empty.ref())).contains(empty);
    }

    @Test
    void absentAndPresentEmptySnippetHaveDistinctObservationIdentities() {
        WebEvidence absent = evidence(Optional.empty(), Optional.empty());
        WebEvidence empty = evidence(Optional.of(""), Optional.empty());

        assertThat(empty.observationSha256()).isNotEqualTo(absent.observationSha256());
        assertThat(empty.ref()).isNotEqualTo(absent.ref());
        var store = new InMemoryWebEvidenceStore();
        assertThat(store.retain(absent)).isEqualTo(absent);
        assertThat(store.retain(empty)).isEqualTo(empty);
    }

    @Test
    void absentAndPresentUnknownUsageHaveDistinctObservationIdentities() {
        WebEvidence absent = evidence(Optional.empty(), Optional.empty());
        WebSearchUsage unknown = new WebSearchUsage(OptionalLong.empty(), OptionalLong.empty(),
                OptionalLong.empty(), OptionalLong.empty());
        WebEvidence present = WebEvidence.observed(absent.runId(), absent.searchCallId(), absent.sourceIndex(),
                absent.backend(), absent.request(), absent.source(), absent.observedAt(), absent.executionMode(),
                absent.providerRequestId(), Optional.of(unknown));

        assertThat(present.observationSha256()).isNotEqualTo(absent.observationSha256());
        assertThat(present.ref()).isNotEqualTo(absent.ref());
        var store = new InMemoryWebEvidenceStore();
        assertThat(store.retain(absent)).isEqualTo(absent);
        assertThat(store.retain(present)).isEqualTo(present);
    }

    @Test
    void identicalObservationReplaysTheFirstPageAndConflictingContentIsRejected() {
        WebEvidence original = evidence(Optional.of("snippet"), Optional.empty());
        var store = new InMemoryWebEvidenceStore();
        assertThat(store.retain(original)).isEqualTo(original);
        WebPage page = new WebPage(URL, URL, "text/plain", "first page", NOW.plusSeconds(1), false);
        WebEvidence retained = store.retainPage(RUN, original.ref(), page);

        assertThat(store.retain(evidence(Optional.of("snippet"), Optional.empty()))).isEqualTo(retained);
        WebSearchSource changed = new WebSearchSource(URL, Optional.empty(), Optional.of("snippet"),
                Optional.empty(), Optional.of("different source content"));
        WebEvidence conflict = new WebEvidence(original.ref(), original.runId(), original.searchCallId(),
                original.sourceIndex(), original.backend(), original.request(), changed, original.observedAt(),
                original.executionMode(), original.providerRequestId(), original.usage(), original.observationSha256(),
                Optional.empty(), Optional.empty());
        assertThatThrownBy(() -> store.retain(conflict)).isInstanceOf(IllegalStateException.class);
        assertThat(store.find(RUN, original.ref())).contains(retained);
        assertThat(retained.page()).contains(page);
    }

    private static WebEvidence evidence(Optional<String> snippet, Optional<String> content) {
        WebSearchSource source = new WebSearchSource(URL, Optional.empty(), snippet, Optional.empty(), content);
        return WebEvidence.observed(RUN, CALL, 0, new WebAdapterIdentity("identity-test", "1"),
                WebSearchRequest.of("query", 5), source, NOW, WebSearchExecutionMode.LIVE,
                Optional.of("provider-request-1"), Optional.empty());
    }
}
