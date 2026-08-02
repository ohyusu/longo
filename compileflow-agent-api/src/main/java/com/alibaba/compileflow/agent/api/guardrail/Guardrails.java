package com.alibaba.compileflow.agent.api.guardrail;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

/** Small local-mode factories; governed deployments bind explicit extensions. */
public final class Guardrails {

    private static final String LOCAL_VERSION = "local";

    private Guardrails() {
    }

    public static InputGuardrail input(
            String id,
            Function<InputGuardrailContext, GuardrailDecision> check) {
        Objects.requireNonNull(check, "check");
        return inputAsync(id, context ->
                CompletableFuture.completedFuture(check.apply(context)));
    }

    public static InputGuardrail inputAsync(
            String id,
            Function<InputGuardrailContext,
                    ? extends CompletionStage<GuardrailDecision>> check) {
        String validatedId = AgentApiValues.requireText(id, "id", 256);
        Objects.requireNonNull(check, "check");
        return new InputGuardrail() {
            @Override
            public String id() {
                return validatedId;
            }

            @Override
            public String version() {
                return LOCAL_VERSION;
            }

            @Override
            public CompletionStage<GuardrailDecision> evaluate(
                    InputGuardrailContext context) {
                return check.apply(context);
            }
        };
    }

    public static OutputGuardrail output(
            String id,
            Function<OutputGuardrailContext, GuardrailDecision> check) {
        Objects.requireNonNull(check, "check");
        return outputAsync(id, context ->
                CompletableFuture.completedFuture(check.apply(context)));
    }

    public static OutputGuardrail outputAsync(
            String id,
            Function<OutputGuardrailContext,
                    ? extends CompletionStage<GuardrailDecision>> check) {
        String validatedId = AgentApiValues.requireText(id, "id", 256);
        Objects.requireNonNull(check, "check");
        return new OutputGuardrail() {
            @Override
            public String id() {
                return validatedId;
            }

            @Override
            public String version() {
                return LOCAL_VERSION;
            }

            @Override
            public CompletionStage<GuardrailDecision> evaluate(
                    OutputGuardrailContext context) {
                return check.apply(context);
            }
        };
    }
}
