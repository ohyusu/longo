package io.github.ohyusu.longo.durable.admission;

import io.github.ohyusu.longo.api.admission.ToolAdmissionContext;
import java.util.concurrent.CompletionStage;

/**
 * Bounded Durable pre-dispatch policy boundary for one exact Tool call.
 *
 * <p>The gate decides only whether dispatch is accepted, rejected, or must
 * enter the Process-native approval Wait. It must not wait for a person.</p>
 */
@FunctionalInterface
public interface DurableToolAdmissionGate {
    /**
     * @param context exact validated invocation awaiting dispatch admission
     * @return bounded policy decision; human approval is represented as a Wait request
     */
    CompletionStage<DurableToolAdmissionDecision> admit(ToolAdmissionContext context);
}
