package io.github.ohyusu.longo.durable.admission;

import io.github.ohyusu.longo.api.validation.ApiValues;
import java.util.Map;
import java.util.Objects;

/**
 * Authenticated Host decision used to complete the active Tool-approval Wait.
 * A Host expiry is a business decision and may complete a Wait before its native deadline.
 * Native timeout also produces an expired decision, independently of Host completion.
 *
 * @param outcome approval, rejection, or expiry
 * @param actor bounded authenticated actor identity
 * @param reason bounded audit reason
 */
public record DurableToolApprovalDecision(Outcome outcome, String actor, String reason) {
    /**
     * Process variable receiving the decision outcome.
     */
    public static final String OUTCOME_VARIABLE = "toolApprovalOutcome";
    /**
     * Process variable receiving the authenticated actor identity.
     */
    public static final String ACTOR_VARIABLE = "toolApprovalActor";
    /**
     * Process variable receiving the decision reason.
     */
    public static final String REASON_VARIABLE = "toolApprovalReason";

    /**
     * Validates one bounded decision.
     *
     * @param outcome approval, rejection, or expiry
     * @param actor authenticated actor identity
     * @param reason audit reason
     */
    public DurableToolApprovalDecision {
        outcome = Objects.requireNonNull(outcome, "outcome");
        actor = ApiValues.requireText(actor, "actor", 256);
        reason = ApiValues.requireText(reason, "reason", 2_048);
    }

    /**
     * @param actor authenticated approving actor
     * @param reason approval reason
     * @return approved decision
     */
    public static DurableToolApprovalDecision approve(String actor, String reason) {
        return new DurableToolApprovalDecision(Outcome.APPROVED, actor, reason);
    }

    /**
     * @param actor authenticated rejecting actor
     * @param reason rejection reason
     * @return rejected decision
     */
    public static DurableToolApprovalDecision reject(String actor, String reason) {
        return new DurableToolApprovalDecision(Outcome.REJECTED, actor, reason);
    }

    /**
     * @param actor authenticated expiry authority
     * @param reason expiry reason
     * @return expired decision
     */
    public static DurableToolApprovalDecision expire(String actor, String reason) {
        return new DurableToolApprovalDecision(Outcome.EXPIRED, actor, reason);
    }

    /**
     * Returns the complete typed payload declared by the approval Wait's output mappings.
     *
     * @return immutable Process completion variables
     */
    public Map<String, Object> processVariables() {
        return Map.of(OUTCOME_VARIABLE, outcome.name(), ACTOR_VARIABLE, actor, REASON_VARIABLE, reason);
    }

    /**
     * Closed approval outcomes.
     */
    public enum Outcome {
        /**
         * Dispatch was approved.
         */
        APPROVED,
        /**
         * Dispatch was rejected.
         */
        REJECTED,
        /**
         * The approval opportunity expired.
         */
        EXPIRED
    }
}
