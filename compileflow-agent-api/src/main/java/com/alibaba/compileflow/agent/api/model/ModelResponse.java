package com.alibaba.compileflow.agent.api.model;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;
import com.alibaba.compileflow.agent.api.message.AgentMessage;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Authoritative provider response accepted at the model boundary for one turn.
 * Bounded, namespaced metadata may retain optional reasoning summaries and
 * vendor extension fields; canonical JSON can be used as a metadata value when
 * a string scalar is insufficient. Such metadata remains adapter evidence and
 * never changes Runtime control semantics implicitly.
 */
public record ModelResponse(
        AgentMessage message,
        Optional<String> providerResponseId,
        String finishReason,
        ModelUsage usage,
        Map<String, String> metadata) {

    public ModelResponse {
        message = Objects.requireNonNull(message, "message");
        providerResponseId = Objects.requireNonNull(
                providerResponseId, "providerResponseId");
        providerResponseId = providerResponseId.map(value ->
                AgentApiValues.requireText(
                        value, "providerResponseId", 512));
        finishReason = AgentApiValues.requireText(
                finishReason, "finishReason", 128);
        usage = Objects.requireNonNull(usage, "usage");
        metadata = AgentApiValues.immutableStringMap(metadata, "metadata");
    }

    /**
     * Creates a simple response without inventing Provider usage evidence.
     * Adapters with real usage must use the canonical constructor.
     */
    public static ModelResponse completed(AgentMessage message) {
        return new ModelResponse(
                message,
                Optional.empty(),
                "stop",
                ModelUsage.unreported(),
                Map.of());
    }
}
