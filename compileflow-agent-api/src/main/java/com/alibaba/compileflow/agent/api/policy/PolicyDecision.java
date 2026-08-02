package com.alibaba.compileflow.agent.api.policy;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

import java.util.Objects;
import java.util.Optional;

/** Machine-processable policy decision with a stable reason code. */
public record PolicyDecision(
        PolicyOutcome outcome,
        String reasonCode,
        String explanation,
        Optional<String> approvalPolicy) {

    public PolicyDecision {
        outcome = Objects.requireNonNull(outcome, "outcome");
        reasonCode = AgentApiValues.requireText(
                reasonCode, "reasonCode", 128);
        explanation = AgentApiValues.requireText(
                explanation, "explanation", 2_048);
        approvalPolicy = Objects.requireNonNull(
                approvalPolicy, "approvalPolicy");
        approvalPolicy = approvalPolicy.map(value ->
                AgentApiValues.requireText(value, "approvalPolicy", 256));
        if ((outcome == PolicyOutcome.REQUIRE_APPROVAL)
                != approvalPolicy.isPresent()) {
            throw new IllegalArgumentException(
                    "Exactly REQUIRE_APPROVAL decisions need approvalPolicy");
        }
    }

    public static PolicyDecision allow(String code, String explanation) {
        return new PolicyDecision(
                PolicyOutcome.ALLOW, code, explanation, Optional.empty());
    }

    public static PolicyDecision deny(String code, String explanation) {
        return new PolicyDecision(
                PolicyOutcome.DENY, code, explanation, Optional.empty());
    }

    public static PolicyDecision requireApproval(
            String code, String explanation, String policy) {
        return new PolicyDecision(
                PolicyOutcome.REQUIRE_APPROVAL,
                code,
                explanation,
                Optional.of(policy));
    }
}
