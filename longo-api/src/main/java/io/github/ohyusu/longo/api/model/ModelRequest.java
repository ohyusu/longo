package io.github.ohyusu.longo.api.model;

import io.github.ohyusu.longo.api.validation.ApiValues;
import io.github.ohyusu.longo.api.message.AgentMessage;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Immutable provider request for one turn.
 *
 * @param messages non-empty ordered provider transcript
 * @param tools provider-visible tools with unique names
 * @param options bounded, JSON-compatible adapter options
 * @param outputSchema optional final structured-output contract
 */
public record ModelRequest(List<AgentMessage> messages, List<ModelTool> tools, Map<String, Object> options,
        Optional<JsonOutputSchema> outputSchema) {
    /**
     * Snapshots one provider request and rejects ambiguous duplicate tool names.
     *
     * @param messages non-empty ordered provider transcript
     * @param tools provider-visible tools with unique names
     * @param options bounded, JSON-compatible adapter options
     * @param outputSchema optional final structured-output contract
     */
    public ModelRequest {
        messages = ApiValues.immutableList(messages, "messages");
        tools = ApiValues.immutableList(tools, "tools");
        options = ApiValues.immutableOptions(options, "options");
        outputSchema = Objects.requireNonNull(outputSchema, "outputSchema");
        if (messages.isEmpty()) {
            throw new IllegalArgumentException("messages must not be empty");
        }
        Set<String> toolNames = new HashSet<>();
        for (ModelTool tool : tools) {
            if (!toolNames.add(tool.name())) {
                throw new IllegalArgumentException("Duplicate model tool name: " + tool.name());
            }
        }
    }

    /**
     * Creates a request without a structured-output contract.
     *
     * @param messages non-empty ordered provider transcript
     * @param tools provider-visible tools with unique names
     * @param options bounded, JSON-compatible adapter options
     */
    public ModelRequest(List<AgentMessage> messages, List<ModelTool> tools, Map<String, Object> options) {
        this(messages, tools, options, Optional.empty());
    }

    @Override
    public String toString() {
        return "ModelRequest[messages=" + messages.size() + ", tools=" + tools.size() + ", options=" + options.size()
                + ", outputSchema=" + outputSchema.isPresent() + ']';
    }
}
