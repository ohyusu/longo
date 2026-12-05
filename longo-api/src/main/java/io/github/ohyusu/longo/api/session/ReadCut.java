package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.time.Instant;
import java.util.*;

/**
 * An immutable authority-prefix and disclosure-view declaration for one read.
 *
 * <p>Revisions are meaningful within the declared scope. The observation time is
 * metadata, not an ordering or freshness guarantee. Constructing a cut neither
 * authenticates its source nor grants permission to read the referenced view.</p>
 */
public final class ReadCut {
    private final String scope;
    private final long revision;
    private final String viewRef;
    private final Instant observedAt;

    private ReadCut(String scope, long revision, String viewRef, Instant observedAt) {
        this.scope = WireScalars.opaqueRef(scope, "scope");
        this.revision = WireScalars.wideUInt(revision, "revision");
        this.viewRef = WireScalars.opaqueRef(viewRef, "viewRef");
        this.observedAt = ObservationValues.instant(observedAt);
    }

    /**
     * Creates a cut from the authority's exact scope, revision and disclosure view.
     *
     * @param scope opaque authority scope in which the revision is ordered
     * @param revision nonnegative authority revision covered by this read
     * @param viewRef opaque identity of the disclosure view used for this read
     * @param observedAt observation timestamp with the supported microsecond precision
     * @return validated immutable cut
     */
    public static ReadCut of(String scope, long revision, String viewRef, Instant observedAt) {
        return new ReadCut(scope, revision, viewRef, observedAt);
    }

    /**
     * Returns the authority scope in which this revision is meaningful.
     *
     * @return exact opaque scope
     */
    public String scope() {
        return scope;
    }

    /**
     * Returns the authority prefix revision covered by this read.
     *
     * @return nonnegative scope-local revision
     */
    public long revision() {
        return revision;
    }

    /**
     * Returns the disclosure view associated with this observation.
     *
     * @return exact opaque view identity
     */
    public String viewRef() {
        return viewRef;
    }

    /**
     * Returns the recorded observation time without asserting present-day freshness.
     *
     * @return observation timestamp
     */
    public Instant observedAt() {
        return observedAt;
    }

    /**
     * Compares scope, revision and disclosure view, ignoring observation timestamps.
     *
     * @param other non-null cut to compare
     * @return whether both cuts identify the same authority prefix and disclosure view
     */
    public boolean samePrefix(ReadCut other) {
        Objects.requireNonNull(other, "other");
        return scope.equals(other.scope) && revision == other.revision && viewRef.equals(other.viewRef);
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof ReadCut that && scope.equals(that.scope) && revision == that.revision
                && viewRef.equals(that.viewRef) && observedAt.equals(that.observedAt);
    }

    @Override
    public int hashCode() {
        return Objects.hash(scope, revision, viewRef, observedAt);
    }

    @Override
    public String toString() {
        return "ReadCut[redacted]";
    }
}
