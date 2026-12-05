package io.github.ohyusu.longo.durable.effect;

import com.alibaba.compileflow.durable.api.wait.WaitOutcome;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.time.Instant;
import java.util.Objects;

/** Validates the current native Effect before observing an explicitly prepared Longo Wait. @hidden */
public final class DurableWaitObservations {
    private DurableWaitObservations() {}

    public static DurableWaitObservation observe(WaitOutcome outcome, String requestId,
            String runId, String effectId, Instant observedAt) {
        if (outcome == null) throw new IllegalStateException("Committed Wait outcome is unavailable");
        EffectInvocation invocation = EffectInvocation.current()
                .orElseThrow(() -> new IllegalStateException("Current native Effect invocation is unavailable"));
        if (!runId.equals(invocation.runId()) || !effectId.equals(invocation.effectId()))
            throw new IllegalArgumentException("Wait observation belongs to another Run or Effect");
        return new DurableWaitObservation(requestId, outcome, observedAt);
    }

    public static void requireRequest(DurableWaitObservation observation, String requestId) {
        if (!Objects.requireNonNull(observation, "observation").requestId().equals(requestId))
            throw new IllegalArgumentException("Wait observation belongs to another prepared request");
    }
}
