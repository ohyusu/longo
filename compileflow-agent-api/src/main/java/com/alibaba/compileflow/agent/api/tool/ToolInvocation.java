package com.alibaba.compileflow.agent.api.tool;

import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.ToolCallId;
import com.alibaba.compileflow.agent.api.identity.TurnId;
import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

import java.util.Map;
import java.util.Objects;

/** Concrete invocation delivered to a bound tool handler. */
public record ToolInvocation(
        RunId runId,
        TurnId turnId,
        ToolCallId callId,
        String toolName,
        String argumentsJson,
        Map<String, String> context) {

    public ToolInvocation {
        runId = Objects.requireNonNull(runId, "runId");
        turnId = Objects.requireNonNull(turnId, "turnId");
        callId = Objects.requireNonNull(callId, "callId");
        toolName = AgentApiValues.requireText(toolName, "toolName", 128);
        argumentsJson = AgentApiValues.requireContent(
                argumentsJson, "argumentsJson", 1_048_576);
        context = AgentApiValues.immutableStringMap(context, "context");
    }
}
