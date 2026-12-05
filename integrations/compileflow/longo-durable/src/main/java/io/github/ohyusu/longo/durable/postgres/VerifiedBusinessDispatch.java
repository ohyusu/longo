package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.durable.material.*;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.time.Instant;
import java.util.Objects;

/** Created by the original Session/native bridge after approval, registration and reservation joins. */
public final class VerifiedBusinessDispatch {
    private final PreparedBusinessOperation prepared;
    private final VerifiedAppliedApproval approval;
    private final ToolInvocation invocation;
    private final InvocationAuthority invocationAuthority;
    private final BudgetEvidence budget;
    private final ManagedMaterialHost.RuntimeEvidence runtime;
    private final EffectInvocation nativeInvocation;
    private final ActorRef executor;
    private final Instant deadline;
    VerifiedBusinessDispatch(PreparedBusinessOperation prepared, VerifiedAppliedApproval approval,
            ToolInvocation invocation, InvocationAuthority invocationAuthority, BudgetEvidence budget,
            ManagedMaterialHost.RuntimeEvidence runtime, EffectInvocation nativeInvocation, ActorRef executor, Instant deadline) {
        this.prepared = Objects.requireNonNull(prepared); this.approval = Objects.requireNonNull(approval);
        this.invocation = Objects.requireNonNull(invocation); this.invocationAuthority = Objects.requireNonNull(invocationAuthority);
        this.budget = Objects.requireNonNull(budget); this.runtime = Objects.requireNonNull(runtime);
        this.nativeInvocation = Objects.requireNonNull(nativeInvocation); this.executor = Objects.requireNonNull(executor);
        this.deadline = Objects.requireNonNull(deadline);
    }
    public PreparedBusinessOperation prepared() { return prepared; }
    public VerifiedAppliedApproval approval() { return approval; }
    public ToolInvocation invocation() { return invocation; }
    public InvocationAuthority invocationAuthority() { return invocationAuthority; }
    public BudgetEvidence budget() { return budget; }
    public ManagedMaterialHost.RuntimeEvidence runtime() { return runtime; }
    public EffectInvocation nativeInvocation() { return nativeInvocation; }
    public ActorRef executor() { return executor; }
    public Instant deadline() { return deadline; }
    @Override public String toString() { return "VerifiedBusinessDispatch[redacted]"; }
}
