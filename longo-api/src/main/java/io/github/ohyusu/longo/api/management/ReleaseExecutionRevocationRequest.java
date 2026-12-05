package io.github.ohyusu.longo.api.management;

import io.github.ohyusu.longo.api.wire.WireScalars;

/** Permanent exact-Release revocation; the expected revision belongs to the independent execution facet. */
public record ReleaseExecutionRevocationRequest(long expectedExecutionRevision, String releaseRef) {
    /**
     * Wire schema identifier for an exact-Release execution-revocation intent.
     */
    public static final String SCHEMA = "compileflow-agent.release-execution-revocation-request/v1";
    /**
     * Validates the exact Release digest and expected independent execution-facet revision.
     * Construction does not grant revocation authority or change any prior execution fact.
     *
     * @param expectedExecutionRevision nonnegative execution-facet revision expected by the caller
     * @param releaseRef digest of the exact Release to revoke
     * @throws IllegalArgumentException if the revision or Release digest is invalid
     */
    public ReleaseExecutionRevocationRequest {
        WireScalars.wideUInt(expectedExecutionRevision, "expectedExecutionRevision");
        releaseRef = WireScalars.digest(releaseRef, "releaseRef");
    }
    @Override public String toString() { return "ReleaseExecutionRevocationRequest[redacted]"; }
}
