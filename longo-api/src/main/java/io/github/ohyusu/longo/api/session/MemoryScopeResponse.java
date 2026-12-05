package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.*;
import java.time.Instant;
/** Complete bounded shared-domain observation; a read is not an adoption permit. */
public record MemoryScopeResponse(SessionRef sessionRef, MemoryScopeRef scope, ReadCut readCut, List<ClaimState> claims,
        List<SourceState> sources, boolean closed) {
    /**
     * Copies a bounded observation whose claims and sources are covered by the Memory read cut.
     * This structural consistency check is not a new adoption permit.
     *
     * @param sessionRef non-null Session through which the domain was observed
     * @param scope non-null observed Memory domain
     * @param readCut non-null domain cut covering every included revision
     * @param claims at most 128 distinct claim versions from this domain
     * @param sources at most 256 distinct source identities
     * @param closed whether the observed Memory domain is closed
     * @throws NullPointerException if a required value or collection member is null
     * @throws IllegalArgumentException if scope, membership or revision coverage is inconsistent
     */
    public MemoryScopeResponse {
        Objects.requireNonNull(sessionRef);Objects.requireNonNull(scope);Objects.requireNonNull(readCut);claims=List.copyOf(claims);sources=List.copyOf(sources);
        if(!scope.value().equals(readCut.scope())||claims.size()>128||sources.size()>256||claims.stream().map(v->v.claim().version()).distinct().count()!=claims.size()||sources.stream().map(SourceState::source).distinct().count()!=sources.size())throw new IllegalArgumentException("Memory observation scope or membership");
        for(var c:claims)if(!c.claim().version().claim().scope().equals(scope)||c.memoryRevision()>readCut.revision())throw new IllegalArgumentException("Memory claim cut mismatch");
        for(var s:sources)if(s.memoryRevision()>readCut.revision())throw new IllegalArgumentException("Memory source cut mismatch");
    }
    /**
     * Reports one retained claim version and its availability at the enclosing Memory cut.
     *
     * @param claim exact immutable claim value
     * @param memoryRevision domain revision that records this claim state
     * @param current whether this is the current version of its stable claim
     * @param usable whether the authority currently permits this version to be used
     * @param reasonCode optional opaque explanation for unavailability
     */
    public record ClaimState(MemoryClaim claim,long memoryRevision,boolean current,boolean usable,Optional<String> reasonCode) {
        /**
         * Validates the revision and availability projection; a usable claim must be current and have no refusal reason.
         *
         * @param claim non-null retained claim
         * @param memoryRevision positive domain revision
         * @param current whether the version is current
         * @param usable whether this observation reports it usable
         * @param reasonCode non-null optional opaque refusal reason
         * @throws NullPointerException if a required value is null
         * @throws IllegalArgumentException if the revision, reason or availability combination is invalid
         */
        public ClaimState {Objects.requireNonNull(claim);WireScalars.positiveCount(memoryRevision,"memoryRevision");reasonCode=Objects.requireNonNull(reasonCode).map(v->WireScalars.opaqueRef(v,"reasonCode"));if(usable&&(!current||reasonCode.isPresent()))throw new IllegalArgumentException("Memory availability contradiction");}
    }
    /**
     * Reports exact source material and any permanent Memory-use revocation.
     *
     * @param source original source identity
     * @param materialRef digest of the source material
     * @param revision source registration revision
     * @param memoryRevision domain revision recording this state
     * @param revoked whether Memory use of this source is revoked
     * @param revocation original revocation command, present exactly when revoked
     */
    public record SourceState(MemorySourceRef source,String materialRef,long revision,long memoryRevision,boolean revoked,Optional<CommandRef> revocation) {
        /**
         * Requires positive revisions and an original revocation command exactly when the source is revoked.
         *
         * @param source non-null original source identity
         * @param materialRef valid source-material digest
         * @param revision positive source revision
         * @param memoryRevision positive domain revision
         * @param revoked whether source use is revoked
         * @param revocation non-null optional original revocation command
         * @throws NullPointerException if a required value is null
         * @throws IllegalArgumentException if digest, revisions or revocation presence are inconsistent
         */
        public SourceState {Objects.requireNonNull(source);materialRef=WireScalars.digest(materialRef,"sourceMaterial");WireScalars.positiveCount(revision,"sourceRevision");WireScalars.positiveCount(memoryRevision,"memoryRevision");revocation=Objects.requireNonNull(revocation);if(revoked!=revocation.isPresent())throw new IllegalArgumentException("Memory revocation contradiction");}
    }
    @Override public String toString(){return "MemoryScopeResponse[redacted]";}
}
