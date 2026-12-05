package io.github.ohyusu.longo.governance.policy;

import io.github.ohyusu.longo.api.validation.ApiValues;
import java.util.Objects;
import java.util.Optional;

/**
 * Machine-processable policy decision with a stable reason code.
 */
public record PolicyDecision(PolicyOutcome outcome, String reasonCode, String explanation,
        Optional<String> approvalPolicy) {
    /**
     * Validates that approval metadata agrees with the policy outcome.
     *
     * @param outcome allow, deny, or require approval
     * @param reasonCode stable machine-readable reason
     * @param explanation bounded operator-facing explanation
     * @param approvalPolicy policy identifier present only when approval is required
     */
    public PolicyDecision {
        outcome = Objects.requireNonNull(outcome, "outcome");
        reasonCode = ApiValues.requireText(reasonCode, "reasonCode", 128);
        explanation = ApiValues.requireText(explanation, "explanation", 2_048);
        approvalPolicy = Objects.requireNonNull(approvalPolicy, "approvalPolicy");
        approvalPolicy = approvalPolicy.map(value -> ApiValues.requireText(value, "approvalPolicy", 256));
        if ((outcome == PolicyOutcome.REQUIRE_APPROVAL) != approvalPolicy.isPresent()) {
            throw new IllegalArgumentException("Exactly REQUIRE_APPROVAL decisions need approvalPolicy");
        }
    }

    /**
     * Creates an allow decision.
     *
     * @param code stable reason code
     * @param explanation operator-facing explanation
     * @return allow decision
     */
    public static PolicyDecision allow(String code, String explanation) {
        return new PolicyDecision(PolicyOutcome.ALLOW, code, explanation, Optional.empty());
    }

    /**
     * Creates a deny decision.
     *
     * @param code stable reason code
     * @param explanation operator-facing explanation
     * @return deny decision
     */
    public static PolicyDecision deny(String code, String explanation) {
        return new PolicyDecision(PolicyOutcome.DENY, code, explanation, Optional.empty());
    }

    /**
     * Creates a decision requiring exact-call approval.
     *
     * @param code stable reason code
     * @param explanation operator-facing explanation
     * @param policy approval policy identifier
     * @return approval-required decision
     */
    public static PolicyDecision requireApproval(String code, String explanation, String policy) {
        return new PolicyDecision(PolicyOutcome.REQUIRE_APPROVAL, code, explanation, Optional.of(policy));
    }
}
