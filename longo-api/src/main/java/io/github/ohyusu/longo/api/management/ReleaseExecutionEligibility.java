package io.github.ohyusu.longo.api.management;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/** Current source observation. NOT_REVOKED is not proof of review validity, permission or executability. */
public record ReleaseExecutionEligibility(String domainRef, String releaseRef, long executionRevision,
        State state, Instant observedAt, Optional<String> revocationReceiptRef) {
    /**
     * Wire schema identifier for this release execution-facet observation.
     */
    public static final String SCHEMA = "compileflow-agent.release-execution-eligibility/v1";
    /** Observed permanent-revocation status, independent of permission and review validity. */
    public enum State {
        /** No revocation is reported at this cut; executability is not established. */
        NOT_REVOKED,
        /** The original permanent revocation is identified by its retained receipt. */
        REVOKED
    }
    /**
     * Validates the exact release and independent execution-facet revision.
     * A revoked observation requires its original receipt digest and a positive execution revision.
     *
     * @param domainRef management domain containing the observed release
     * @param releaseRef digest of the exact retained Release
     * @param executionRevision nonnegative execution-facet revision
     * @param state non-null observed revocation state
     * @param observedAt microsecond-aligned observation instant
     * @param revocationReceiptRef original revocation receipt digest, present exactly when REVOKED
     * @throws NullPointerException if a required value is null
     * @throws IllegalArgumentException if identity, revision, instant or revocation association is invalid
     */
    public ReleaseExecutionEligibility {
        domainRef = ManagementValues.domain(domainRef);
        releaseRef = WireScalars.digest(releaseRef, "releaseRef");
        WireScalars.wideUInt(executionRevision, "executionRevision");
        state = Objects.requireNonNull(state, "state");
        observedAt = Objects.requireNonNull(observedAt, "observedAt");
        WireScalars.microInstant(observedAt);
        revocationReceiptRef = Objects.requireNonNull(revocationReceiptRef, "revocationReceiptRef")
                .map(value -> WireScalars.digest(value, "revocationReceiptRef"));
        if ((state == State.REVOKED) != revocationReceiptRef.isPresent()
                || state == State.REVOKED && executionRevision == 0) {
            throw new IllegalArgumentException("Execution state and original revocation disagree");
        }
    }
    @Override public String toString() { return "ReleaseExecutionEligibility[redacted]"; }
}
