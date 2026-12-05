package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.durable.material.ExecutionRegistration;
import io.github.ohyusu.longo.durable.material.ResourceBinding;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.time.Instant;
import java.util.Objects;

/** Original frame/source joins carried directly to the first-party reader; never inferred from Tool input. @hidden */
public final class VerifiedWorkspaceRead {
    private final TurnRef turn;
    private final String releaseRef;
    private final ExecutionRegistration registration;
    private final ResourceBinding resource;
    private final ToolInvocation invocation;
    private final EffectInvocation nativeInvocation;
    private final Instant deadline;

    VerifiedWorkspaceRead(TurnRef turn, String releaseRef, ExecutionRegistration registration,
            ResourceBinding resource, ToolInvocation invocation, EffectInvocation nativeInvocation, Instant deadline) {
        this.turn = Objects.requireNonNull(turn); this.releaseRef = Objects.requireNonNull(releaseRef);
        this.registration = Objects.requireNonNull(registration); this.resource = Objects.requireNonNull(resource);
        this.invocation = Objects.requireNonNull(invocation); this.nativeInvocation = Objects.requireNonNull(nativeInvocation);
        this.deadline = Objects.requireNonNull(deadline);
    }
    public TurnRef turn() { return turn; }
    public String releaseRef() { return releaseRef; }
    public ExecutionRegistration registration() { return registration; }
    public ResourceBinding resource() { return resource; }
    public ToolInvocation invocation() { return invocation; }
    public EffectInvocation nativeInvocation() { return nativeInvocation; }
    public Instant deadline() { return deadline; }
    @Override public String toString() { return "VerifiedWorkspaceRead[redacted]"; }
}
