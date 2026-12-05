package io.github.ohyusu.longo.governance.attestation;

import java.util.concurrent.CompletionStage;

/**
 * Required correctness barrier for one exact Harness step.
 */
public interface StepAttestor {
    /**
     * Commits the admitted step identity before provider dispatch.
     *
     * @param context exact step identity and admitted execution constraints
     * @return asynchronous durable attestation result
     */
    CompletionStage<StepAttestation> attestStep(StepAttestationContext context);
}
