package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.*;
import java.time.Instant;
/** Explicit required claim versions for every later Step of this original Turn. Empty means NONE. */
public record MemoryUse(MemoryScopeRef scope, List<MemoryClaimVersion> claims) {
    /**
     * Copies at most 64 distinct claim identities at exact versions from the same domain.
     * An empty list explicitly requests no Memory claims; construction does not approve later use.
     *
     * @param scope non-null domain for all selected claims
     * @param claims non-null exact versions with no repeated stable claim identity
     * @throws NullPointerException if a required value or claim is null
     * @throws IllegalArgumentException if the size, identities or claim scopes are inconsistent
     */
    public MemoryUse {
        Objects.requireNonNull(scope);Objects.requireNonNull(claims);
        if(claims.size()>64)throw new IllegalArgumentException("Memory use bound or duplicate claim");
        claims=List.copyOf(claims);
        if(claims.size()>64||claims.stream().map(MemoryClaimVersion::claim).distinct().count()!=claims.size())throw new IllegalArgumentException("Memory use bound or duplicate claim");
        for(var claim:claims)if(!claim.claim().scope().equals(scope))throw new IllegalArgumentException("Memory use scope mismatch");
    }
    @Override public String toString(){return "MemoryUse[redacted]";}
}
