package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.ForkCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;

/** Authorized public source view. The viewRef binds the complete view embedded in the receipt and is not a separately readable content resource. Protected provenance and exclusion proofs are not this public view. */
public record ForkSource(SessionRef source, ForkSessionRequest.Selection selection, long sourceHistoryHead,
        long sourceRevision, long retainedHistoryHead, String viewRef) {
    /**
     * Validates the public source cut and recomputes the complete view digest.
     * The retained prefix cannot exceed the source head, and the selection must agree with this source.
     *
     * @param source non-null original Session identity
     * @param selection non-null exact fork selection
     * @param sourceHistoryHead nonnegative history head observed at the source
     * @param sourceRevision nonnegative source authority revision
     * @param retainedHistoryHead nonnegative last retained history sequence
     * @param viewRef digest of the exact public source view
     * @throws NullPointerException if source or selection is null
     * @throws IllegalArgumentException if coordinates, selection identity or the view digest disagree
     */
    public ForkSource {
        Objects.requireNonNull(source, "source"); Objects.requireNonNull(selection, "selection");
        WireScalars.wideUInt(sourceHistoryHead, "sourceHistoryHead");
        WireScalars.wideUInt(sourceRevision, "sourceRevision");
        WireScalars.wideUInt(retainedHistoryHead, "retainedHistoryHead");
        viewRef = WireScalars.digest(viewRef, "viewRef");
        if (retainedHistoryHead > sourceHistoryHead) throw new IllegalArgumentException("Retained history exceeds source cut");
        if (selection instanceof ForkSessionRequest.Prefix prefix && retainedHistoryHead != prefix.historyHead())
            throw new IllegalArgumentException("Prefix selection and retained history differ");
        if (selection instanceof ForkSessionRequest.ReplaceTurn replace
                && (!replace.turn().sessionRef().equals(source) || replace.expectedSourceHistoryHead() != sourceHistoryHead
                    || replace.expectedSourceRevision() != sourceRevision))
            throw new IllegalArgumentException("Replacement selection and source cut differ");
        if (!ForkCodec.sourceView(source, selection, sourceHistoryHead, sourceRevision, retainedHistoryHead).digest().equals(viewRef))
            throw new IllegalArgumentException("Fork public view digest differs from its content");
    }
    /**
     * Creates the exact public view digest and applies the same source-cut validation.
     * Computing this view grants no permission to fork.
     *
     * @param source original Session identity
     * @param selection exact prefix or tail-Turn replacement selection
     * @param sourceHistoryHead nonnegative observed source history head
     * @param sourceRevision nonnegative observed source authority revision
     * @param retainedHistoryHead nonnegative selected retained history head
     * @return validated source view with a digest of its complete public fields
     */
    public static ForkSource of(SessionRef source, ForkSessionRequest.Selection selection, long sourceHistoryHead,
            long sourceRevision, long retainedHistoryHead) {
        return new ForkSource(source, selection, sourceHistoryHead, sourceRevision, retainedHistoryHead,
                ForkCodec.sourceView(source, selection, sourceHistoryHead, sourceRevision, retainedHistoryHead).digest());
    }
    @Override public String toString() { return "ForkSource[redacted]"; }
}
