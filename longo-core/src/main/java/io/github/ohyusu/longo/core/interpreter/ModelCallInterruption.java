package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import java.time.Instant;
import java.util.Map;

/**
 * Classifies deadline and cancellation signals against exact physical model-attempt state.
 */
final class ModelCallInterruption {
    private ModelCallInterruption() {
    }

    static RunStop timeout(ModelCallContext context, boolean boundaryPossiblyStarted) {
        if (!boundaryPossiblyStarted || context.occurrence().snapshot().provesNoActiveAttempt()) {
            return new RunStop(RunTermination.LIMIT_REACHED, "budget.duration",
                    "Run duration budget was exhausted with no active Provider attempt");
        }
        return new RunStop(RunTermination.MODEL_OUTCOME_UNKNOWN, "model.timeout-outcome-unknown",
                "Model call timed out; provider acceptance, response, and cost are unknown");
    }

    static Decision cancellation(ModelCallContext context, boolean userCancelled, Instant now, Instant deadline,
            boolean boundaryPossiblyStarted) {
        var occurrence = context.occurrence().snapshot();
        if (occurrence.provesNoActiveAttempt()) {
            return !userCancelled && !now.isBefore(deadline)
                    ? new Decision(new RunStop(RunTermination.LIMIT_REACHED, "budget.duration",
                                    "Run duration budget was exhausted between Provider attempts"), Map.of())
                    : Decision.known();
        }
        if (!boundaryPossiblyStarted) {
            return Decision.known();
        }
        return new Decision(new RunStop(RunTermination.MODEL_OUTCOME_UNKNOWN, "model.cancelled-outcome-unknown",
                        "Model call was cancelled after dispatch may have started; provider acceptance, response, and cost are unknown"),
                Map.of("errorCode", "model.cancelled-outcome-unknown", "occurrencePhase", occurrence.phase().name()));
    }

    record Decision(RunStop stop, Map<String, String> unknownFacts) {
        private static Decision known() {
            return new Decision(null, Map.of());
        }
    }
}
