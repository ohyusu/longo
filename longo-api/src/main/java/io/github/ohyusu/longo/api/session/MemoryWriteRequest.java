package io.github.ohyusu.longo.api.session;

import java.nio.charset.StandardCharsets;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.*;
import java.time.Instant;
/** Explicit assertion intent. Kind is a declaration, not proof of truth or permission. */
public record MemoryWriteRequest(MemoryScopeRef scope, Optional<MemoryClaimVersion> expected,
        Kind kind, String text, Optional<Instant> validFrom, Optional<Instant> validUntil, List<MemorySourceRef> sources) {
    /** Declared meaning of the retained text, independent of truth or authorization. */
    public enum Kind {
        /** A preference asserted by the contributor. */
        PREFERENCE,
        /** A factual assertion whose truth is not established by this value. */
        FACT_ASSERTION,
        /** An inference drawn from the explicitly bound sources. */
        INFERENCE
    }
    /**
     * Validates a bounded assertion and its original sources without proving the assertion true.
     * Corrections stay in the same domain; when both validity endpoints exist the end follows the start.
     *
     * @param scope non-null Memory domain receiving the assertion
     * @param expected exact prior claim version for a correction, or empty for a new claim
     * @param kind non-null declared assertion category
     * @param text nonblank assertion of at most 4096 UTF-8 bytes
     * @param validFrom optional microsecond-aligned validity start
     * @param validUntil optional microsecond-aligned validity end
     * @param sources one through eight distinct non-null original source identities
     * @throws NullPointerException if a required value or source is null
     * @throws IllegalArgumentException if text, source membership, scope or validity interval is invalid
     */
    public MemoryWriteRequest {
        Objects.requireNonNull(scope);expected=Objects.requireNonNull(expected);Objects.requireNonNull(kind);Objects.requireNonNull(text);
        validFrom=Objects.requireNonNull(validFrom);validUntil=Objects.requireNonNull(validUntil);Objects.requireNonNull(sources);
        if(sources.size()>8)throw new IllegalArgumentException("Memory contribution bound");
        sources=List.copyOf(sources);
        if(text.length()>4096||text.isBlank()||text.getBytes(StandardCharsets.UTF_8).length>4096||sources.isEmpty()||sources.size()>8||new HashSet<>(sources).size()!=sources.size())throw new IllegalArgumentException("Memory contribution bound");
        expected.ifPresent(v->{if(!v.claim().scope().equals(scope))throw new IllegalArgumentException("Memory correction scope mismatch");});
        validFrom.ifPresent(WireScalars::microInstant);validUntil.ifPresent(WireScalars::microInstant);
        if(validFrom.isPresent()&&validUntil.isPresent()&&!validUntil.get().isAfter(validFrom.get()))throw new IllegalArgumentException("Memory valid-time interval");
    }
    @Override public String toString(){return "MemoryWriteRequest[redacted]";}
}
