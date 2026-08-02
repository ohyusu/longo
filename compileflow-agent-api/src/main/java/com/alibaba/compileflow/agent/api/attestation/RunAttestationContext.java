package com.alibaba.compileflow.agent.api.attestation;

import com.alibaba.compileflow.agent.api.Agent;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.runtime.AgentRequest;

import java.time.Instant;
import java.util.Objects;
import java.util.Set;

/** Exact run inputs presented to a configured semantic attestor. */
public record RunAttestationContext(
        RunId runId,
        Agent agent,
        AgentRequest request,
        Set<String> grantedCapabilities,
        Instant createdAt) {

    public RunAttestationContext {
        runId = Objects.requireNonNull(runId, "runId");
        agent = Objects.requireNonNull(agent, "agent");
        request = Objects.requireNonNull(request, "request");
        grantedCapabilities = Set.copyOf(grantedCapabilities);
        createdAt = Objects.requireNonNull(createdAt, "createdAt");
    }
}
