package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.durable.material.*;
import java.time.Instant;
import java.util.Objects;

/** Original approval and operation for receipt observation; never a dispatch, budget or renewed approval grant. */
public final class VerifiedBusinessReconciliation {
    private final PreparedBusinessOperation prepared;
    private final VerifiedAppliedApproval approval;
    private final ToolInvocation invocation;
    private final ActorRef executor;
    private final Instant deadline;
    VerifiedBusinessReconciliation(PreparedBusinessOperation prepared, VerifiedAppliedApproval approval,
            ToolInvocation invocation, ActorRef executor, Instant deadline) {
        this.prepared = Objects.requireNonNull(prepared); this.approval = Objects.requireNonNull(approval);
        this.invocation = Objects.requireNonNull(invocation);
        this.executor = Objects.requireNonNull(executor); this.deadline = Objects.requireNonNull(deadline);
    }
    public PreparedBusinessOperation prepared() { return prepared; }
    public VerifiedAppliedApproval approval() { return approval; }
    public ToolInvocation invocation() { return invocation; }
    public ActorRef executor() { return executor; }
    public Instant deadline() { return deadline; }
    @Override public String toString() { return "VerifiedBusinessReconciliation[redacted]"; }
}
