package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.*;

/**
 * Declares complete original-receipt coverage for a scope through one revision.
 *
 * <p>The enclosing read supplies the scope and matching cut. Coverage says nothing
 * about later admissions, execution completion or effects; constructing this value
 * does not authenticate the coverage claim.</p>
 */
public final class ReceiptCoverage {
    private final long throughRevision;

    private ReceiptCoverage(long throughRevision) {
        this.throughRevision = WireScalars.wideUInt(throughRevision, "throughRevision");
    }

    /**
     * Creates a scope-receipt coverage declaration through the supplied revision.
     *
     * @param throughRevision nonnegative last authority revision covered
     * @return immutable coverage declaration
     */
    public static ReceiptCoverage of(long throughRevision) {
        return new ReceiptCoverage(throughRevision);
    }

    /**
     * Returns the inclusive authority revision covered by the receipt declaration.
     *
     * @return last covered revision
     */
    public long throughRevision() {
        return throughRevision;
    }

    @Override
    public boolean equals(Object other) {
        return this == other || other instanceof ReceiptCoverage that && throughRevision == that.throughRevision;
    }

    @Override
    public int hashCode() {
        return Objects.hash(throughRevision);
    }

    @Override
    public String toString() {
        return "ReceiptCoverage[redacted]";
    }

    /**
     * Identifies the closed scope-completeness coverage vocabulary.
     *
     * @return the literal {@code COMPLETE_FOR_SCOPE}
     */
    public String kind() {
        return "COMPLETE_FOR_SCOPE";
    }
}
