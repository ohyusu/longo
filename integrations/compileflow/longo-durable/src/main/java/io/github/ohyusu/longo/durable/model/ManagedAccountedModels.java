package io.github.ohyusu.longo.durable.model;

import io.github.ohyusu.longo.core.model.ModelAttemptEvidence;
import io.github.ohyusu.longo.core.model.ModelRequestIdentity;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.effect.*;
import io.github.ohyusu.longo.durable.evidence.PostgresModelAttemptStore;
import io.github.ohyusu.longo.harness.model.ResolvedModel;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

/** Trusted construction of the complete Managed accounting execution/evidence closure. @hidden */
public final class ManagedAccountedModels {
    private static final String CONTRACT = "cfa.managed-accounted-binding/1;factory=1;executor=1;reconciler=read-only/1;run-budget=cfa.model-run-budget/1;logical-result=cfa.model-logical-result/1";
    private ManagedAccountedModels() {}

    public static DurableModelBinding bind(AgentModel provider, ContributionIdentity provenance,
            String implementationDigest, ModelAttemptPolicy policy, Function<ModelRequest, ModelAttemptCost> cost,
            PostgresModelAttemptStore store, Clock clock, EffectRecoveryPlan recoveryPlan) {
        requireRecovery(recoveryPlan);
        ManagedAccountedModel model = new ManagedAccountedModel(provider, store, policy, cost, clock);
        ManagedExecutor executor = new ManagedExecutor(model);
        return new DurableModelBinding(new ResolvedModel(provenance, model), implementationDigest, recoveryPlan,
                executor, Optional.of(new ManagedReconciler(model)));
    }

    public static void requireBinding(DurableModelBinding binding, PostgresModelAttemptStore expectedStore) {
        Objects.requireNonNull(expectedStore, "expectedStore").requireManagedMode();
        ManagedAccountedModel model = requireClosure(binding);
        if (model.store != expectedStore) throw new IllegalArgumentException("Managed binding belongs to another original accounting store");
    }

    /** Reads through the original managed closure on its caller-owned source connection. @hidden */
    public static java.util.List<io.github.ohyusu.longo.api.model.ModelAttemptStore.AttemptEvidence> physicalAttempts(
            java.sql.Connection connection, DurableModelBinding binding, ModelRequest request,
            ModelCallContext context) throws java.sql.SQLException {
        return requireClosure(binding).physicalAttempts(connection, request, context);
    }

    public static Optional<String> bindingContract(DurableModelBinding binding) {
        Objects.requireNonNull(binding, "binding");
        boolean managed = binding.model().model() instanceof ManagedAccountedModel
                || binding.model().attemptEvidence().filter(ManagedAccountedModel.class::isInstance).isPresent()
                || binding.executor() instanceof ManagedExecutor
                || binding.reconciler().filter(ManagedReconciler.class::isInstance).isPresent();
        if (!managed) return Optional.empty();
        requireClosure(binding);
        return Optional.of(CONTRACT);
    }

    /** Returns only the original Provider implementation class after validating the complete closure. */
    public static Class<? extends AgentModel> providerImplementation(DurableModelBinding binding) {
        return requireClosure(binding).providerImplementation;
    }

    /** Classifies only first-party budget provenance, never a Provider-selected error-code prefix. */
    public static boolean isBudgetFailure(DurableModelBinding binding, ModelRequest request, ModelCallContext context,
            ModelExecutionException failure) {
        if (bindingContract(binding).isEmpty()) return false;
        ManagedAccountedModel model = requireClosure(binding);
        String requestBinding = ModelRequestIdentity.digest(model.id(), model.executionScope(), model.policy().identity(), request);
        return model.store.isManagedBudgetFailure(requestBinding, context, failure);
    }

    /** Reads the original immutable gate decision without selecting a new result or reserving an attempt. */
    public static boolean originalBudgetRejection(DurableModelBinding binding, ModelRequest request,
            ModelCallContext context, ModelAttemptEvidence.AcceptedOutcome outcome) {
        if (bindingContract(binding).isEmpty()) return false;
        ManagedAccountedModel model = requireClosure(binding);
        String requestBinding = ModelRequestIdentity.digest(model.id(), model.executionScope(), model.policy().identity(), request);
        return model.store.originalBudgetRejection(requestBinding, context, outcome);
    }

    private static ManagedAccountedModel requireClosure(DurableModelBinding binding) {
        Objects.requireNonNull(binding, "binding");
        if (!(binding.model().model() instanceof ManagedAccountedModel model)
                || binding.model().attemptEvidence().orElse(null) != model
                || !(binding.executor() instanceof ManagedExecutor executor) || executor.model != model
                || !(binding.reconciler().orElse(null) instanceof ManagedReconciler reconciler) || reconciler.model != model) {
            throw new IllegalArgumentException("Managed model, evidence and execution must share their original trusted closure");
        }
        model.store.requireManagedMode(); requireRecovery(binding.recoveryPlan());
        return model;
    }

    private static void requireRecovery(EffectRecoveryPlan plan) {
        if (Objects.requireNonNull(plan, "recoveryPlan").mode() != EffectRecoveryPlan.Mode.RECONCILE || plan.maxAttempts() != 1) {
            throw new IllegalArgumentException("Managed accounting requires bounded read-only reconciliation and one native dispatch");
        }
    }

    private static final class ManagedExecutor implements DurableModelExecutor {
        private final ManagedAccountedModel model;
        private ManagedExecutor(ManagedAccountedModel model) { this.model = model; }
        @Override public CompletionStage<ModelResponse> execute(ModelRequest request, ModelCallContext context,
                DurableEffectContext effect) {
            return execute(request, context, effect, ignored -> {});
        }
        @Override public CompletionStage<ModelResponse> execute(ModelRequest request, ModelCallContext context,
                DurableEffectContext effect, java.util.function.Consumer<ModelStreamEvent> progress) {
            Objects.requireNonNull(effect, "effect");
            return model.generate(request, context, Objects.requireNonNull(progress, "progress"));
        }
    }

    private static final class ManagedReconciler implements DurableModelReconciler {
        private final ManagedAccountedModel model;
        private ManagedReconciler(ManagedAccountedModel model) { this.model = model; }
        @Override public EffectReconcileOutcome<ModelResponse> reconcile(ModelRequest request, ModelCallContext context,
                DurableEffectContext effect) {
            Objects.requireNonNull(effect, "effect");
            var original = model.acceptedOutcome(request, context);
            if (original.isEmpty()) return EffectReconcileOutcome.unknown();
            var outcome = original.orElseThrow();
            if (outcome.failureCode().isPresent()) throw ManagedAccountedModel.failure(outcome);
            return EffectReconcileOutcome.confirmed(outcome.response().orElseThrow());
        }
    }
}
