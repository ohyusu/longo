package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.*;
import java.time.Instant;
/** One immutable claim revision, never an instruction to resolve latest. */
public record MemoryClaimVersion(MemoryClaimRef claim, long revision, String materialRef) {
    /**
     * Validates one exact immutable claim version rather than resolving the latest claim.
     *
     * @param claim non-null stable claim identity
     * @param revision positive claim revision
     * @param materialRef digest of this revision of the claim material
     * @throws NullPointerException if claim is null
     * @throws IllegalArgumentException if the revision or material digest is malformed
     */
    public MemoryClaimVersion { Objects.requireNonNull(claim); WireScalars.positiveCount(revision,"claimRevision"); materialRef=WireScalars.digest(materialRef,"claimMaterial"); }
    @Override public String toString(){return "MemoryClaimVersion[redacted]";}
}
