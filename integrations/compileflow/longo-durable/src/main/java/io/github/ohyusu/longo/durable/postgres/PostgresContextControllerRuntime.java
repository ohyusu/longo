package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.core.causal.AgentLoopState;
import io.github.ohyusu.longo.core.model.ModelAttemptBudgetException;
import io.github.ohyusu.longo.durable.runtime.DurableAgentManagedRuntime;
import io.github.ohyusu.longo.harness.session.ContextOptions;
import java.util.function.BiFunction;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.core.causal.AgentModelBudget;
import io.github.ohyusu.longo.core.model.ModelAttemptEvidence;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.harness.context.*;
import io.github.ohyusu.longo.durable.effect.DurableWaitObservation;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * Thin native-action assembly over existing PG transactions and borrowed retrieval bindings.
 * Uses the current CF Effect worker; no executor, timer, polling thread or detached child exists.
 * @hidden
 */
public final class PostgresContextControllerRuntime implements DurableContextControllerAuthority {
    private final PostgresDurableAgentProtocol protocol;
    private final PostgresSessionContextOperations operations;
    private final PostgresContextRetrievalBindings bindings;
    private final Optional<PostgresContextSummaryBindings> summaries;
    private final WakeVerifier wakes;
    private final Clock clock;

    /** Existing inbox validation participant; it does not send or schedule wake delivery. */
    @FunctionalInterface public interface WakeVerifier {
        void verify(Connection c,Origin origin,DurableWaitObservation metadata,Wake wake,DurableEffectContext effect)throws SQLException;
    }

    public PostgresContextControllerRuntime(PostgresDurableAgentProtocol protocol,
            PostgresSessionContextOperations operations,PostgresContextRetrievalBindings bindings,
            WakeVerifier wakes,Clock clock) {
        this(protocol,operations,bindings,wakes,clock,Optional.empty());
    }
    public PostgresContextControllerRuntime(PostgresDurableAgentProtocol protocol,
            PostgresSessionContextOperations operations,PostgresContextRetrievalBindings bindings,
            WakeVerifier wakes,Clock clock,Optional<PostgresContextSummaryBindings> summaries){
        this.protocol=Objects.requireNonNull(protocol);this.operations=Objects.requireNonNull(operations);
        this.summaries=Objects.requireNonNull(summaries);this.bindings=Objects.requireNonNull(bindings);this.wakes=Objects.requireNonNull(wakes);this.clock=Objects.requireNonNull(clock);
    }

    @Override public Selection load(Origin origin,String controllerFrameRef,DurableEffectContext effect) {
        return protocol.transaction(c->operations.load(c,origin,controllerFrameRef,effect));
    }

    @Override public Observation dispatch(Origin origin,Work work,DurableEffectContext effect) {
        // This claim commits before source entry. A repeated claim without its original receipt is UNKNOWN.
        var selected=protocol.transaction(c->operations.prepareDispatch(c,origin,work,effect));
        if(selected.blocked()!=null)return capture(origin,work,effect,selected.request(),selected.blocked(),null,null,clock.instant());
        if(selected.request() instanceof PostgresContextSummaryRequest summary)return dispatchSummary(origin,work,effect,summary);
        var request=(PostgresContextRequest)selected.request();
        final ContextOptions.RetrievalPolicy policy;
        try {policy=bindings.requireCurrent(request);}
        catch(SessionAuthorityException denied){return capture(origin,work,effect,request,Disposition.REJECTED,null,null,clock.instant());}
        if(!clock.instant().isBefore(work.deadline()))return capture(origin,work,effect,request,Disposition.EXPIRED,null,null,clock.instant());
        var query=new ContextRetrievalQuery(request.session(),request.command(),request.actor(),request.query(),request.maxItems(),
                work.deadline(),()->!protocol.transaction(c->operations.usable(c,origin,work)));
        CompletionStage<ContextRetrievalCandidate> operation=ContextRetrieval.prepare(query,policy.sources(),
                Math.toIntExact(request.limits().maxSourceItems()),Math.toIntExact(request.limits().maxCandidateBytes()),clock);
        // Attach before waiting. The callback remains on the exact original stage after the caller
        // times out/cancels; no new executor, read, deadline, or adoption permission is created.
        CompletionStage<Observation> retained=retainCompletion(operation,(result,failure)->failure==null
                ?capture(origin,work,effect,request,Disposition.CANDIDATE,result.content(),result.manifest(),result.confirmedAt())
                :capture(origin,work,effect,request,Disposition.FAILED,null,null,clock.instant()));
        return awaitOriginal(retained,work.deadline(),clock);
    }

    private Observation dispatchSummary(Origin origin,Work work,DurableEffectContext effect,PostgresContextSummaryRequest request){
        var summary=summaries.orElseThrow(()->new SessionAuthorityException(SessionAuthorityException.Reason.UNSUPPORTED));
        var binding=summary.requireModel(request);
        var evidence=binding.model().attemptEvidence().orElseThrow();
        var context=request.modelContext(()->!summaryUsable(summary,request,origin,work));
        // An already committed response takes precedence over current time, cancellation and policy checks.
        var original=evidence.acceptedOutcome(request.modelRequest(),request.modelContext(()->false));
        if(original.isPresent())return summaryOutcome(origin,work,effect,request,original.orElseThrow());
        try{
            summary.requireCurrent(request);
            protocol.transaction(c->{operations.requireSummarySources(c,request);return null;});
            AgentModelBudget.enforceInput(request.modelRequest(),context.runLimits());
        }catch(SessionAuthorityException denied){return capture(origin,work,effect,request,Disposition.REJECTED,null,null,clock.instant());}
        catch(DurableAgentManagedRuntime.ExecutionRefused denied){return capture(origin,work,effect,request,Disposition.REJECTED,null,null,clock.instant());}
        catch(AgentLoopState.Failure budget){return capture(origin,work,effect,request,Disposition.FAILED,null,null,clock.instant());}
        if(!clock.instant().isBefore(work.deadline()))return capture(origin,work,effect,request,Disposition.EXPIRED,null,null,clock.instant());
        CompletionStage<ModelResponse> response;
        try{response=binding.executor().execute(request.modelRequest(),context,effect);}
        catch(ModelAttemptBudgetException denied){return capture(origin,work,effect,request,Disposition.FAILED,null,null,clock.instant());}
        CompletionStage<Observation> retained=response.handle((value,failure)->{
            var saved=evidence.acceptedOutcome(request.modelRequest(),request.modelContext(()->false));
            if(saved.isPresent())return summaryOutcome(origin,work,effect,request,saved.orElseThrow());
            Throwable cause=failure instanceof CompletionException&&failure.getCause()!=null?failure.getCause():failure;
            if(cause instanceof ModelAttemptBudgetException
                    ||cause instanceof ModelExecutionException model&&model.kind()==ModelFailureKind.KNOWN_FAILURE)
                return capture(origin,work,effect,request,Disposition.FAILED,null,null,clock.instant());
            throw new SessionAuthorityException(SessionAuthorityException.Reason.OUTCOME_UNKNOWN);
        });
        if(retained.toCompletableFuture().isDone())return retained.toCompletableFuture().join();
        return awaitOriginal(retained,work.deadline(),clock);
    }
    private boolean summaryUsable(PostgresContextSummaryBindings bindings,PostgresContextSummaryRequest request,Origin origin,Work work){
        try{bindings.requireCurrent(request);return protocol.transaction(c->{operations.requireSummarySources(c,request);return operations.usable(c,origin,work);});}
        catch(SessionAuthorityException|DurableAgentManagedRuntime.ExecutionRefused denied){return false;}
    }
    private Observation summaryOutcome(Origin origin,Work work,DurableEffectContext effect,PostgresContextSummaryRequest request,
            ModelAttemptEvidence.AcceptedOutcome accepted){
        if(accepted.response().isEmpty())return protocol.transaction(c->operations.captureSummaryFailure(c,origin,work,effect,request,
                accepted.failureCode().orElseThrow(),accepted.observedAt()));
        final ContextSummaryCandidate candidate;
        try{candidate=ContextSummaryCandidate.fromResponse(request.sourceCut().prefix(),accepted.response().orElseThrow(),request.maxSummaryCharacters());}
        catch(IllegalArgumentException rejected){return capture(origin,work,effect,request,Disposition.FAILED,null,null,accepted.observedAt());}
        var manifest=protocol.transaction(c->operations.summaryManifest(c,origin,work));
        final CanonicalMaterial material;
        try{material=InternalMaterialCodec.encode(Map.of("schema","cfa.context-summary/1","sourceManifestRef",manifest.digest(),
                "summary",candidate.summary()),Math.toIntExact(request.limits().maxCandidateBytes()));}
        catch(IllegalArgumentException excessive){return protocol.transaction(c->operations.captureSummaryFailure(c,origin,work,effect,request,
                "CONTEXT_SUMMARY_CANDIDATE_LIMIT",accepted.observedAt()));}
        return capture(origin,work,effect,request,Disposition.CANDIDATE,material,manifest,accepted.observedAt());
    }
    @Override public Optional<Observation> recover(Origin origin,Work work,DurableEffectContext effect){
        var request=protocol.transaction(c->operations.recoveryRequest(c,origin,work,effect));
        if(request.isEmpty())return Optional.empty();
        var retained=request.orElseThrow();
        var reader=summaries.orElseThrow().requireModel(retained).model().attemptEvidence().orElseThrow();
        return reader.acceptedOutcome(retained.modelRequest(),retained.modelContext(()->false))
                .map(accepted->summaryOutcome(origin,work,effect,retained,accepted));
    }

    static <T> CompletionStage<Observation> retainCompletion(CompletionStage<T> original,
            BiFunction<T,Throwable,Observation> retain) {
        return original.handle(retain);
    }

    static Observation awaitOriginal(CompletionStage<Observation> retained,Instant deadline,Clock clock) {
        try {
            long remaining=Duration.between(clock.instant(),deadline).toNanos();
            if(remaining<=0)throw new TimeoutException("Context original deadline elapsed");
            return retained.toCompletableFuture().get(remaining,TimeUnit.NANOSECONDS);
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();throw unknown(interrupted);
        } catch(TimeoutException|ExecutionException unresolved) {
            // A callback storage failure also leaves no receipt; absence never authorizes a reread.
            throw unknown(unresolved);
        }
    }

    private Observation capture(Origin origin,Work work,DurableEffectContext effect,PostgresContextWorkRequest request,
            Disposition disposition,CanonicalMaterial candidate,CanonicalMaterial manifest,Instant observedAt) {
        return protocol.transaction(c->operations.capture(c,origin,work,effect,request,disposition,candidate,manifest,observedAt));
    }

    @Override public void record(Origin origin,Work work,String readEffectId,String observationRef,DurableEffectContext effect) {
        protocol.transaction(c->{operations.record(c,origin,work,readEffectId,observationRef,effect);return null;});
    }

    @Override public void wakeAccepted(Origin origin,DurableWaitObservation metadata,Wake wake,DurableEffectContext effect) {
        PostgresSessionContextOperations.nativeEffect(origin,effect);
        protocol.transaction(c->{wakes.verify(c,origin,metadata,wake,effect);return null;});
    }

    private static SessionAuthorityException unknown(Exception cause) {
        return new SessionAuthorityException(SessionAuthorityException.Reason.OUTCOME_UNKNOWN,cause);
    }
}
