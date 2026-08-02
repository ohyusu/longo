package com.alibaba.compileflow.agent.api.attestation;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

import java.util.Map;

/** Immutable semantic digest committed before an external model boundary. */
public record RuntimeAttestation(
        String kind,
        String digest,
        Map<String, String> metadata) {

    public RuntimeAttestation {
        kind = AgentApiValues.requireText(kind, "kind", 128);
        if (digest == null || !digest.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException(
                    "digest must be lowercase SHA-256");
        }
        metadata = AgentApiValues.immutableStringMap(
                metadata, "metadata", 64, 240, 8_192, 48_000);
    }
}
