package com.alibaba.compileflow.agent.api.attestation;

import java.util.concurrent.CompletionStage;

/** Required correctness barrier used by governed execution modes. */
public interface RuntimeAttestor {

    CompletionStage<RuntimeAttestation> attestRun(
            RunAttestationContext context);

    CompletionStage<RuntimeAttestation> attestTurn(
            TurnAttestationContext context);
}
