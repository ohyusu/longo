package io.github.ohyusu.longo.harness.step;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import java.util.concurrent.CompletionStage;

/**
 * Single host gate over one fully materialized immutable Harness step. The
 * gate cannot rewrite the snapshot and is evaluated before model dispatch.
 */
public interface HarnessStepAdmissionGate {
    /**
     * {@return stable identity of the exact admission semantics}
     */
    public ContributionIdentity identity();

    /**
     * Admits or rejects the exact frozen Step without rewriting its snapshot.
     *
     * @param agent immutable Agent definition
     * @param snapshot exact frozen Step
     * @param context bounded causal facts for this Step
     * @return accept-or-reject decision for the exact frozen Step
     */
    public CompletionStage<AdmissionDecision> admit(Agent agent, HarnessStepSnapshot snapshot,
            HarnessStepContext context);
}
