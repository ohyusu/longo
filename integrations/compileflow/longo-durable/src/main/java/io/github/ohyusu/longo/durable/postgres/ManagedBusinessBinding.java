package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.business.ManagedBusinessAdapter;
import io.github.ohyusu.longo.durable.effect.*;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import com.alibaba.compileflow.durable.api.effect.*;
import java.time.Duration;
import java.util.Objects;

/**
 * First-party binding of the original business adapter. Publication freezes its instance; trusted
 * assembly attaches exactly one existing Managed runtime. An unattached binding cannot execute.
 * No authority, scheduler, queue, token or replaceable factory is stored here.
 * @hidden
 */
public final class ManagedBusinessBinding implements DurableToolExecutor, DurableToolReconciler {
    private final ManagedBusinessAdapter adapter;
    private volatile PostgresManagedBusinessRuntime runtime;
    private ManagedBusinessBinding(ManagedBusinessAdapter adapter) { this.adapter = Objects.requireNonNull(adapter); }

    public static DurableToolBinding create(ResolvedTool tool, String implementationDigest, ManagedBusinessAdapter adapter) {
        if (Objects.requireNonNull(tool).tool().effectKind() != EffectKind.WRITE)
            throw new IllegalArgumentException("Business receipt binding requires WRITE");
        var bridge = new ManagedBusinessBinding(adapter);
        return DurableToolBinding.reconcile(tool, implementationDigest,
                EffectRecoveryPlan.reconcile(1, 3, Duration.ofMillis(250), Duration.ofSeconds(30)), bridge, bridge);
    }

    public static ManagedBusinessBinding require(DurableToolBinding binding) {
        if (!(Objects.requireNonNull(binding).executor() instanceof ManagedBusinessBinding bridge)
                || binding.reconciler().orElse(null) != bridge || binding.tool().tool().effectKind() != EffectKind.WRITE
                || binding.recoveryPlan().mode() != EffectRecoveryPlan.Mode.RECONCILE || binding.recoveryPlan().maxAttempts() != 1)
            throw new IllegalArgumentException("Business WRITE requires the original first-party binding");
        return bridge;
    }

    synchronized void attach(PostgresManagedBusinessRuntime original) {
        Objects.requireNonNull(original);
        if (runtime != null && runtime != original) throw new IllegalStateException("Original business runtime is already attached");
        runtime = original;
    }
    boolean belongsTo(PostgresManagedBusinessRuntime expected) { return runtime == expected; }
    ManagedBusinessAdapter adapter() { return adapter; }
    /** Actual installed adapter class for whole-artifact publication verification; no adapter method is invoked. */
    public Class<?> adapterType() { return adapter.getClass(); }


    @Override public ToolResult execute(ToolInvocation invocation, DurableEffectContext attempt) {
        return requireRuntime().execute(this, invocation, attempt);
    }
    @Override public EffectReconcileOutcome<ToolResult> reconcile(ToolInvocation invocation, DurableEffectContext attempt) {
        return requireRuntime().reconcile(this, invocation, attempt);
    }
    private PostgresManagedBusinessRuntime requireRuntime() {
        var original = runtime;
        if (original == null) throw new IllegalStateException("Business binding has no original Managed runtime");
        return original;
    }
    @Override public String toString() { return "ManagedBusinessBinding[redacted]"; }
}
