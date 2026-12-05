package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.*;
import java.time.Instant;
/** Exact Host-bound shared Memory domain; constructing a reference grants no access. */
public record MemoryScopeRef(String value) {
    /**
     * Validates an opaque shared-domain identifier without establishing access to that domain.
     *
     * @param value bounded opaque Memory domain identity
     * @throws IllegalArgumentException if value is not a valid opaque identifier
     */
    public MemoryScopeRef { value=WireScalars.opaqueRef(value,"memoryScope"); }
    @Override public String toString(){return "MemoryScopeRef[redacted]";}
}
