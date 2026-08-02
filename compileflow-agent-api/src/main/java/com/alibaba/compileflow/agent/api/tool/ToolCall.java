package com.alibaba.compileflow.agent.api.tool;

import com.alibaba.compileflow.agent.api.identity.ToolCallId;
import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

import java.util.Map;
import java.util.Objects;

/** A provider-proposed tool invocation. Arguments are preserved as JSON. */
public record ToolCall(
        ToolCallId id,
        String toolName,
        String argumentsJson,
        Map<String, String> metadata) {

    public ToolCall {
        id = Objects.requireNonNull(id, "id");
        toolName = AgentApiValues.requireText(toolName, "toolName", 128);
        argumentsJson = AgentApiValues.requireContent(
                argumentsJson, "argumentsJson", 1_048_576);
        metadata = AgentApiValues.immutableStringMap(metadata, "metadata");
    }

    public ToolCall(
            ToolCallId id, String toolName, String argumentsJson) {
        this(id, toolName, argumentsJson, Map.of());
    }
}
