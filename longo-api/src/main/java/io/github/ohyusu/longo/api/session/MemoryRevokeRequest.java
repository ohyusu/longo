package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.*;
import java.time.Instant;
/** Permanent revocation of one source's Memory use; original conversation/effect facts remain. */
public record MemoryRevokeRequest(MemoryScopeRef scope, MemorySourceRef source, long expectedSourceRevision) {
    /**
     * Retains the exact source and expected revision for permanent revocation of its Memory use.
     *
     * @param scope non-null Memory domain containing the source registration
     * @param source non-null original source identity
     * @param expectedSourceRevision nonnegative source revision expected by the caller
     * @throws NullPointerException if scope or source is null
     * @throws IllegalArgumentException if the revision is outside the unsigned range
     */
    public MemoryRevokeRequest { Objects.requireNonNull(scope);Objects.requireNonNull(source);WireScalars.wideUInt(expectedSourceRevision,"sourceRevision"); }
    @Override public String toString(){return "MemoryRevokeRequest[redacted]";}
}
