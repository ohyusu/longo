package io.github.ohyusu.longo.durable.binding;

import io.github.ohyusu.longo.durable.effect.DurableToolExecutor;
import io.github.ohyusu.longo.durable.effect.DurableToolReconciler;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import java.util.Objects;
import java.util.Optional;

/**
 * Exact application implementation and Process recovery policy for one Tool.
 */
public record DurableToolBinding(ResolvedTool tool, String implementationDigest, EffectRecoveryPlan recoveryPlan,
        DurableToolExecutor executor, Optional<DurableToolReconciler> reconciler) {
    /**
     * Validates a complete fail-closed Tool binding.
     *
     * @param tool exact executable Tool and provenance
     * @param implementationDigest Host-computed implementation SHA-256
     * @param recoveryPlan exact CompileFlow Effect recovery semantics
     * @param executor exact Effect dispatch adapter
     * @param reconciler recovery-only proof adapter, when required
     */
    public DurableToolBinding {
        tool = Objects.requireNonNull(tool, "tool");
        implementationDigest = DurableBindingIdentities.requireDigest(implementationDigest, "implementationDigest");
        recoveryPlan = Objects.requireNonNull(recoveryPlan, "recoveryPlan");
        executor = Objects.requireNonNull(executor, "executor");
        reconciler = Objects.requireNonNull(reconciler, "reconciler");
        if ((recoveryPlan.mode() == EffectRecoveryPlan.Mode.RECONCILE) != reconciler.isPresent()) {
            throw new IllegalArgumentException("Exactly RECONCILE policy requires a reconciler");
        }
    }

    /**
     * Creates a binding with no automatic recovery.
     *
     * @param tool exact executable Tool and provenance
     * @param implementationDigest Host-computed implementation SHA-256
     * @param executor exact Effect dispatch adapter
     * @return manual-recovery binding
     */
    public static DurableToolBinding manual(ResolvedTool tool, String implementationDigest,
            DurableToolExecutor executor) {
        return new DurableToolBinding(tool, implementationDigest, EffectRecoveryPlan.manual(), executor,
                Optional.empty());
    }

    /**
     * Creates an explicitly idempotent bounded-retry binding.
     *
     * @param tool exact executable Tool and provenance
     * @param implementationDigest Host-computed implementation SHA-256
     * @param recoveryPlan bounded retry plan
     * @param executor idempotent Effect dispatch adapter
     * @return bounded-retry binding
     */
    public static DurableToolBinding retry(ResolvedTool tool, String implementationDigest,
            EffectRecoveryPlan recoveryPlan, DurableToolExecutor executor) {
        EffectRecoveryPlan exactPlan = Objects.requireNonNull(recoveryPlan, "recoveryPlan");
        if (exactPlan.mode() != EffectRecoveryPlan.Mode.RETRY) {
            throw new IllegalArgumentException("recoveryPlan must use RETRY mode");
        }
        return new DurableToolBinding(tool, implementationDigest, exactPlan, executor, Optional.empty());
    }

    /**
     * Creates a binding with explicit recovery-only reconciliation.
     *
     * @param tool exact executable Tool and provenance
     * @param implementationDigest Host-computed implementation SHA-256
     * @param recoveryPlan bounded reconcile plan
     * @param executor exact Effect dispatch adapter
     * @param reconciler recovery-only proof adapter
     * @return reconcile binding
     */
    public static DurableToolBinding reconcile(ResolvedTool tool, String implementationDigest,
            EffectRecoveryPlan recoveryPlan, DurableToolExecutor executor, DurableToolReconciler reconciler) {
        EffectRecoveryPlan exactPlan = Objects.requireNonNull(recoveryPlan, "recoveryPlan");
        if (exactPlan.mode() != EffectRecoveryPlan.Mode.RECONCILE) {
            throw new IllegalArgumentException("recoveryPlan must use RECONCILE mode");
        }
        return new DurableToolBinding(tool, implementationDigest, exactPlan, executor,
                Optional.of(Objects.requireNonNull(reconciler, "reconciler")));
    }

    /**
     * @return exact provider-visible Tool name in the pinned universe
     */
    public String toolName() {
        return tool.tool().spec().name();
    }
}
