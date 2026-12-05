package io.github.ohyusu.longo.durable.binding;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.progress.DurableModelProgressDelivery;
import io.github.ohyusu.longo.durable.effect.DurableModelExecutor;
import io.github.ohyusu.longo.durable.effect.DurableModelReconciler;
import io.github.ohyusu.longo.harness.model.ResolvedModel;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

/**
 * Exact pinned Model implementation and Provider recovery policy.
 *
 * @param model exact executable Model and provenance
 * @param implementationDigest Host-computed implementation SHA-256
 * @param recoveryPlan occurrence-frozen Provider recovery plan
 * @param executor exact Provider dispatch adapter
 * @param reconciler recovery-only proof adapter, exactly for RECONCILE mode
 * @param responseWindow explicit per-dispatch timeout, independent of the Turn lifetime
 * @param progress application-owned transient observation delivery, excluded from execution identity
 */
public record DurableModelBinding(ResolvedModel model, String implementationDigest, EffectRecoveryPlan recoveryPlan,
        DurableModelExecutor executor, Optional<DurableModelReconciler> reconciler, Optional<Duration> responseWindow,
        Optional<DurableModelProgressDelivery> progress) {
    /**
     * Creates a binding using the invocation or accounted-model time bound.
     *
     * @param model the exact executable Model and provenance
     * @param implementationDigest the Host-computed implementation SHA-256
     * @param recoveryPlan the occurrence-frozen Provider recovery plan
     * @param executor the exact Provider dispatch adapter
     * @param reconciler the recovery-only proof adapter, required exactly for RECONCILE mode
     */
    public DurableModelBinding(ResolvedModel model, String implementationDigest, EffectRecoveryPlan recoveryPlan,
            DurableModelExecutor executor, Optional<DurableModelReconciler> reconciler) {
        this(model, implementationDigest, recoveryPlan, executor, reconciler, Optional.empty(), Optional.empty());
    }

    /**
     * Creates a response-window binding without a transient observer.
     *
     * @param model exact executable Model and provenance
     * @param implementationDigest Host-computed implementation SHA-256
     * @param recoveryPlan occurrence-frozen Provider recovery plan
     * @param executor exact Provider dispatch adapter
     * @param reconciler recovery-only proof adapter
     * @param responseWindow explicit physical dispatch window
     */
    public DurableModelBinding(ResolvedModel model, String implementationDigest, EffectRecoveryPlan recoveryPlan,
            DurableModelExecutor executor, Optional<DurableModelReconciler> reconciler, Optional<Duration> responseWindow) {
        this(model, implementationDigest, recoveryPlan, executor, reconciler, responseWindow, Optional.empty());
    }

    /**
     * Attaches application-owned, best-effort display progress. The model,
     * executor, reconciler and semantic binding identity remain unchanged.
     * Close the delivery after the Host; a stopped delivery never stops execution.
     *
     * @param delivery shared bounded observation resource
     * @return binding with the same authoritative execution closure
     */
    public DurableModelBinding withProgress(DurableModelProgressDelivery delivery) {
        return new DurableModelBinding(model, implementationDigest, recoveryPlan, executor, reconciler,
                responseWindow, Optional.of(Objects.requireNonNull(delivery, "delivery")));
    }

    /**
     * Opens the Runtime's observation scope. Always close it on every await exit,
     * including UNKNOWN or timeout; this does not cancel or settle the Provider.
     *
     * @param context original logical Model context
     * @param attempt original admitted Effect context
     * @return transient scope, or no-op when the application has no consumer
     */
    public DurableModelProgressDelivery.Stream openProgress(ModelCallContext context, DurableEffectContext attempt) {
        return progress.map(delivery -> delivery.open(context, attempt))
                .orElseGet(DurableModelProgressDelivery::unobserved);
    }

    /**
     * Pins an explicit physical dispatch window into this binding's identity.
     * @param window positive finite duration, at most seven days
     * @return exact new binding
     */
    public DurableModelBinding withResponseWindow(Duration window) {
        return new DurableModelBinding(model, implementationDigest, recoveryPlan, executor, reconciler,
                Optional.of(Objects.requireNonNull(window, "window")), progress);
    }

    /** @return explicit dispatch window or the already pinned accounting response window */
    public Optional<Duration> effectiveResponseWindow() {
        return responseWindow.or(() -> model.attemptPolicy().map(policy -> policy.responseWindow()));
    }

    /**
     * Validates one complete fail-closed Provider binding.
     *
     * @param model exact executable Model and provenance
     * @param implementationDigest Host-computed implementation SHA-256
     * @param recoveryPlan occurrence-frozen Provider recovery plan
     * @param executor exact Provider dispatch adapter
     * @param reconciler recovery-only proof adapter, exactly for RECONCILE mode
     * @param responseWindow explicit per-dispatch timeout, independent of the Turn lifetime
     * @param progress application-owned transient observation delivery
     */
    public DurableModelBinding {
        model = Objects.requireNonNull(model, "model");
        implementationDigest = DurableBindingIdentities.requireDigest(implementationDigest, "implementationDigest");
        recoveryPlan = Objects.requireNonNull(recoveryPlan, "recoveryPlan");
        executor = Objects.requireNonNull(executor, "executor");
        reconciler = Objects.requireNonNull(reconciler, "reconciler");
        responseWindow = Objects.requireNonNull(responseWindow, "responseWindow");
        progress = Objects.requireNonNull(progress, "progress");
        responseWindow.ifPresent(window -> {
            if (window.isZero() || window.isNegative() || window.compareTo(Duration.ofDays(7)) > 0) {
                throw new IllegalArgumentException("Provider response window must be positive and at most seven days");
            }
        });
        if ((recoveryPlan.mode() == EffectRecoveryPlan.Mode.RECONCILE) != reconciler.isPresent()) {
            throw new IllegalArgumentException("Exactly RECONCILE policy requires a Model reconciler");
        }
    }

    /**
     * Creates a manual-recovery binding that invokes the pinned AgentModel.
     *
     * @param model exact executable Model and provenance
     * @param implementationDigest Host-computed implementation SHA-256
     * @return manual-recovery Provider binding
     */
    public static DurableModelBinding manual(ResolvedModel model, String implementationDigest) {
        ResolvedModel exact = Objects.requireNonNull(model, "model");
        return new DurableModelBinding(exact, implementationDigest, EffectRecoveryPlan.manual(),
                DurableModelExecutor.fromModel(exact.model()), Optional.empty());
    }

    /**
     * Creates an explicitly idempotent bounded-retry Provider binding.
     *
     * @param model exact executable Model and provenance
     * @param implementationDigest Host-computed implementation SHA-256
     * @param recoveryPlan bounded retry plan
     * @param executor idempotent Provider dispatch adapter
     * @return bounded-retry binding
     */
    public static DurableModelBinding retry(ResolvedModel model, String implementationDigest,
            EffectRecoveryPlan recoveryPlan, DurableModelExecutor executor) {
        EffectRecoveryPlan exactPlan = Objects.requireNonNull(recoveryPlan, "recoveryPlan");
        if (exactPlan.mode() != EffectRecoveryPlan.Mode.RETRY) {
            throw new IllegalArgumentException("recoveryPlan must use RETRY mode");
        }
        return new DurableModelBinding(model, implementationDigest, exactPlan, executor, Optional.empty());
    }

    /**
     * Creates a Provider binding with explicit recovery-only reconciliation.
     *
     * @param model exact executable Model and provenance
     * @param implementationDigest Host-computed implementation SHA-256
     * @param recoveryPlan bounded reconcile plan
     * @param executor exact Provider dispatch adapter
     * @param reconciler recovery-only proof adapter
     * @return reconcile binding
     */
    public static DurableModelBinding reconcile(ResolvedModel model, String implementationDigest,
            EffectRecoveryPlan recoveryPlan, DurableModelExecutor executor, DurableModelReconciler reconciler) {
        EffectRecoveryPlan exactPlan = Objects.requireNonNull(recoveryPlan, "recoveryPlan");
        if (exactPlan.mode() != EffectRecoveryPlan.Mode.RECONCILE) {
            throw new IllegalArgumentException("recoveryPlan must use RECONCILE mode");
        }
        return new DurableModelBinding(model, implementationDigest, exactPlan, executor,
                Optional.of(Objects.requireNonNull(reconciler, "reconciler")));
    }

    /**
     * Uses the existing CF recovery owner for an accounted generation-only adapter.
     * The persistent attempt store must survive worker replacement. Re-execution
     * first checks its original response window and never repeats a reserved attempt.
     *
     * @param model the exact generation-only Model with persistent attempt evidence
     * @param implementationDigest the Host-computed implementation SHA-256
     * @param recoveryPlan the bounded RETRY plan owned by CF recovery
     * @return an accounted generation-only retry binding
     */
    public static DurableModelBinding accountedGeneration(ResolvedModel model, String implementationDigest,
            EffectRecoveryPlan recoveryPlan) {
        if (model.attemptEvidence().isEmpty() || !model.attemptEvidence().orElseThrow().policy().generationOnly()) {
            throw new IllegalArgumentException("An accounted GENERATION_ONLY model is required");
        }
        return retry(model, implementationDigest, recoveryPlan, DurableModelExecutor.fromModel(model.model()));
    }

    /**
     * Creates the manual binding used by an Agent's default Harness Model.
     *
     * @param agent immutable Agent definition
     * @param implementationDigest Host-computed implementation SHA-256
     * @return exact pinned default Model binding
     */
    public static DurableModelBinding agentDefault(Agent agent, String implementationDigest) {
        Agent exact = Objects.requireNonNull(agent, "agent");
        return manual(new ResolvedModel(ContributionIdentity.of("harness.agent-model:" + exact.id().value(),
                                exact.version()), exact.model()), implementationDigest);
    }
}
