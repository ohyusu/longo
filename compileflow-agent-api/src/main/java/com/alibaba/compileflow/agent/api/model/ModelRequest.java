package com.alibaba.compileflow.agent.api.model;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;
import com.alibaba.compileflow.agent.api.message.AgentMessage;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Immutable provider request for one turn. */
public record ModelRequest(
        List<AgentMessage> messages,
        List<ModelTool> tools,
        Map<String, Object> options,
        Optional<JsonOutputSchema> outputSchema) {

    public ModelRequest {
        messages = AgentApiValues.immutableList(messages, "messages");
        tools = AgentApiValues.immutableList(tools, "tools");
        options = AgentApiValues.immutableOptions(options, "options");
        outputSchema = Objects.requireNonNull(outputSchema, "outputSchema");
        if (messages.isEmpty()) {
            throw new IllegalArgumentException("messages must not be empty");
        }
        Set<String> toolNames = new HashSet<>();
        for (ModelTool tool : tools) {
            if (!toolNames.add(tool.name())) {
                throw new IllegalArgumentException(
                        "Duplicate model tool name: " + tool.name());
            }
        }
    }

    public ModelRequest(
            List<AgentMessage> messages,
            List<ModelTool> tools,
            Map<String, Object> options) {
        this(messages, tools, options, Optional.empty());
    }

}
