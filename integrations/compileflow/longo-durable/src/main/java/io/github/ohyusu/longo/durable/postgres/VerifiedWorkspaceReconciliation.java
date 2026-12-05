package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.durable.material.*;
import java.time.Instant;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.util.Objects;

/** Recovery-only original-attempt observation; carries no new allocation or write grant. @hidden */
public final class VerifiedWorkspaceReconciliation<T extends PreparedOperation> {
    private final T prepared;
    private final VerifiedAppliedApproval approval;
    private final ToolInvocation invocation;
    private final EffectInvocation invocationAuthority;
    private final Instant deadline;

    VerifiedWorkspaceReconciliation(T prepared, VerifiedAppliedApproval approval,
            ToolInvocation invocation, EffectInvocation invocationAuthority, Instant deadline) {
        this.prepared = Objects.requireNonNull(prepared);
        this.approval = Objects.requireNonNull(approval);
        this.invocation = Objects.requireNonNull(invocation);
        this.invocationAuthority = Objects.requireNonNull(invocationAuthority);
        this.deadline = Objects.requireNonNull(deadline);
    }

    public T prepared() { return prepared; }
    public VerifiedAppliedApproval approval() { return approval; }
    public ToolInvocation invocation() { return invocation; }
    public EffectInvocation invocationAuthority() { return invocationAuthority; }
    public OccurrenceRef originalOccurrence() { return prepared.source().occurrenceRef(); }
    public Instant deadline() { return deadline; }
    @Override public String toString() { return "VerifiedWorkspaceReconciliation[redacted]"; }
}
