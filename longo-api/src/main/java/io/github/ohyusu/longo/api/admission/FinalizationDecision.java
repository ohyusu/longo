package io.github.ohyusu.longo.api.admission;

import io.github.ohyusu.longo.api.validation.ApiValues;
import java.util.Objects;

/**
 * Closed, bounded decision at the one authoritative finalization boundary.
 *
 * @param outcome closed finalization outcome
 * @param reasonCode bounded machine-readable reason
 * @param explanation bounded rejection reason or continuation feedback
 */
public record FinalizationDecision(Outcome outcome, String reasonCode, String explanation) {
    /**
     * Validates the closed outcome and its bounded machine-readable and operator-readable explanation.
     *
     * @param outcome closed finalization outcome
     * @param reasonCode bounded machine-readable reason
     * @param explanation bounded rejection reason or continuation feedback
     */
    public FinalizationDecision {
        outcome = Objects.requireNonNull(outcome, "outcome");
        reasonCode = ApiValues.requireText(reasonCode, "reasonCode", 128);
        explanation = ApiValues.requireText(explanation, "explanation", 2_048);
    }

    /**
     * Creates the conventional decision to commit the final candidate.
     *
     * @return conventional accepted decision
     */
    public static FinalizationDecision accept() {
        return new FinalizationDecision(Outcome.ACCEPT, "finalization.accepted", "Final candidate accepted");
    }

    /**
     * Keeps the candidate provisional and supplies sourced feedback for another Provider step.
     *
     * @param reasonCode machine-readable continuation reason
     * @param feedback bounded sourced feedback for the next Provider step
     * @return continuation decision that does not commit a final result
     */
    public static FinalizationDecision continueWith(String reasonCode, String feedback) {
        return new FinalizationDecision(Outcome.CONTINUE, reasonCode, feedback);
    }

    /**
     * Rejects the final candidate with a terminal reason.
     *
     * @param reasonCode machine-readable rejection reason
     * @param explanation operator-readable rejection explanation
     * @return terminal rejection decision
     */
    public static FinalizationDecision reject(String reasonCode, String explanation) {
        return new FinalizationDecision(Outcome.REJECT, reasonCode, explanation);
    }

    @Override
    public String toString() {
        return "FinalizationDecision[outcome=" + outcome + ", reasonCode=" + reasonCode + ", explanationChars="
                + explanation.length() + ']';
    }

    /**
     * Closed authority outcomes; no result-rewrite outcome exists.
     */
    public enum Outcome {
        /**
         * Commit the candidate as the final result.
         */
        ACCEPT,
        /**
         * Preserve the candidate as provisional and run another step.
         */
        CONTINUE,
        /**
         * End the run without admitting the candidate.
         */
        REJECT
    }
}
