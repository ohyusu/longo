package io.github.ohyusu.longo.harness.context;

import java.nio.charset.StandardCharsets;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ContextRetrievalTest {
    private final Instant now = Instant.parse("2026-10-27T00:00:00Z");
    private final Clock clock = Clock.fixed(now, ZoneOffset.UTC);

    @Test
    void confirmedSelectionRetainsItsTimeAfterDeadlineWhileUseStillChecksRevocation() {
        var allowed = new AtomicBoolean(true);
        var binding = new ContextRetrievalBinding("source", "g1", query -> allowed.get(),
                query -> CompletableFuture.completedFuture(List.of(doc("original", "exact"))),
                (query, document) -> true, (query, document) -> 1);
        var candidate = ContextRetrieval.prepare(query(1, new AtomicBoolean()), List.of(binding), 4, 8192, clock)
                .toCompletableFuture().join();
        assertThat(candidate.confirmedAt()).isEqualTo(now);
        assertThat(candidate.current(now.plusSeconds(120))).isTrue();
        allowed.set(false);
        assertThat(candidate.current(now.plusSeconds(120))).isFalse();
        assertThat(candidate.confirmedAt()).isEqualTo(now);
    }

    @Test
    void permissionPrecedesReadingAndDocumentFilteringPrecedesRanking() {
        var deniedReads = new AtomicInteger();
        var allowedReads = new AtomicInteger();
        var ranked = new ArrayList<String>();
        var denied = new ContextRetrievalBinding("denied", "g1", query -> false, query -> {
            deniedReads.incrementAndGet();
            return CompletableFuture.completedFuture(List.of(doc("secret", "100000")));
        }, (query, document) -> true, (query, document) -> { throw new AssertionError("Denied source ranked"); });
        var allowed = new ContextRetrievalBinding("allowed", "g1", query -> true, query -> {
            allowedReads.incrementAndGet();
            return CompletableFuture.completedFuture(List.of(doc("b", "3"), doc("forbidden", "1000"),
                    doc("a", "3"), doc("low", "1"),
                    new ContextRetrievedDocument("expired", "v1", "10000", Optional.of(now))));
        }, (query, document) -> !document.id().equals("forbidden"), (query, document) -> {
            ranked.add(document.id());
            return Double.parseDouble(document.text());
        });
        var result = ContextRetrieval.prepare(query(2, new AtomicBoolean()), List.of(denied, allowed), 10, 8192, clock)
                .toCompletableFuture().join();
        assertThat(deniedReads).hasValue(0);
        assertThat(allowedReads).hasValue(1);
        assertThat(ranked).containsExactly("b", "a", "low");
        assertThat(result.selected()).extracting(value -> value.document().id()).containsExactly("a", "b");
        assertThat(result.omitted()).extracting(ContextRetrievalCandidate.Omission::reason).containsExactly(
                ContextRetrievalCandidate.OmissionReason.QUERY_NOT_AUTHORIZED,
                ContextRetrievalCandidate.OmissionReason.DOCUMENT_NOT_AUTHORIZED,
                ContextRetrievalCandidate.OmissionReason.EXPIRED,
                ContextRetrievalCandidate.OmissionReason.RANK_LIMIT);
        String content = new String(result.content().bytes(), StandardCharsets.UTF_8);
        assertThat(content).doesNotContain("secret", "forbidden", "1000", "expired");
        assertThat(result.current(now)).isTrue();
    }

    @Test
    void revocationDuringReadPreventsRankingAndReadyCandidateRechecksItsExactVersion() {
        var allowed = new AtomicBoolean(true);
        var currentVersion = new AtomicBoolean(true);
        var cancelled = new AtomicBoolean();
        var pending = new CompletableFuture<List<ContextRetrievedDocument>>();
        var reads = new AtomicInteger();
        var ranks = new AtomicInteger();
        var binding = new ContextRetrievalBinding("source", "g1", query -> allowed.get(), query -> {
            reads.incrementAndGet(); return pending;
        }, (query, document) -> currentVersion.get(), (query, document) -> { ranks.incrementAndGet(); return 1; });
        var first = ContextRetrieval.prepare(query(1, cancelled), List.of(binding), 4, 8192, clock);
        allowed.set(false);
        pending.complete(List.of(doc("original", "retained exact text")));
        assertThat(first.toCompletableFuture().join().selected()).isEmpty();
        assertThat(ranks).hasValue(0);
        allowed.set(true);
        var ready = ContextRetrieval.prepare(query(1, cancelled), List.of(binding), 4, 8192, clock).toCompletableFuture().join();
        byte[] originalManifest = ready.manifest().bytes();
        assertThat(ready.current(now)).isTrue();
        currentVersion.set(false);
        assertThat(ready.current(now)).isFalse();
        currentVersion.set(true);
        cancelled.set(true);
        assertThat(ready.current(now)).isFalse();
        assertThat(ready.manifest().bytes()).containsExactly(originalManifest);
        assertThat(reads).hasValue(2);
        assertThat(ranks).hasValue(1);
    }

    @Test
    void aggregateBoundRejectsBeforeRankingAndCancellingObservationDoesNotCancelOriginalRead() {
        var ranks = new AtomicInteger();
        var left = new CompletableFuture<List<ContextRetrievedDocument>>();
        var right = new CompletableFuture<List<ContextRetrievedDocument>>();
        var a = binding("a", left, ranks);
        var b = binding("b", right, ranks);
        var stage = ContextRetrieval.prepare(query(1, new AtomicBoolean()), List.of(a, b), 1, 8192, clock);
        var detached = stage.toCompletableFuture();
        detached.cancel(true);
        assertThat(left).isNotCancelled();
        assertThat(right).isNotCancelled();
        left.complete(List.of(doc("one", "a")));
        right.complete(List.of(doc("two", "b")));
        assertThatThrownBy(() -> stage.toCompletableFuture().join()).hasRootCauseMessage("Aggregate source item bound");
        assertThat(ranks).hasValue(0);
    }

    @Test
    void documentByteLimitPreservesAsciiChineseAndSupplementaryText() {
        for (String exact : List.of("a".repeat(262_144), "\u4e2d".repeat(87_381) + "a",
                "\uD83D\uDE00".repeat(65_536))) {
            assertThat(doc("boundary", exact).text()).isSameAs(exact);
            assertThatThrownBy(() -> doc("oversized", exact + "a"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Context document text bound");
        }
    }

    private ContextRetrievalBinding binding(String id, CompletableFuture<List<ContextRetrievedDocument>> response,
            AtomicInteger ranks) {
        return new ContextRetrievalBinding(id, "g1", query -> true, query -> response,
                (query, document) -> true, (query, document) -> { ranks.incrementAndGet(); return 1; });
    }

    private ContextRetrievedDocument doc(String id, String text) {
        return new ContextRetrievedDocument(id, "v1", text, Optional.empty());
    }

    private ContextRetrievalQuery query(int maximum, AtomicBoolean cancelled) {
        return new ContextRetrievalQuery(SessionRef.of("scope", "session"), CommandRef.of("scope", "operation"),
                new CommandIntentInput.IntentActor("tenant", "actor", CommandIntentInput.ActorKind.SERVICE),
                "facts", maximum, now.plusSeconds(60), cancelled::get);
    }
}
