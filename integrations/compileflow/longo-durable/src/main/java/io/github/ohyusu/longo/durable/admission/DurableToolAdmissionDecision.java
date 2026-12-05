package io.github.ohyusu.longo.durable.admission;

import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.validation.ApiValues;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Closed Durable Tool-policy decision.
 *
 * @param outcome dispatch, rejection, or Process-native approval Wait
 * @param reasonCode bounded machine-readable reason
 * @param explanation bounded operator-readable explanation
 * @param approvalPolicy policy identifier present exactly when approval is required
 * @param approvalDeadline optional absolute business deadline; otherwise approval lasts at most 24 hours
 */
public record DurableToolAdmissionDecision(Outcome outcome, String reasonCode, String explanation,
        Optional<String> approvalPolicy, Optional<Instant> approvalDeadline) {
    /**
     * Creates a decision without an explicit approval deadline, using the bounded default when required.
     *
     * @param outcome dispatch, rejection, or Process-native approval Wait
     * @param reasonCode bounded machine-readable admission reason
     * @param explanation bounded operator-readable explanation
     * @param approvalPolicy policy identity present exactly when approval is required
     */
    public DurableToolAdmissionDecision(Outcome outcome, String reasonCode, String explanation,
            Optional<String> approvalPolicy) {
        this(outcome, reasonCode, explanation, approvalPolicy, Optional.empty());
    }

    /**
     * Validates one closed bounded decision.
     *
     * @param outcome dispatch, rejection, or Process-native approval Wait
     * @param reasonCode bounded machine-readable reason
     * @param explanation bounded operator-readable explanation
     * @param approvalPolicy policy identifier present exactly when approval is required
     * @param approvalDeadline optional absolute business deadline
     */
    public DurableToolAdmissionDecision {
        outcome = Objects.requireNonNull(outcome, "outcome");
        reasonCode = ApiValues.requireText(reasonCode, "reasonCode", 128);
        explanation = ApiValues.requireText(explanation, "explanation", 2_048);
        approvalPolicy = Objects
            .requireNonNull(approvalPolicy, "approvalPolicy")
            .map(value -> ApiValues.requireText(value, "approvalPolicy", 256));
        if ((outcome == Outcome.REQUIRE_APPROVAL) != approvalPolicy.isPresent()) {
            throw new IllegalArgumentException("Exactly REQUIRE_APPROVAL decisions need approvalPolicy");
        }
        approvalDeadline = Objects.requireNonNull(approvalDeadline, "approvalDeadline");
        if (outcome != Outcome.REQUIRE_APPROVAL && approvalDeadline.isPresent()) {
            throw new IllegalArgumentException("Only REQUIRE_APPROVAL decisions may declare an approvalDeadline");
        }
    }

    /**
     * @return accepted dispatch decision
     */
    public static DurableToolAdmissionDecision accept() {
        return new DurableToolAdmissionDecision(Outcome.ACCEPT, "admission.accepted", "Admission accepted",
                Optional.empty());
    }

    /**
     * @param reasonCode stable rejection reason
     * @param explanation operator-readable explanation
     * @return rejected dispatch decision
     */
    public static DurableToolAdmissionDecision reject(String reasonCode, String explanation) {
        return new DurableToolAdmissionDecision(Outcome.REJECT, reasonCode, explanation, Optional.empty());
    }

    /**
     * @param reasonCode stable policy reason
     * @param explanation operator-readable explanation
     * @param approvalPolicy approval policy identifier
     * @return decision that enters the Process-native approval Wait
     */
    public static DurableToolAdmissionDecision requireApproval(String reasonCode, String explanation,
            String approvalPolicy) {
        return new DurableToolAdmissionDecision(Outcome.REQUIRE_APPROVAL, reasonCode, explanation,
                Optional.of(approvalPolicy));
    }

    /**
     * Requests approval until the earlier of this business deadline and the Run deadline.
     *
     * @param reasonCode stable policy reason
     * @param explanation operator-readable explanation
     * @param approvalPolicy approval policy identifier
     * @param approvalDeadline absolute business deadline, frozen when admission is observed
     * @return decision that enters the Process-native approval Wait
     */
    public static DurableToolAdmissionDecision requireApproval(String reasonCode, String explanation,
            String approvalPolicy, Instant approvalDeadline) {
        return new DurableToolAdmissionDecision(Outcome.REQUIRE_APPROVAL, reasonCode, explanation,
                Optional.of(approvalPolicy), Optional.of(Objects.requireNonNull(approvalDeadline, "approvalDeadline")));
    }

    /**
     * Converts the Local interpreter's closed synchronous decision.
     *
     * @param decision exact Local gate decision
     * @return equivalent Durable decision that never requests a Wait
     */
    public static DurableToolAdmissionDecision fromLocal(AdmissionDecision decision) {
        AdmissionDecision value = Objects.requireNonNull(decision, "decision");
        return value.outcome() == AdmissionDecision.Outcome.ACCEPT
                ? new DurableToolAdmissionDecision(Outcome.ACCEPT, value.reasonCode(), value.explanation(),
                        Optional.empty())
                : reject(value.reasonCode(), value.explanation());
    }

    /**
     * Closed Durable admission outcomes.
     */
    public enum Outcome {
        /**
         * Dispatch may proceed after the complete batch is admitted.
         */
        ACCEPT,
        /**
         * The complete batch must be rejected.
         */
        REJECT,
        /**
         * Suspend at the exact Process Wait before dispatch.
         */
        REQUIRE_APPROVAL
    }
}
