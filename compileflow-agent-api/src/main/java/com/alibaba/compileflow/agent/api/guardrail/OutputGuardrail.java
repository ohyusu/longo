package com.alibaba.compileflow.agent.api.guardrail;

import com.alibaba.compileflow.agent.api.extension.RuntimeExtension;

import java.util.concurrent.CompletionStage;

/** Tripwire evaluated on a candidate final answer before run completion. */
public interface OutputGuardrail extends RuntimeExtension {

    CompletionStage<GuardrailDecision> evaluate(
            OutputGuardrailContext context);
}
