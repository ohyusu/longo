package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.api.profile.ProfileOffer;
import java.util.*;

/**
 * Creation-scope observation with its read cut, receipt coverage and offered profiles. Structural validation grants no authority or execution guarantee.
 */
public final class ParentScopeView {
    private final String scope;
    private final ReadCut readCut;
    private final ReceiptCoverage coverage;
    private final List<ProfileOffer> supportedProfiles;

    private ParentScopeView(String scope, ReadCut readCut, ReceiptCoverage coverage,
            List<ProfileOffer> supportedProfiles) {
        this.scope = WireScalars.opaqueRef(scope, "scope");
        this.readCut = Objects.requireNonNull(readCut, "readCut");
        this.coverage = Objects.requireNonNull(coverage, "coverage");
        this.supportedProfiles = ObservationValues.list(supportedProfiles, 0, 64);
        ObservationValues.scope(scope, readCut);
        ObservationValues.coverage(coverage, readCut);
    }

    /**
     * Creates a parent-scope observation with matching cut and receipt-coverage revisions.
     *
     * @param scope exact parent authority scope
     * @param readCut authority prefix of this observation
     * @param coverage receipt retention coverage ending at the read-cut revision
     * @param supportedProfiles zero to 64 profile offers, copied into an immutable list
     * @return immutable parent-scope declaration
     */
    public static ParentScopeView of(String scope, ReadCut readCut, ReceiptCoverage coverage,
            List<ProfileOffer> supportedProfiles) {
        return new ParentScopeView(scope, readCut, coverage, supportedProfiles);
    }

    /**
     * Returns the exact opaque authority scope.
     *
     * @return the exact opaque authority scope
     */
    public String scope() {
        return scope;
    }

    /**
     * Returns the authority prefix declared for this observation.
     *
     * @return the authority prefix declared for this observation
     */
    public ReadCut readCut() {
        return readCut;
    }

    /**
     * Returns the receipt retention coverage through the read-cut revision.
     *
     * @return the receipt retention coverage through the read-cut revision
     */
    public ReceiptCoverage coverage() {
        return coverage;
    }

    /**
     * Returns the immutable bounded list of profile offers for the parent scope.
     *
     * @return the immutable bounded list of profile offers for the parent scope
     */
    public List<ProfileOffer> supportedProfiles() {
        return supportedProfiles;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof ParentScopeView that && scope.equals(that.scope) && readCut.equals(that.readCut)
                && coverage.equals(that.coverage) && supportedProfiles.equals(that.supportedProfiles);
    }

    @Override
    public int hashCode() {
        return Objects.hash(scope, readCut, coverage, supportedProfiles);
    }

    @Override
    public String toString() {
        return "ParentScopeView[redacted]";
    }
}
