package io.github.ohyusu.longo.durable.model;

import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.core.causal.AgentModelBudget;
import io.github.ohyusu.longo.core.model.*;
import io.github.ohyusu.longo.durable.evidence.PostgresModelAttemptStore;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import java.util.function.Function;

/** Exact first-party accounting and original-Run logical selection closure. @hidden */
public final class ManagedAccountedModel implements AgentModel, ModelAttemptEvidence {
    private final AccountedAgentModel accounted;
    final PostgresModelAttemptStore store;
    final Class<? extends AgentModel> providerImplementation;

    ManagedAccountedModel(AgentModel provider, PostgresModelAttemptStore store, ModelAttemptPolicy policy,
            Function<ModelRequest, ModelAttemptCost> cost, Clock clock) {
        store.requireManagedMode();
        if (provider instanceof ModelAttemptEvidence) throw new IllegalArgumentException("Managed accounting cannot nest an accounted provider");
        this.store = store;
        this.providerImplementation = provider.getClass();
        this.accounted = new AccountedAgentModel(provider, store, policy, cost, clock);
    }

    @Override public String id() { return accounted.id(); }
    @Override public Optional<String> executionScope() { return accounted.executionScope(); }
    @Override public Optional<String> modelExecutionScope() { return executionScope(); }
    @Override public String modelId() { return id(); }
    @Override public ModelCapabilities capabilities() { return accounted.capabilities(); }
    @Override public ModelAttemptPolicy policy() { return accounted.policy(); }

    @Override public Optional<AcceptedOutcome> acceptedOutcome(ModelRequest request, ModelCallContext context) {
        String binding = ModelRequestIdentity.digest(id(), executionScope(), policy().identity(), request);
        Optional<AcceptedOutcome> selected = store.selectedOutcome(binding, context);
        if (selected.isPresent()) return selected;
        return accounted.acceptedOutcome(request, context).map(physical -> store.selectOutcome(binding, context, physical));
    }

    @Override public List<ModelAttemptStore.AttemptEvidence> physicalAttempts(ModelRequest request, ModelCallContext context) {
        store.requireBoundRun(context);
        return accounted.physicalAttempts(request, context);
    }

    List<ModelAttemptStore.AttemptEvidence> physicalAttempts(java.sql.Connection connection,
            ModelRequest request, ModelCallContext context) throws java.sql.SQLException {
        return accounted.validatePhysicalAttempts(request, context, store.observeCall(connection, context));
    }

    @Override public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
            Consumer<ModelStreamEvent> sink) {
        try {
            Optional<AcceptedOutcome> original = acceptedOutcome(request, context);
            if (original.isPresent()) return completed(original.orElseThrow());
            AgentModelBudget.enforceInput(request, context.runLimits());
            CompletableFuture<ModelResponse> result = new CompletableFuture<>();
            accounted.generate(request, context, sink).whenComplete((response, problem) -> {
                try {
                    // Physical persistence precedes this callback, including failures and late usage.
                    Optional<AcceptedOutcome> accepted = acceptedOutcome(request, context);
                    if (accepted.isPresent()) {
                        completed(accepted.orElseThrow()).whenComplete((value, failure) -> {
                            if (failure == null) result.complete(value); else result.completeExceptionally(failure);
                        });
                    } else if (problem != null) result.completeExceptionally(problem);
                    else result.completeExceptionally(new IllegalStateException("Accounted response has no original accepted evidence"));
                } catch (RuntimeException | Error failure) { result.completeExceptionally(failure); }
            });
            return result;
        } catch (RuntimeException failure) { return CompletableFuture.failedFuture(failure); }
    }

    static CompletionStage<ModelResponse> completed(AcceptedOutcome outcome) {
        return outcome.response().<CompletionStage<ModelResponse>>map(CompletableFuture::completedFuture)
            .orElseGet(() -> CompletableFuture.failedFuture(failure(outcome)));
    }

    static ModelExecutionException failure(AcceptedOutcome outcome) {
        String code = outcome.failureCode().orElseThrow();
        return new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, code, code, null,
                outcome.providerResponseId(), Optional.empty(), outcome.usage());
    }
}
