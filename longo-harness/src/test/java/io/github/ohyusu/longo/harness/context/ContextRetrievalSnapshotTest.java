package io.github.ohyusu.longo.harness.context;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class ContextRetrievalSnapshotTest {
    private static final int MAX_DOCUMENT_BYTES = 262_144;
    private static final int MAX_CANDIDATE_BYTES = 1_048_576;
    private static final Instant NOW = Instant.parse("2026-10-28T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void replacementAfterIteratorCaptureCannotIntroduceUncountedDocuments() {
        var replacement = documents(65, "x".repeat(MAX_DOCUMENT_BYTES));
        assertThat((long) replacement.size() * MAX_DOCUMENT_BYTES).isGreaterThan(16_777_216);
        var original = document("observed", "small original text");
        var source = new ChangingDocuments(List.of(original), replacement, false);
        var ranked = new ArrayList<String>();
        var binding = binding("source", CompletableFuture.completedFuture(source), ranked);

        var result = ContextRetrieval.prepare(query(), List.of(binding), 128, MAX_CANDIDATE_BYTES, CLOCK)
                .toCompletableFuture().join();

        assertThat(source).hasSize(65);
        assertThat(ranked).containsExactly("observed");
        assertThat(result.selected()).extracting(value -> value.document().id()).containsExactly("observed");
        assertThat(result.selected().get(0).document()).isSameAs(original);
    }

    @Test
    void growthBeforeIteratorCaptureIsCountedBeforeAnyRanking() {
        var source = new ChangingDocuments(List.of(document("initial", "small")), documents(5, "replacement"), true);
        var ranked = new ArrayList<String>();
        var binding = binding("source", CompletableFuture.completedFuture(source), ranked);

        var result = ContextRetrieval.prepare(query(), List.of(binding), 4, MAX_CANDIDATE_BYTES, CLOCK);

        assertThatThrownBy(() -> result.toCompletableFuture().join()).hasRootCauseMessage("Aggregate source item bound");
        assertThat(ranked).isEmpty();
    }

    @Test
    void exactAggregateByteBoundaryStillRanksTheCapturedDocuments() {
        var ranked = new ArrayList<String>();
        var binding = binding("source", CompletableFuture.completedFuture(documents(64, "x".repeat(MAX_DOCUMENT_BYTES))), ranked);

        var result = ContextRetrieval.prepare(query(), List.of(binding), 128, MAX_CANDIDATE_BYTES, CLOCK)
                .toCompletableFuture().join();

        assertThat(ranked).hasSize(64);
        assertThat(result.selected()).extracting(value -> value.document().id()).containsExactly("doc_000");
        assertThat(result.omitted()).hasSize(63);
    }

    @Test
    void excessiveAggregateBytesAreRejectedBeforeAnyRanking() {
        var ranked = new ArrayList<String>();
        var binding = binding("source", CompletableFuture.completedFuture(documents(65, "x".repeat(MAX_DOCUMENT_BYTES))), ranked);

        var result = ContextRetrieval.prepare(query(), List.of(binding), 128, MAX_CANDIDATE_BYTES, CLOCK);

        assertThatThrownBy(() -> result.toCompletableFuture().join()).hasRootCauseMessage("Source byte bound");
        assertThat(ranked).isEmpty();
    }

    @Test
    void aggregateByteRejectionWaitsForOtherOriginalReadsWithoutCancellingThem() {
        var left = new CompletableFuture<List<ContextRetrievedDocument>>();
        var right = new CompletableFuture<List<ContextRetrievedDocument>>();
        var pending = new CompletableFuture<List<ContextRetrievedDocument>>();
        var ranked = new ArrayList<String>();
        var result = ContextRetrieval.prepare(query(), List.of(binding("left", left, ranked),
                binding("right", right, ranked), binding("pending", pending, ranked)),
                128, MAX_CANDIDATE_BYTES, CLOCK);
        String text = "x".repeat(MAX_DOCUMENT_BYTES);

        left.complete(documents(32, text));
        right.complete(documents(33, text));

        assertThat(result.toCompletableFuture()).isNotDone();
        assertThat(pending).isNotDone().isNotCancelled();
        assertThat(ranked).isEmpty();
        pending.complete(List.of());

        assertThatThrownBy(() -> result.toCompletableFuture().join()).hasRootCauseMessage("Source byte bound");
        assertThat(pending).isNotCancelled();
        assertThat(ranked).isEmpty();
    }

    @Test
    void laterMutationWhileAnotherSourceIsPendingCannotReplaceTheCapturedInput() {
        var original = document("observed", "original source text");
        var mutable = new CopyOnWriteArrayList<>(List.of(original));
        var pending = new CompletableFuture<List<ContextRetrievedDocument>>();
        var ranked = new ArrayList<String>();
        var first = binding("first", CompletableFuture.completedFuture(mutable), ranked);
        var second = binding("second", pending, ranked);

        var result = ContextRetrieval.prepare(query(), List.of(first, second), 4, MAX_CANDIDATE_BYTES, CLOCK);
        mutable.clear();
        mutable.add(document("replacement", "later source text"));
        pending.complete(List.of());

        assertThat(result.toCompletableFuture().join().selected())
                .extracting(value -> value.document().id()).containsExactly("observed");
        assertThat(ranked).containsExactly("observed");
    }

    private ContextRetrievalBinding binding(String id,
            CompletableFuture<? extends List<ContextRetrievedDocument>> result, List<String> ranked) {
        return new ContextRetrievalBinding(id, "generation", query -> true,
                query -> result.thenApply(value -> value), (query, document) -> true,
                (query, document) -> { ranked.add(document.id()); return 1; });
    }

    private static List<ContextRetrievedDocument> documents(int count, String text) {
        var result = new ArrayList<ContextRetrievedDocument>(count);
        for (int i = 0; i < count; i++) result.add(document("doc_%03d".formatted(i), text));
        return List.copyOf(result);
    }

    private static ContextRetrievedDocument document(String id, String text) {
        return new ContextRetrievedDocument(id, "revision", text, Optional.empty());
    }

    private static ContextRetrievalQuery query() {
        return new ContextRetrievalQuery(SessionRef.of("scope", "session"), CommandRef.of("scope", "operation"),
                new CommandIntentInput.IntentActor("tenant", "actor", CommandIntentInput.ActorKind.SERVICE),
                "facts", 1, NOW.plusSeconds(60), () -> false);
    }

    /** Models a valid copy-on-write snapshot while its backing collection changes at a known point. */
    private static final class ChangingDocuments extends CopyOnWriteArrayList<ContextRetrievedDocument> {
        private final List<ContextRetrievedDocument> replacement;
        private final boolean changeBeforeSnapshot;
        private final AtomicBoolean changed = new AtomicBoolean();

        ChangingDocuments(List<ContextRetrievedDocument> initial, List<ContextRetrievedDocument> replacement,
                boolean changeBeforeSnapshot) {
            super(initial);
            this.replacement = replacement;
            this.changeBeforeSnapshot = changeBeforeSnapshot;
        }

        @Override public Iterator<ContextRetrievedDocument> iterator() {
            if (changeBeforeSnapshot) replaceOnce();
            var snapshot = super.iterator();
            if (!changeBeforeSnapshot) replaceOnce();
            return snapshot;
        }

        private void replaceOnce() {
            if (changed.compareAndSet(false, true)) {
                clear();
                addAll(replacement);
            }
        }
    }
}
