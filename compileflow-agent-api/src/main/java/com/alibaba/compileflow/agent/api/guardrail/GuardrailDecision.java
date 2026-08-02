package com.alibaba.compileflow.agent.api.guardrail;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

import java.util.Objects;

/** Immutable pass-or-block result from a runtime guardrail. */
public record GuardrailDecision(
        Outcome outcome,
        String reasonCode,
        String explanation) {

    public GuardrailDecision {
        outcome = Objects.requireNonNull(outcome, "outcome");
        reasonCode = AgentApiValues.requireText(
                reasonCode, "reasonCode", 128);
        explanation = AgentApiValues.requireText(
                explanation, "explanation", 2_048);
    }

    public static GuardrailDecision pass() {
        return new GuardrailDecision(
                Outcome.PASS, "guardrail.passed", "Guardrail passed");
    }

    public static GuardrailDecision block(
            String reasonCode, String explanation) {
        return new GuardrailDecision(
                Outcome.BLOCK, reasonCode, explanation);
    }

    public enum Outcome {
        PASS,
        BLOCK
    }
}
