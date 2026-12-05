package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;

/** Exact history derivation intent. It creates no Run, rewrites no original fact and changes no workspace. */
public record ForkSessionRequest(SessionRef source, Selection selection, CreateSessionRequest target) {
    /**
     * Checks the source, selection and target intent, including source ownership of a replaced Turn.
     *
     * @param source non-null original Session whose history is selected
     * @param selection non-null exact prefix or tail-Turn replacement selection
     * @param target non-null creation intent for the derived Session
     * @throws NullPointerException if a required value is null
     * @throws IllegalArgumentException if a replacement Turn belongs to another Session
     */
    public ForkSessionRequest {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(selection, "selection");
        Objects.requireNonNull(target, "target");
        if (selection instanceof ReplaceTurn replace && !replace.turn().sessionRef().equals(source))
            throw new IllegalArgumentException("Replacement Turn must belong to the exact source Session");
    }
    /** Closed selection semantics; unsupported selections must never degrade to prefix truncation. */
    public sealed interface Selection permits Prefix, ReplaceTurn {}
    /** Retains exactly this complete published prefix and deliberately excludes its suffix. */
    public record Prefix(long historyHead) implements Selection {
        /**
         * Requires a positive complete history prefix; this is not an arbitrary suffix deletion.
         *
         * @param historyHead positive last retained published history sequence
         * @throws IllegalArgumentException if historyHead is not positive
         */
        public Prefix { WireScalars.positiveCount(historyHead, "historyHead"); }
        @Override public String toString() { return "Prefix[redacted]"; }
    }
    /**
     * Excludes only one fully settled tail Turn at the exact source history/revision cut.
     * The authority must account for admitted work without an INPUT fact and reject any unrelated exclusion.
     */
    public record ReplaceTurn(TurnRef turn, long expectedSourceHistoryHead, long expectedSourceRevision)
            implements Selection {
        /**
         * Retains the original tail Turn and exact source cut; the authority checks settled-tail eligibility.
         *
         * @param turn non-null original Turn proposed for replacement
         * @param expectedSourceHistoryHead nonnegative expected source history head
         * @param expectedSourceRevision positive expected source authority revision
         * @throws NullPointerException if turn is null
         * @throws IllegalArgumentException if either numeric coordinate is outside its allowed range
         */
        public ReplaceTurn {
            Objects.requireNonNull(turn, "turn");
            WireScalars.wideUInt(expectedSourceHistoryHead, "expectedSourceHistoryHead");
            WireScalars.positiveCount(expectedSourceRevision, "expectedSourceRevision");
        }
        @Override public String toString() { return "ReplaceTurn[redacted]"; }
    }
    @Override public String toString() { return "ForkSessionRequest[redacted]"; }
}
