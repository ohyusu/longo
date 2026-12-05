package io.github.ohyusu.longo.api.admission;

import io.github.ohyusu.longo.api.validation.ApiValues;
import java.util.Objects;

/**
 * Immutable value shared by the typed Step, Tool and final admission gates.
 *
 * @param outcome closed decision outcome
 * @param reasonCode bounded machine-readable reason owned by the calling domain
 * @param explanation bounded operator-readable explanation
 */
public record AdmissionDecision(Outcome outcome, String reasonCode, String explanation) {
    /**
     * Validates one bounded machine- and operator-readable decision.
     *
     * @param outcome closed decision outcome
     * @param reasonCode bounded machine-readable reason owned by the calling domain
     * @param explanation bounded operator-readable explanation
     */
    public AdmissionDecision {
        outcome = Objects.requireNonNull(outcome, "outcome");
        reasonCode = ApiValues.requireText(reasonCode, "reasonCode", 128);
        explanation = ApiValues.requireText(explanation, "explanation", 2_048);
    }

    /**
     * {@return conventional accepted decision}
     */
    public static AdmissionDecision accept() {
        return accept("admission.accepted", "Admission accepted");
    }

    /**
     * Returns accepted decision with owning-domain diagnostics.
     *
     * @param reasonCode bounded machine-readable reason owned by the calling domain
     * @param explanation bounded operator-readable explanation
     * @return accepted decision with owning-domain diagnostics
     */
    public static AdmissionDecision accept(String reasonCode, String explanation) {
        return new AdmissionDecision(Outcome.ACCEPT, reasonCode, explanation);
    }

    /**
     * Returns rejected decision with owning-domain diagnostics.
     *
     * @param reasonCode bounded machine-readable reason owned by the calling domain
     * @param explanation bounded operator-readable explanation
     * @return rejected decision with owning-domain diagnostics
     */
    public static AdmissionDecision reject(String reasonCode, String explanation) {
        return new AdmissionDecision(Outcome.REJECT, reasonCode, explanation);
    }

    @Override
    public String toString() {
        return "AdmissionDecision[outcome=" + outcome + ", reasonCode=" + reasonCode + ", explanationChars="
                + explanation.length() + ']';
    }

    /**
     * Closed admission outcome; gate authority remains in the typed interface.
     */
    public enum Outcome {
        /**
         * The owning boundary may continue.
         */
        ACCEPT,
        /**
         * The owning boundary must stop.
         */
        REJECT
    }
}
