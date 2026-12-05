package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.profile.EffectiveProfile.ContextLimits;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority.Origin;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.harness.session.ContextOptions;
import java.time.*;
import java.util.*;
import java.util.function.Predicate;

/** Explicit trusted binding of the existing retrieval reader; no retry declaration is inferred. @hidden */
public final class PostgresContextRetrievalBindings {
    private final Map<String,ContextOptions.RetrievalPolicy> policies;
    private final Predicate<PostgresContextRequest> currentUse;
    private final Duration candidateLifetime;

    /**
     * An empty list declares no Retrieval policies. currentUse checks current owner READ/USE authority.
     * Both currentUse and each policy.allowed
     * execute during original command acceptance under Session locks: they must be nonblocking,
     * perform no I/O, and never reenter SQL owners. Source reader callbacks execute only after commit.
     */
    public PostgresContextRetrievalBindings(List<ContextOptions.RetrievalPolicy> policies,
            Predicate<PostgresContextRequest> currentUse,Duration candidateLifetime) {
        Objects.requireNonNull(policies);Objects.requireNonNull(currentUse);Objects.requireNonNull(candidateLifetime);
        if(policies.size()>16||candidateLifetime.compareTo(Duration.ofSeconds(1))<0
                ||candidateLifetime.compareTo(Duration.ofDays(7))>0)throw new IllegalArgumentException("Context binding bounds");
        var selected=new LinkedHashMap<String,ContextOptions.RetrievalPolicy>();
        for(var policy:policies) {
            if(policy.sources().size()!=1||selected.putIfAbsent(policy.id(),policy)!=null)
                throw new IllegalArgumentException("Initial Managed Retrieval requires exact single-source policies");
            if(selected.size()>16)throw new IllegalArgumentException("Context binding bounds");
        }
        this.policies=Map.copyOf(selected);this.currentUse=currentUse;this.candidateLifetime=candidateLifetime;
    }

    /** Exact immutable policy names exposed by this trusted binding. */
    public Set<String> policyIds() { return policies.keySet(); }

    PostgresContextRequest freeze(Origin origin,SessionRef session,ContextPreparationRequest.Retrieval request,
            String commandId,TrustedOwner owner,Instant deadline,Instant acceptedAt,ContextLimits limits) {
        var policy=policies.get(request.policyId());if(policy==null)throw failure(SessionAuthorityException.Reason.UNSUPPORTED);
        var frozen=new PostgresContextRequest(1,origin,session.scope(),session.sessionId(),request.originTurn().turnId(),
                commandId,owner.ownerBindingRef().substring(7),owner.actor(),policy.id(),policy.generation(),
                policy.sources().stream().map(s->new PostgresContextRequest.Source(s.id(),s.generation())).toList(),
                request.query(),request.maxItems(),request.expectedContextRevision(),request.expectedHistoryHead(),
                request.deadline().orElse(null),deadline,deadline.plus(candidateLifetime),limits);
        requireCurrent(frozen);return frozen;
    }

    /** No source read is performed by this check. Live source/document predicates remain in ContextRetrieval. */
    public ContextOptions.RetrievalPolicy requireCurrent(PostgresContextRequest request) {
        var policy=policies.get(request.policyId());
        if(policy==null||!policy.generation().equals(request.policyGeneration())
                ||!policy.sources().stream().map(s->new PostgresContextRequest.Source(s.id(),s.generation())).toList().equals(request.sources()))
            throw failure(SessionAuthorityException.Reason.RELEASE_UNAVAILABLE);
        if(!currentUse.test(request)||!policy.allowed().test(new ContextOptions.PolicyContext(request.session(),request.actor(),request.request())))
            throw failure(SessionAuthorityException.Reason.UNAUTHORIZED);
        return policy;
    }
    private static SessionAuthorityException failure(SessionAuthorityException.Reason reason){return new SessionAuthorityException(reason);}
}
