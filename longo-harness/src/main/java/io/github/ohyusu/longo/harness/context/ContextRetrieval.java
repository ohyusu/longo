package io.github.ohyusu.longo.harness.context;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import io.github.ohyusu.longo.harness.context.ContextRetrievalCandidate.Omission;
import io.github.ohyusu.longo.harness.context.ContextRetrievalCandidate.OmissionReason;
import io.github.ohyusu.longo.harness.context.ContextRetrievalCandidate.Selection;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** Authorization-before-read and filtering-before-ranking; called outside owner locks and bounded by the owner. @hidden */
public final class ContextRetrieval {
    private ContextRetrieval() {}

    /**
     * Prepares a bounded candidate from borrowed, owner-authorized sources.
     * Query authorization precedes each read; document authorization and expiry filtering
     * precede ranking. The owner supplies the bounded callback facility and separately
     * rechecks authority and adopts the candidate; this method creates no executor or retry policy.
     *
     * @param query original Session-bound query, cancellation token, and deadline
     * @param bindings one through 16 distinct trusted source bindings
     * @param maximumSourceItems aggregate source-item limit from one through 65536
     * @param maximumCandidateBytes encoded candidate limit from one through 1048576 bytes
     * @param clock clock used to enforce the original deadline and document expiry
     * @return a stage for the original bounded selection, or a failed stage when a read or subsequent validation fails
     * @throws IllegalArgumentException if the source configuration or configured bounds are invalid
     */
    public static CompletionStage<ContextRetrievalCandidate> prepare(ContextRetrievalQuery query,
            List<ContextRetrievalBinding> bindings, int maximumSourceItems, int maximumCandidateBytes, Clock clock) {
        Objects.requireNonNull(query, "query");
        Objects.requireNonNull(clock, "clock");
        List<ContextRetrievalBinding> exact = List.copyOf(bindings);
        if (exact.isEmpty() || exact.size() > 16 || maximumSourceItems < 1 || maximumSourceItems > 65_536
                || maximumCandidateBytes < 1 || maximumCandidateBytes > 1_048_576)
            throw new IllegalArgumentException("Retrieval bound");
        var ids = new HashSet<String>();
        if (exact.stream().anyMatch(binding -> !ids.add(binding.id())))
            throw new IllegalArgumentException("Duplicate retrieval source");
        var results = new ArrayList<CompletableFuture<SourceResult>>();
        var observedItems = new AtomicInteger();
        var observedBytes = new AtomicLong();
        // Reader callbacks must run under the owner's existing bounded external-call facility.
        // This component never creates an executor or a second lifetime authority.
        for (ContextRetrievalBinding binding : exact) {
            try {
                requireActive(query, clock);
                if (!binding.queryAllowed().test(query)) {
                    results.add(CompletableFuture.completedFuture(new SourceResult(binding, List.of(), false)));
                    continue;
                }
                CompletionStage<List<ContextRetrievedDocument>> read = Objects.requireNonNull(
                        binding.reader().apply(query), "Source reader returned no stage");
                results.add(read.thenApply(documents -> {
                    Objects.requireNonNull(documents, "Source reader returned no documents");
                    int advertisedSize = documents.size();
                    if (advertisedSize > maximumSourceItems)
                        throw new IllegalArgumentException("Aggregate source item bound");
                    var captured = new ArrayList<ContextRetrievedDocument>(advertisedSize);
                    // Reader results may be mutable. Validate and capture the same bounded
                    // traversal; a later copy of the reader's list could contain uncounted data.
                    for (ContextRetrievedDocument document : documents) {
                        Objects.requireNonNull(document, "Source document");
                        if (observedItems.incrementAndGet() > maximumSourceItems)
                            throw new IllegalArgumentException("Aggregate source item bound");
                        if (observedBytes.addAndGet(document.text().getBytes(StandardCharsets.UTF_8).length)
                                > 16_777_216) throw new IllegalArgumentException("Source byte bound");
                        captured.add(document);
                    }
                    return new SourceResult(binding, List.copyOf(captured), true);
                }).toCompletableFuture());
            } catch (RuntimeException failure) {
                // Keep already-started reads observable. No retry or cancellation is inferred here.
                results.add(CompletableFuture.failedFuture(failure));
                break;
            }
        }
        return CompletableFuture.allOf(results.toArray(CompletableFuture[]::new)).thenApply(ignored -> {
            requireActive(query, clock);
            var selected = new ArrayList<Selection>();
            var omitted = new ArrayList<Omission>();
            int count = 0;
            for (var stage : results) {
                SourceResult source = stage.join();
                ContextRetrievalBinding binding = source.binding();
                boolean queryAllowed = source.read() && binding.queryAllowed().test(query);
                if (!queryAllowed) {
                    omitted.add(new Omission(binding.id(), "", OmissionReason.QUERY_NOT_AUTHORIZED));
                    continue;
                }
                var documentIds = new HashSet<String>();
                for (ContextRetrievedDocument document : source.documents()) {
                    if (++count > maximumSourceItems) throw new IllegalArgumentException("Aggregate source item bound");
                    if (!documentIds.add(document.id())) throw new IllegalArgumentException("Duplicate source document");
                    if (!binding.documentAllowed().test(query, document)) {
                        omitted.add(new Omission(binding.id(), document.id(), OmissionReason.DOCUMENT_NOT_AUTHORIZED));
                        continue;
                    }
                    if (document.expiresAt().filter(expiry -> !clock.instant().isBefore(expiry)).isPresent()) {
                        omitted.add(new Omission(binding.id(), document.id(), OmissionReason.EXPIRED));
                        continue;
                    }
                    requireActive(query, clock);
                    if (!binding.queryAllowed().test(query)) throw new IllegalStateException("Context source invalidated");
                    selected.add(new Selection(binding, document, binding.ranker().applyAsDouble(query, document)));
                }
            }
            selected.sort(Comparator.comparingDouble(Selection::score).reversed()
                    .thenComparing(value -> value.binding().id()).thenComparing(value -> value.document().id())
                    .thenComparing(value -> value.document().revision()));
            for (int index = query.maxItems(); index < selected.size(); index++) {
                Selection value = selected.get(index);
                omitted.add(new Omission(value.binding().id(), value.document().id(), OmissionReason.RANK_LIMIT));
            }
            return new ContextRetrievalCandidate(query,
                    selected.subList(0, Math.min(query.maxItems(), selected.size())), omitted, maximumCandidateBytes, clock);
        }).minimalCompletionStage();
    }

    private static void requireActive(ContextRetrievalQuery query, Clock clock) {
        if (query.cancellation().isCancellationRequested() || !clock.instant().isBefore(query.deadline()))
            throw new IllegalStateException("Context retrieval window closed");
    }

    private record SourceResult(ContextRetrievalBinding binding, List<ContextRetrievedDocument> documents, boolean read) {}
}
