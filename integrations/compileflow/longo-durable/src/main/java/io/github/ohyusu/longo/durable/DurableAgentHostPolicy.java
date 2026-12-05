package io.github.ohyusu.longo.durable;

import io.github.ohyusu.longo.api.admission.FinalizationGate;
import io.github.ohyusu.longo.durable.admission.DurableToolAdmissionDecision;
import io.github.ohyusu.longo.durable.admission.DurableToolAdmissionGate;
import io.github.ohyusu.longo.durable.binding.DurableBindingIdentities;
import java.util.Objects;
import java.util.Optional;

/**
 * Exact Host-owned admission semantics shared by Local and Durable assembly.
 *
 * <p>The digest identifies implementation and configuration, not merely the
 * presence of a callback. A historical Run may resolve only the exact policy
 * binding it admitted at Start.</p>
 *
 * <p>These callbacks are bounded policy decisions executed as Effects. A Tool
 * gate requests open-ended human interaction by returning
 * {@link DurableToolAdmissionDecision.Outcome#REQUIRE_APPROVAL}; the bundled
 * Process then releases the Effect lease and enters a CompileFlow Wait.</p>
 *
 * @param toolAdmissionGate exact complete-batch pre-dispatch boundary
 * @param finalizationGate exact non-rewriting final-response boundary
 * @param bindingDigest Host-computed semantic policy SHA-256
 */
public record DurableAgentHostPolicy(Optional<DurableToolAdmissionGate> toolAdmissionGate,
        Optional<FinalizationGate> finalizationGate, String bindingDigest) {
    /**
     * Validates one exact Host policy binding.
     *
     * @param toolAdmissionGate exact complete-batch pre-dispatch boundary
     * @param finalizationGate exact non-rewriting final-response boundary
     * @param bindingDigest Host-computed semantic policy SHA-256
     */
    public DurableAgentHostPolicy {
        toolAdmissionGate = Objects.requireNonNull(toolAdmissionGate, "toolAdmissionGate");
        finalizationGate = Objects.requireNonNull(finalizationGate, "finalizationGate");
        bindingDigest = DurableBindingIdentities.requireDigest(bindingDigest, "bindingDigest");
    }
}
