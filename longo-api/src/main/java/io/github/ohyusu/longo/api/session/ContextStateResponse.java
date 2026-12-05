package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;

/** Current aggregate revisions at a read cut; reading never starts work. */
public record ContextStateResponse(SessionRef sessionRef, ReadCut readCut, long contextRevision, long committedHistoryHead) {
    /**
     * Validates unsigned aggregate coordinates and the Session/read-cut authority association.
     * This observation neither starts preparation nor grants permission to adopt a candidate.
     *
     * @param sessionRef non-null original Session identity
     * @param readCut non-null observation cut in the same authority scope
     * @param contextRevision nonnegative context revision at the observation
     * @param committedHistoryHead nonnegative committed history head
     * @throws NullPointerException if Session or cut is null
     * @throws IllegalArgumentException if a coordinate or authority association is invalid
     */
    public ContextStateResponse {
        Objects.requireNonNull(sessionRef, "sessionRef"); Objects.requireNonNull(readCut, "readCut");
        WireScalars.wideUInt(contextRevision, "contextRevision"); WireScalars.wideUInt(committedHistoryHead, "committedHistoryHead");
        if (!sessionRef.scope().equals(readCut.scope())) throw new IllegalArgumentException("Context state scope mismatch");
    }
    @Override public String toString() { return "ContextStateResponse[redacted]"; }
}
