package com.alibaba.compileflow.agent.api.guardrail;

import com.alibaba.compileflow.agent.api.identity.AgentId;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.internal.AgentApiValues;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.runtime.CancellationToken;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Bounded, provider-neutral facts visible to an input guardrail. */
public record InputGuardrailContext(
        RunId runId,
        AgentId agentId,
        String agentVersion,
        List<AgentMessage> input,
        Map<String, String> requestMetadata,
        Instant deadline,
        CancellationToken cancellationToken) {

    public InputGuardrailContext {
        runId = Objects.requireNonNull(runId, "runId");
        agentId = Objects.requireNonNull(agentId, "agentId");
        agentVersion = AgentApiValues.requireText(
                agentVersion, "agentVersion", 128);
        input = AgentApiValues.immutableList(input, "input");
        if (input.isEmpty()) {
            throw new IllegalArgumentException("input must not be empty");
        }
        requestMetadata = AgentApiValues.immutableMap(
                requestMetadata, "requestMetadata");
        deadline = Objects.requireNonNull(deadline, "deadline");
        cancellationToken = Objects.requireNonNull(
                cancellationToken, "cancellationToken");
    }
}
