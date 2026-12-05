package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;

/** Exact candidate selection intent; a reference is not a current adoption permit. */
public record ContextUse(CommandRef preparation, String candidateMaterialRef, long expectedContextRevision) {
    /**
     * Retains an exact preparation command, candidate digest and expected context revision.
     * The authority separately validates adoption eligibility at the consuming Step.
     *
     * @param preparation non-null original preparation command
     * @param candidateMaterialRef digest of the exact selected candidate material
     * @param expectedContextRevision nonnegative context revision expected for adoption
     * @throws NullPointerException if preparation is null
     * @throws IllegalArgumentException if the material digest or revision is invalid
     */
    public ContextUse {
        Objects.requireNonNull(preparation, "preparation");
        candidateMaterialRef = WireScalars.digest(candidateMaterialRef, "candidateMaterialRef");
        WireScalars.wideUInt(expectedContextRevision, "expectedContextRevision");
    }
    @Override public String toString() { return "ContextUse[redacted]"; }
}
