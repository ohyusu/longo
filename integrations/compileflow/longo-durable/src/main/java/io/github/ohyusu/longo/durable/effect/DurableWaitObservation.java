package io.github.ohyusu.longo.durable.effect;

import com.alibaba.compileflow.durable.api.wait.WaitOutcome;
import java.time.Instant;
import java.util.Objects;

/**
 * A Longo observation of one prepared business Wait. observedAt is the first application
 * observation time, retained for replay; it is not the native Store resolution time.
 * This value is historical data and grants no permission for a new external operation.
 * @hidden
 */
public record DurableWaitObservation(String requestId, WaitOutcome outcome, Instant observedAt) {
    public DurableWaitObservation {
        Objects.requireNonNull(requestId, "requestId");
        if (requestId.isBlank() || requestId.length() > 512)
            throw new IllegalArgumentException("Invalid prepared Wait request identity");
        Objects.requireNonNull(outcome, "outcome");
        observedAt = Objects.requireNonNull(observedAt, "observedAt").truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    }
}
