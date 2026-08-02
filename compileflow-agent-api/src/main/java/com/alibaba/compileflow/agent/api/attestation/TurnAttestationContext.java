package com.alibaba.compileflow.agent.api.attestation;

import com.alibaba.compileflow.agent.api.Agent;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.TurnId;
import com.alibaba.compileflow.agent.api.internal.AgentApiValues;
import com.alibaba.compileflow.agent.api.model.ModelRequest;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Effective model request after context loading and transformation. */
public record TurnAttestationContext(
        RunId runId,
        TurnId turnId,
        Agent agent,
        ModelRequest modelRequest,
        Optional<String> runAttestationDigest,
        List<String> contextComponents,
        Instant createdAt) {

    public TurnAttestationContext {
        runId = Objects.requireNonNull(runId, "runId");
        turnId = Objects.requireNonNull(turnId, "turnId");
        agent = Objects.requireNonNull(agent, "agent");
        modelRequest = Objects.requireNonNull(modelRequest, "modelRequest");
        runAttestationDigest = Objects.requireNonNull(
                runAttestationDigest, "runAttestationDigest");
        runAttestationDigest.ifPresent(digest -> {
            if (!digest.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException(
                        "runAttestationDigest must be lowercase SHA-256");
            }
        });
        contextComponents = AgentApiValues.immutableList(
                contextComponents, "contextComponents");
        createdAt = Objects.requireNonNull(createdAt, "createdAt");
    }
}
