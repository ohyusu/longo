package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.profile.EffectiveProfile.ContextLimits;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority.Origin;
import io.github.ohyusu.longo.durable.protocol.*;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.harness.session.ContextOptions;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.function.Predicate;

/** Trusted policies and the exact already-published accounted execution closure. @hidden */
public final class PostgresContextSummaryBindings {
    /** No I/O in resolve; bind borrows the caller's original Session transaction, never opens another. */
    public interface ModelAccess {
        void bind(Connection connection,DurableAgentFrame originalSource)throws SQLException;
        DurableModelBinding resolve(String originalBindingDigest,DurableStepEvidence originalStep);
    }
    private final Map<String,ContextOptions.SummaryPolicy> policies;
    private final Predicate<PostgresContextSummaryRequest> currentUse;
    private final Duration candidateLifetime;
    private final ModelAccess models;
    public PostgresContextSummaryBindings(List<ContextOptions.SummaryPolicy> policies,
            Predicate<PostgresContextSummaryRequest> currentUse,Duration candidateLifetime,ModelAccess models){
        this.currentUse=Objects.requireNonNull(currentUse);this.models=Objects.requireNonNull(models);
        this.candidateLifetime=Objects.requireNonNull(candidateLifetime);
        if(policies.isEmpty()||policies.size()>16||candidateLifetime.compareTo(Duration.ofSeconds(1))<0
                ||candidateLifetime.compareTo(Duration.ofDays(7))>0)throw new IllegalArgumentException("Summary binding bounds");
        var selected=new LinkedHashMap<String,ContextOptions.SummaryPolicy>();
        for(var policy:policies){if(selected.putIfAbsent(policy.id(),policy)!=null)throw new IllegalArgumentException("Duplicate Summary policy");if(selected.size()>16)throw new IllegalArgumentException("Summary binding bounds");}
        if(selected.isEmpty())throw new IllegalArgumentException("Summary binding bounds");
        this.policies=Map.copyOf(selected);
    }
    public Set<String> policyIds(){return policies.keySet();}
    public List<ContextOptions.SummaryPolicy> policies(){return policies.values().stream().sorted(Comparator.comparing(ContextOptions.SummaryPolicy::id)).toList();}
    public Predicate<PostgresContextSummaryRequest> currentUse(){return currentUse;}
    public Duration candidateLifetime(){return candidateLifetime;}
    public void bindOriginal(Connection c,DurableAgentFrame frame)throws SQLException{models.bind(c,frame);}
    PostgresContextSummaryRequest freeze(Connection c,Origin origin,SessionRef session,ContextPreparationRequest.Summary request,
            String commandId,TrustedOwner owner,Instant deadline,ContextLimits limits,PostgresContextSourceCut cut,
            DurableAgentFrame source)throws SQLException{
        var policy=policies.get(request.policyId());if(policy==null)throw fail(SessionAuthorityException.Reason.UNSUPPORTED);
        var frozen=new PostgresContextSummaryRequest(1,PostgresContextSummaryRequest.SCHEMA,origin,session.scope(),session.sessionId(),
                request.originTurn().turnId(),commandId,owner.ownerBindingRef().substring(7),owner.actor(),policy.id(),policy.generation(),
                policy.instructions(),"context_"+commandId,cut,request.maxSummaryCharacters(),request.expectedContextRevision(),
                request.expectedHistoryHead(),request.deadline().orElse(null),deadline,deadline.plus(candidateLifetime),limits);
        requireCurrent(frozen);requireModel(frozen);models.bind(c,source);return frozen;
    }
    /** Owner policy checks are pure/nonblocking; no model/provider call occurs here. */
    public void requireCurrent(PostgresContextSummaryRequest request){
        var policy=policies.get(request.policyId());
        if(policy==null||!policy.generation().equals(request.policyGeneration())||!policy.instructions().equals(request.instructions()))
            throw fail(SessionAuthorityException.Reason.RELEASE_UNAVAILABLE);
        if(!currentUse.test(request)||!policy.allowed().test(new ContextOptions.PolicyContext(request.session(),request.actor(),request.request())))
            throw fail(SessionAuthorityException.Reason.UNAUTHORIZED);
    }
    /** The trusted ModelAccess must reject arbitrary executors, detached readers, and a different store/domain. */
    public DurableModelBinding requireModel(PostgresContextSummaryRequest request){
        var binding=Objects.requireNonNull(models.resolve(request.sourceCut().bindingDigest(),request.sourceCut().step()));
        var evidence=binding.model().attemptEvidence().orElseThrow(()->fail(SessionAuthorityException.Reason.UNSUPPORTED));
        if(!binding.model().modelId().equals(request.sourceCut().step().modelId())
                ||!binding.model().provider().equals(request.sourceCut().step().modelProvider())
                ||evidence.policy().maxAttempts()>request.limits().maxModelAttemptsPerPreparation())throw fail(SessionAuthorityException.Reason.UNSUPPORTED);
        return binding;
    }
    java.util.List<io.github.ohyusu.longo.api.model.ModelAttemptStore.AttemptEvidence> physicalAttempts(
            Connection connection, PostgresContextSummaryRequest request) throws SQLException {
        return io.github.ohyusu.longo.durable.model.ManagedAccountedModels.physicalAttempts(connection,
                requireModel(request), request.modelRequest(), request.modelContext(() -> false));
    }
    private static SessionAuthorityException fail(SessionAuthorityException.Reason reason){return new SessionAuthorityException(reason);}
}
