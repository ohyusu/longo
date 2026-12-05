package example;

import com.alibaba.compileflow.durable.api.wait.WaitOutcome;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.time.Instant;
import java.util.Objects;
import example.OperationProtocol.*;

/** Short native Effects prepare and adopt facts; ordinary business waiting consumes no Effect worker. */
public final class OperationActions {
    private final OperationStore store;
    private final Observation observation;
    public OperationActions(OperationStore store) { this(store, Observation.NONE); }

    // Package-private fault-probe seam. Ordinary consumers have no observer or fault injection.
    OperationActions(OperationStore store, Observation observation) {
        this.store = Objects.requireNonNull(store, "store");
        this.observation = Objects.requireNonNull(observation, "observation");
    }

    public Prepared prepare(Request request, String effectId) {
        EffectInvocation invocation = requireInvocation(request.runId(), effectId);
        observation.entered("prepare", invocation);
        Prepared prepared = store.prepare(Prepared.of(request, effectId));
        observation.committed("prepare", invocation, prepared);
        return prepared;
    }
    public Instant deadline(Prepared prepared) { return prepared.request().deadline(); }

    public Outcome adopt(Prepared prepared, WaitOutcome waitOutcome, String receiptDigest, String effectId) {
        EffectInvocation invocation = requireInvocation(prepared.request().runId(), effectId);
        observation.entered("adopt", invocation);
        Outcome outcome = store.adopt(prepared, Objects.requireNonNull(waitOutcome, "waitOutcome"), receiptDigest, effectId);
        observation.committed("adopt", invocation, outcome);
        return outcome;
    }
    private static EffectInvocation requireInvocation(String runId, String effectId) {
        EffectInvocation current = EffectInvocation.current().orElseThrow(
                () -> new IllegalStateException("A real admitted native Effect invocation is required"));
        if (!runId.equals(current.runId()) || !effectId.equals(current.effectId()))
            throw new IllegalArgumentException("Effect identity does not match the original Run");
        return current;
    }

    interface Observation {
        Observation NONE = new Observation() {};
        default void entered(String element, EffectInvocation invocation) {}
        default void committed(String element, EffectInvocation invocation, Object result) {}
    }
}
