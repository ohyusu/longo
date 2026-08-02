package com.alibaba.compileflow.agent.api.guardrail;

import com.alibaba.compileflow.agent.api.extension.RuntimeExtension;

import java.util.concurrent.CompletionStage;

/** Fail-fast check evaluated once on a run's explicit input before dispatch. */
public interface InputGuardrail extends RuntimeExtension {

    CompletionStage<GuardrailDecision> evaluate(
            InputGuardrailContext context);
}
