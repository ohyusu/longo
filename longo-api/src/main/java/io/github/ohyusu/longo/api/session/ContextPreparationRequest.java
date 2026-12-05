package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/** Closed preparation intent. Policy names select Host bindings, never model or permission authority. */
public sealed interface ContextPreparationRequest permits ContextPreparationRequest.Summary, ContextPreparationRequest.Retrieval {
    /** Closed preparation operation selected from a Host-bound policy. */
    enum Kind {
        /** Prepares a bounded summary with original model-attempt accounting. */
        SUMMARY,
        /** Prepares bounded retrieval results without inventing a model call. */
        RETRIEVAL
    }
    /**
     * Identifies the closed preparation operation.
     *
     * @return the summary or retrieval discriminator
     */
    Kind kind();
    /**
     * Identifies the original Turn owning this preparation intent.
     *
     * @return the non-null original Turn identity
     */
    TurnRef originTurn();
    /**
     * Returns the context revision the preparation is based on.
     *
     * @return the nonnegative expected context revision
     */
    long expectedContextRevision();
    /**
     * Returns the committed history boundary selected by the original intent.
     *
     * @return the nonnegative expected history head
     */
    long expectedHistoryHead();
    /**
     * Selects a Host-declared policy without selecting model credentials or granting permission.
     *
     * @return the bounded opaque policy identifier
     */
    String policyId();
    /**
     * Returns the caller deadline without substituting a new deadline on recovery.
     *
     * @return the optional microsecond-aligned absolute deadline
     */
    Optional<Instant> deadline();

    /**
     * Requests a summary of the exact original context/history cut under a declared policy.
     *
     * @param originTurn non-null original Turn identity
     * @param expectedContextRevision nonnegative context revision to require
     * @param expectedHistoryHead nonnegative committed history head to require
     * @param policyId bounded opaque Host-policy identifier
     * @param deadline non-null optional microsecond-aligned absolute deadline
     * @param maxSummaryCharacters requested summary character bound from 1 through 65536
     */
    record Summary(TurnRef originTurn, long expectedContextRevision, long expectedHistoryHead,
            String policyId, Optional<Instant> deadline, int maxSummaryCharacters) implements ContextPreparationRequest {
        /**
         * Validates the original cut, policy and bounded summary request; no preparation starts here.
         *
         * @param originTurn non-null original Turn identity
         * @param expectedContextRevision nonnegative context revision to require
         * @param expectedHistoryHead nonnegative committed history head to require
         * @param policyId bounded opaque Host-policy identifier
         * @param deadline non-null optional microsecond-aligned absolute deadline
         * @param maxSummaryCharacters requested summary character bound from 1 through 65536
         * @throws NullPointerException if a required value is null
         * @throws IllegalArgumentException if an identity, coordinate, instant or summary bound is invalid
         */
        public Summary {
            common(originTurn, expectedContextRevision, expectedHistoryHead, policyId, deadline);
            if (maxSummaryCharacters < 1 || maxSummaryCharacters > 65536) throw new IllegalArgumentException("Summary bound");
        }
        @Override public Kind kind() { return Kind.SUMMARY; }
        @Override public String toString() { return "Summary[redacted]"; }
    }
    /**
     * Requests bounded retrieval at the exact original context/history cut.
     *
     * @param originTurn non-null original Turn identity
     * @param expectedContextRevision nonnegative context revision to require
     * @param expectedHistoryHead nonnegative committed history head to require
     * @param policyId bounded opaque Host-policy identifier
     * @param deadline non-null optional microsecond-aligned absolute deadline
     * @param query nonblank well-formed Unicode query of at most 16384 UTF-16 code units
     * @param maxItems requested retrieval item bound from 1 through 256
     */
    record Retrieval(TurnRef originTurn, long expectedContextRevision, long expectedHistoryHead,
            String policyId, Optional<Instant> deadline, String query, int maxItems) implements ContextPreparationRequest {
        /**
         * Validates the original cut, query and retrieval bound without performing retrieval.
         *
         * @param originTurn non-null original Turn identity
         * @param expectedContextRevision nonnegative context revision to require
         * @param expectedHistoryHead nonnegative committed history head to require
         * @param policyId bounded opaque Host-policy identifier
         * @param deadline non-null optional microsecond-aligned absolute deadline
         * @param query nonblank well-formed Unicode query of at most 16384 UTF-16 code units
         * @param maxItems requested retrieval item bound from 1 through 256
         * @throws NullPointerException if a required value is null
         * @throws IllegalArgumentException if an identity, coordinate, instant, query or item bound is invalid
         */
        public Retrieval {
            common(originTurn, expectedContextRevision, expectedHistoryHead, policyId, deadline);
            Objects.requireNonNull(query, "query");
            if (query.isBlank() || query.length() > 16384 || maxItems < 1 || maxItems > 256) throw new IllegalArgumentException("Retrieval bound");
            if (query.codePoints().anyMatch(c -> c >= 0xD800 && c <= 0xDFFF)) throw new IllegalArgumentException("Malformed query Unicode");
        }
        @Override public Kind kind() { return Kind.RETRIEVAL; }
        @Override public String toString() { return "Retrieval[redacted]"; }
    }
    private static void common(TurnRef origin, long revision, long head, String policy, Optional<Instant> deadline) {
        Objects.requireNonNull(origin, "originTurn");
        WireScalars.wideUInt(revision, "expectedContextRevision");
        WireScalars.wideUInt(head, "expectedHistoryHead");
        WireScalars.opaqueRef(policy, "policyId");
        Objects.requireNonNull(deadline, "deadline").ifPresent(WireScalars::microInstant);
    }
}
