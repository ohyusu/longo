package com.alibaba.compileflow.agent.api.guardrail;

import com.alibaba.compileflow.agent.api.identity.AgentId;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.internal.AgentApiValues;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.message.MessageRole;
import com.alibaba.compileflow.agent.api.model.ModelUsage;
import com.alibaba.compileflow.agent.api.runtime.CancellationToken;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Candidate answer and authoritative transcript visible to an output check. */
public record OutputGuardrailContext(
        RunId runId,
        AgentId agentId,
        String agentVersion,
        AgentMessage output,
        List<AgentMessage> transcript,
        ModelUsage usage,
        Map<String, String> requestMetadata,
        Instant deadline,
        CancellationToken cancellationToken) {

    public OutputGuardrailContext {
        runId = Objects.requireNonNull(runId, "runId");
        agentId = Objects.requireNonNull(agentId, "agentId");
        agentVersion = AgentApiValues.requireText(
                agentVersion, "agentVersion", 128);
        output = Objects.requireNonNull(output, "output");
        if (output.role() != MessageRole.ASSISTANT
                || !output.toolCalls().isEmpty()) {
            throw new IllegalArgumentException(
                    "output must be a final ASSISTANT message");
        }
        transcript = AgentApiValues.immutableList(
                transcript, "transcript");
        usage = Objects.requireNonNull(usage, "usage");
        requestMetadata = AgentApiValues.immutableMap(
                requestMetadata, "requestMetadata");
        deadline = Objects.requireNonNull(deadline, "deadline");
        cancellationToken = Objects.requireNonNull(
                cancellationToken, "cancellationToken");
    }
}
