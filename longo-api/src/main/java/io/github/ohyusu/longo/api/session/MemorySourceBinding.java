package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.*;
import java.time.Instant;
/** Authority-verified source bytes and inherited claim dependencies at original contribution. */
public record MemorySourceBinding(MemorySourceRef source, String materialRef, long revision, Origin origin,
        List<MemoryClaimVersion> inheritedClaims) {
    /** Origin of the exact source bytes at their original contribution. */
    public enum Origin {
        /** User input bound to an original submission command. */
        USER_INPUT,
        /** Assistant-authored output bound to an original Turn output. */
        ASSISTANT_OUTPUT,
        /** Tool-result output bound to an original Turn output. */
        TOOL_RESULT
    }
    /**
     * Copies exact source material and bounded inherited claim versions.
     * Submission sources require USER_INPUT origin; other sources must use an output origin.
     *
     * @param source non-null original submission or output identity
     * @param materialRef digest of the authority-verified source bytes
     * @param revision positive source registration revision
     * @param origin non-null source category consistent with the source identity
     * @param inheritedClaims at most 128 distinct exact inherited claim versions
     * @throws NullPointerException if a required value or dependency is null
     * @throws IllegalArgumentException if a digest, revision, origin or ancestry bound is invalid
     */
    public MemorySourceBinding {
        Objects.requireNonNull(source);materialRef=WireScalars.digest(materialRef,"sourceMaterial");WireScalars.positiveCount(revision,"sourceRevision");Objects.requireNonNull(origin);inheritedClaims=List.copyOf(inheritedClaims);
        if(inheritedClaims.size()>128||new HashSet<>(inheritedClaims).size()!=inheritedClaims.size())throw new IllegalArgumentException("Memory ancestry bound");
        if((source instanceof MemorySourceRef.SubmissionSource)!=(origin==Origin.USER_INPUT))throw new IllegalArgumentException("Memory source kind mismatch");
    }
    @Override public String toString(){return "MemorySourceBinding[redacted]";}
}
