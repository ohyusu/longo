package com.alibaba.compileflow.agent.api.policy;

import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.TurnId;
import com.alibaba.compileflow.agent.api.identity.AgentId;
import com.alibaba.compileflow.agent.api.internal.AgentApiValues;
import com.alibaba.compileflow.agent.api.tool.ToolCall;
import com.alibaba.compileflow.agent.api.tool.ToolSpec;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Complete non-secret context for policy evaluation of a tool proposal. */
public record ToolPolicyContext(
        AgentId agentId,
        String agentVersion,
        RunId runId,
        TurnId turnId,
        ToolCall call,
        ToolSpec tool,
        Set<String> grantedCapabilities,
        Map<String, String> requestMetadata) {

    public ToolPolicyContext {
        agentId = Objects.requireNonNull(agentId, "agentId");
        agentVersion = AgentApiValues.requireText(
                agentVersion, "agentVersion", 128);
        runId = Objects.requireNonNull(runId, "runId");
        turnId = Objects.requireNonNull(turnId, "turnId");
        call = Objects.requireNonNull(call, "call");
        tool = Objects.requireNonNull(tool, "tool");
        grantedCapabilities = AgentApiValues.immutableSet(
                grantedCapabilities, "grantedCapabilities");
        requestMetadata = AgentApiValues.immutableMap(
                requestMetadata, "requestMetadata");
    }
}
