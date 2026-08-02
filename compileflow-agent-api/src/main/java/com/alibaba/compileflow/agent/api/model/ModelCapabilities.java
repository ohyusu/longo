package com.alibaba.compileflow.agent.api.model;

/** Provider capabilities used for fail-fast compatibility checks. */
public record ModelCapabilities(
        boolean toolCalling,
        boolean structuredOutput) {

    /** @return a text-only model capability set */
    public static ModelCapabilities minimal() {
        return new ModelCapabilities(false, false);
    }

    /** @return a model supporting tool calling but not structured output */
    public static ModelCapabilities toolCallingModel() {
        return new ModelCapabilities(true, false);
    }

    /** @return a model supporting structured output but not tool calling */
    public static ModelCapabilities structuredOutputModel() {
        return new ModelCapabilities(false, true);
    }
}
