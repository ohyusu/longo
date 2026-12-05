package io.github.ohyusu.longo.api.admission;

import java.util.concurrent.CompletionStage;

/**
 * Single host boundary that accepts, continues from, or rejects an already
 * validated model-produced final assistant candidate. A gate cannot rewrite the candidate.
 *
 * <p>The decision controls that candidate's authoritative final-result and transcript admission.
 * Provider progress is provisional and may already be visible even if this gate
 * later rejects the candidate. This boundary is not a pre-display confidentiality
 * check; a Host requiring one must withhold provisional observations at its own
 * presentation boundary.</p>
 */
@FunctionalInterface
public interface FinalizationGate {
    /**
     * Decides whether to accept, continue from or reject the exact model-produced final candidate.
     *
     * @param context exact candidate and causal facts at finalization
     * @return asynchronous closed finalization decision
     */
    CompletionStage<FinalizationDecision> decide(FinalizationContext context);
}
