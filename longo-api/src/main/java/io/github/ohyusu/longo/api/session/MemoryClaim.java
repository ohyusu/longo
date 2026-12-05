package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.*;
import java.time.Instant;
import io.github.ohyusu.longo.api.wire.MemoryCodec;
/** Immutable retained assertion; validity for a new use is separately checked by its authority. */
public record MemoryClaim(MemoryClaimVersion version, MemoryWriteRequest.Kind kind, String text,
        Optional<Instant> validFrom, Optional<Instant> validUntil, Instant recordedAt,
        CommandRef contribution, List<MemorySourceBinding> sources) {
    /**
     * Validates the immutable claim, contribution identity, source ancestry and complete material digest.
     * The first claim revision must retain its first contribution command; later-use validity remains separate.
     *
     * @param version exact claim identity, positive revision and material digest
     * @param kind declared assertion category
     * @param text bounded assertion text
     * @param validFrom optional microsecond-aligned validity start
     * @param validUntil optional microsecond-aligned validity end
     * @param recordedAt original microsecond-aligned recording instant
     * @param contribution original command contributing this revision
     * @param sources immutable exact source bindings and inherited dependencies
     * @throws NullPointerException if a required value or source is null
     * @throws IllegalArgumentException if identity, bounds, validity, dependency scope or material digest disagree
     */
    public MemoryClaim {
        if(version.revision()==1&&!version.claim().firstContribution().equals(contribution))throw new IllegalArgumentException("Initial Memory identity mismatch");
        Objects.requireNonNull(version);Objects.requireNonNull(kind);Objects.requireNonNull(text);validFrom=Objects.requireNonNull(validFrom);validUntil=Objects.requireNonNull(validUntil);WireScalars.microInstant(recordedAt);Objects.requireNonNull(contribution);sources=List.copyOf(sources);
        new MemoryWriteRequest(version.claim().scope(),Optional.empty(),kind,text,validFrom,validUntil,sources.stream().map(MemorySourceBinding::source).toList());
        for(var s:sources)for(var dependency:s.inheritedClaims())if(!dependency.claim().scope().equals(version.claim().scope()))throw new IllegalArgumentException("Memory dependency scope mismatch");
        if(!MemoryCodec.claimMaterial(version.claim(),version.revision(),kind,text,validFrom,validUntil,recordedAt,contribution,sources).digest().equals(version.materialRef()))throw new IllegalArgumentException("Memory claim digest mismatch");
    }
    @Override public String toString(){return "MemoryClaim[redacted]";}
}
