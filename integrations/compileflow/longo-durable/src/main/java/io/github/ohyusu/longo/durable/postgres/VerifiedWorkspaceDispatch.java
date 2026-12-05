package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.durable.material.*;
import java.time.Instant;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.util.Objects;

/** Created only by the source runtime after exact approval, registration, reservation and native dispatch joins. @hidden */
public final class VerifiedWorkspaceDispatch<T extends PreparedOperation> {
    private final T prepared;
    private final VerifiedAppliedApproval approval;
    private final ToolInvocation invocation;
    private final InvocationAuthority invocationAuthority;
    private final BudgetEvidence budget;
    private final EffectInvocation nativeInvocation;
    private final ManagedMaterialHost.RuntimeEvidence runtime;
    private final Instant deadline;

    VerifiedWorkspaceDispatch(T prepared, VerifiedAppliedApproval approval,
            ToolInvocation invocation, InvocationAuthority invocationAuthority, BudgetEvidence budget,
            ManagedMaterialHost.RuntimeEvidence runtime, EffectInvocation nativeInvocation, Instant deadline) {
        this.prepared = Objects.requireNonNull(prepared);
        this.approval = Objects.requireNonNull(approval);
        this.invocation = Objects.requireNonNull(invocation);
        this.invocationAuthority = Objects.requireNonNull(invocationAuthority);
        this.budget = Objects.requireNonNull(budget);
        this.runtime = Objects.requireNonNull(runtime);
        this.nativeInvocation = Objects.requireNonNull(nativeInvocation);
        this.deadline = Objects.requireNonNull(deadline);
    }

    public T prepared() { return prepared; }
    public VerifiedAppliedApproval approval() { return approval; }
    public ToolInvocation invocation() { return invocation; }
    public InvocationAuthority invocationAuthority() { return invocationAuthority; }
    public OccurrenceRef originalOccurrence() { return prepared.source().occurrenceRef(); }
    public EffectInvocation nativeInvocation() { return nativeInvocation; }
    public BudgetEvidence budget() { return budget; }
    public ManagedMaterialHost.RuntimeEvidence runtime() { return runtime; }
    public Instant deadline() { return deadline; }
    @Override public String toString() { return "VerifiedWorkspaceDispatch[redacted]"; }
}
