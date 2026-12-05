package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.*;
import java.time.Instant;
/** Stable claim identity derived from the first original contribution command. */
public record MemoryClaimRef(MemoryScopeRef scope, CommandRef firstContribution) {
    /**
     * Retains the shared domain and first contribution command as stable claim identity.
     *
     * @param scope non-null Host-bound Memory domain
     * @param firstContribution non-null original command that first created the claim
     * @throws NullPointerException if either identity is null
     */
    public MemoryClaimRef { Objects.requireNonNull(scope); Objects.requireNonNull(firstContribution); }
    @Override public String toString(){return "MemoryClaimRef[redacted]";}
}
