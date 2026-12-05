package io.github.ohyusu.longo.harness.context;

import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.api.wire.MemoryCodec;
import java.time.Instant;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Bounded retrieval facts. An owner must recheck current use authority and select under its own CAS. @hidden */
public final class ContextRetrievalCandidate {
    /** One ranked, exact source revision; the live binding is retained only inside the trusted owner. */
    public record Selection(ContextRetrievalBinding binding, ContextRetrievedDocument document, double score) {
        /**
         * Retains one exact document revision and its trusted binding with a finite rank.
         *
         * @param binding borrowed source binding used for the original selection
         * @param document exact immutable source document revision
         * @param score finite ranking score
         * @throws IllegalArgumentException if the score is not finite
         */
        public Selection {
            Objects.requireNonNull(binding, "binding");
            Objects.requireNonNull(document, "document");
            if (!Double.isFinite(score)) throw new IllegalArgumentException("Nonfinite retrieval score");
        }
        @Override public String toString() { return "ContextSelection[redacted]"; }
    }

    /** Why an original source or document was excluded without retaining its body in the omission. */
    public enum OmissionReason {
        /** The source query was not authorized at the relevant current check. */
        QUERY_NOT_AUTHORIZED,
        /** The source binding denied use of this document before ranking. */
        DOCUMENT_NOT_AUTHORIZED,
        /** The document had reached its source-provided expiry. */
        EXPIRED,
        /** The ranked document fell outside the query's requested item limit. */
        RANK_LIMIT
    }

    /** Omission facts retain identity and reason, never a rejected document's body. */
    public record Omission(String sourceId, String documentId, OmissionReason reason) {
        /**
         * Records an exclusion using identities and a reason, without a rejected document body.
         *
         * @param sourceId original source identity
         * @param documentId document identity, or empty when the query was rejected before reading
         * @param reason reason for exclusion
         */
        public Omission { Objects.requireNonNull(sourceId); Objects.requireNonNull(documentId); Objects.requireNonNull(reason); }
    }

    private final ContextRetrievalQuery query;
    private final List<Selection> selected;
    private final List<Omission> omitted;
    private final CanonicalMaterial manifest;
    private final CanonicalMaterial content;
    private final Instant confirmedAt;

    ContextRetrievalCandidate(ContextRetrievalQuery query, List<Selection> selected, List<Omission> omitted,
            int maximumCandidateBytes, Clock clock) {
        this.query = Objects.requireNonNull(query, "query");
        this.selected = List.copyOf(selected);
        this.omitted = List.copyOf(omitted);
        this.content = InternalMaterialCodec.encode(Map.of("schema", "cfa.retrieved-context/1", "documents",
                selected.stream().map(value -> Map.of("sourceId", value.binding().id(),
                        "sourceGeneration", value.binding().generation(), "document", value.document().fields())).toList()),
                maximumCandidateBytes);
        this.manifest = InternalMaterialCodec.encode(Map.of("schema", "cfa.retrieval-manifest/1",
                "sessionRef", MemoryCodec.session(query.session()),
                "operation", Map.of("scope", query.operation().scope(), "commandId", query.operation().commandId()),
                "queryRef", InternalMaterialCodec.encode(Map.of("query", query.text()), 131_072).digest(),
                "contentRef", content.digest(),
                "selected", selected.stream().map(value -> Map.of("sourceId", value.binding().id(),
                        "generation", value.binding().generation(), "documentId", value.document().id(),
                        "revision", value.document().revision(), "materialRef", value.document().materialRef(),
                        "score", Double.toString(value.score()))).toList(),
                "omitted", omitted.stream().map(value -> Map.of("sourceId", value.sourceId(),
                        "documentId", value.documentId(), "reason", value.reason().name())).toList()), 4_194_304);
        this.confirmedAt = Objects.requireNonNull(clock, "clock").instant();
        if (!confirmedAt.isBefore(query.deadline()) || !current(confirmedAt))
            throw new IllegalStateException("Context retrieval window closed or source invalidated");
    }

    /**
     * Returns the immutable original ranked selection.
     *
     * @return the selected exact document revisions and their borrowed bindings
     */
    public List<Selection> selected() { return selected; }
    /**
     * Returns the immutable original exclusion facts.
     *
     * @return source and document identities with their original omission reasons
     */
    public List<Omission> omitted() { return omitted; }
    /**
     * Returns the canonical original selection manifest.
     *
     * @return manifest binding the query, content, selected revisions, ranks, and omissions
     */
    public CanonicalMaterial manifest() { return manifest; }
    /**
     * Returns the canonical original retrieved-content material.
     *
     * @return bounded content encoding the selected source generations and document fields
     */
    public CanonicalMaterial content() { return content; }
    /**
     * Returns the original selection time; a delayed owner callback cannot reinterpret this fact.
     *
     * @return the time recorded when the original candidate was confirmed
     */
    public Instant confirmedAt() { return confirmedAt; }

    /**
     * Rechecks cancellation, selected-document expiry, and current binding permissions.
     * This method does not re-read or re-rank sources, refresh the original deadline, or
     * admit an adoption. The owner remains responsible for its original admission boundary.
     *
     * @param now time at which selected-document expiry is evaluated
     * @return whether cancellation is absent and every selected document remains unexpired and permitted
     */
    public boolean current(Instant now) {
        Objects.requireNonNull(now, "now");
        if (query.cancellation().isCancellationRequested()) return false;
        for (Selection selection : selected) {
            if (selection.document().expiresAt().filter(expiry -> !now.isBefore(expiry)).isPresent()
                    || !selection.binding().queryAllowed().test(query)
                    || !selection.binding().documentAllowed().test(query, selection.document())) return false;
        }
        return true;
    }

    @Override public String toString() { return "ContextRetrievalCandidate[selected=" + selected.size() + ']'; }
}
