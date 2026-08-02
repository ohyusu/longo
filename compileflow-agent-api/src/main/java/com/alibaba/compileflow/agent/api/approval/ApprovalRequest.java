package com.alibaba.compileflow.agent.api.approval;

import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.TurnId;
import com.alibaba.compileflow.agent.api.internal.AgentApiValues;
import com.alibaba.compileflow.agent.api.tool.ToolCall;
import com.alibaba.compileflow.agent.api.tool.ToolSpec;

import java.time.Instant;
import java.util.Objects;

/** Concrete, parameter-bound request for human or external approval. */
public record ApprovalRequest(
        String approvalId,
        RunId runId,
        TurnId turnId,
        ToolCall call,
        ToolSpec tool,
        String policy,
        Instant expiresAt) {

    public ApprovalRequest {
        approvalId = AgentApiValues.requireText(
                approvalId, "approvalId", 160);
        runId = Objects.requireNonNull(runId, "runId");
        turnId = Objects.requireNonNull(turnId, "turnId");
        call = Objects.requireNonNull(call, "call");
        tool = Objects.requireNonNull(tool, "tool");
        policy = AgentApiValues.requireText(policy, "policy", 256);
        expiresAt = Objects.requireNonNull(expiresAt, "expiresAt");
    }
}
