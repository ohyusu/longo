package io.github.ohyusu.longo.api.model;

import java.util.Objects;

/**
 * Growth-safe provider capabilities used for fail-fast compatibility checks.
 */
public final class ModelCapabilities {
    private final boolean toolCalling;
    private final boolean structuredOutput;

    /**
     * Creates an exact provider capability set.
     *
     * @param toolCalling whether the model can request Tools
     * @param structuredOutput whether the model can produce schema-bound output
     */
    public ModelCapabilities(boolean toolCalling, boolean structuredOutput) {
        this.toolCalling = toolCalling;
        this.structuredOutput = structuredOutput;
    }

    /**
     * {@return whether the model can request Tools}
     */
    public boolean toolCalling() {
        return toolCalling;
    }

    /**
     * {@return whether the model can produce schema-bound output}
     */
    public boolean structuredOutput() {
        return structuredOutput;
    }

    /**
     * {@return a text-only model capability set}
     */
    public static ModelCapabilities minimal() {
        return new ModelCapabilities(false, false);
    }

    /**
     * {@return a model supporting tool calling but not structured output}
     */
    public static ModelCapabilities toolCallingModel() {
        return new ModelCapabilities(true, false);
    }

    /**
     * {@return a model supporting structured output but not tool calling}
     */
    public static ModelCapabilities structuredOutputModel() {
        return new ModelCapabilities(false, true);
    }

    /**
     * {@return a model supporting both tool calling and structured output}
     */
    public static ModelCapabilities toolCallingAndStructuredOutputModel() {
        return new ModelCapabilities(true, true);
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof ModelCapabilities that && toolCalling == that.toolCalling
                && structuredOutput == that.structuredOutput;
    }

    @Override
    public int hashCode() {
        return Objects.hash(toolCalling, structuredOutput);
    }

    @Override
    public String toString() {
        return "ModelCapabilities[toolCalling=" + toolCalling + ", structuredOutput=" + structuredOutput + ']';
    }
}
