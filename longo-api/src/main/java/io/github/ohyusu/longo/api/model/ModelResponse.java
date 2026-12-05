package io.github.ohyusu.longo.api.model;

import io.github.ohyusu.longo.api.validation.ApiValues;
import io.github.ohyusu.longo.api.message.AgentMessage;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Authoritative provider response accepted at the model boundary for one turn.
 * Bounded, namespaced metadata may retain optional reasoning summaries and
 * vendor extension fields; canonical JSON can be used as a metadata value when
 * a string scalar is insufficient. Such metadata remains adapter evidence and
 * never changes Runtime control semantics implicitly.
 *
 * @param message terminal assistant message, including authoritative tool calls
 * @param providerResponseId provider response ID when one was supplied
 * @param status closed provider-neutral terminal classification
 * @param finishReason bounded provider finish reason
 * @param usage provider usage evidence; unreported facts remain explicit
 * @param metadata bounded adapter evidence with no implicit control meaning
 */
public record ModelResponse(AgentMessage message, Optional<String> providerResponseId, ModelResponseStatus status,
        String finishReason, ModelUsage usage, Map<String, String> metadata) {
    /**
     * Validates and snapshots the authoritative terminal response.
     *
     * @param message terminal assistant message, including authoritative tool calls
     * @param providerResponseId provider response ID when one was supplied
     * @param status closed provider-neutral terminal classification
     * @param finishReason bounded provider finish reason
     * @param usage provider usage evidence; unreported facts remain explicit
     * @param metadata bounded adapter evidence with no implicit control meaning
     */
    public ModelResponse {
        message = Objects.requireNonNull(message, "message");
        providerResponseId = Objects.requireNonNull(providerResponseId, "providerResponseId");
        providerResponseId = providerResponseId.map(value -> ApiValues.requireText(value, "providerResponseId", 512));
        status = Objects.requireNonNull(status, "status");
        finishReason = ApiValues.requireText(finishReason, "finishReason", 128);
        usage = Objects.requireNonNull(usage, "usage");
        metadata = ApiValues.immutableStringMap(metadata, "metadata");
    }

    /**
     * Creates a simple response without inventing Provider usage evidence.
     * Adapters with real usage must use the canonical constructor.
     *
     * @param message terminal assistant message
     * @return a stopped response whose usage is explicitly unreported
     */
    public static ModelResponse completed(AgentMessage message) {
        return new ModelResponse(message, Optional.empty(), ModelResponseStatus.COMPLETE, "stop",
                ModelUsage.unreported(), Map.of());
    }

    @Override
    public String toString() {
        return "ModelResponse[messageId=" + message.id() + ", providerResponseId=" + providerResponseId.isPresent()
                + ", status=" + status + ", finishReasonChars=" + finishReason.length() + ", metadataEntries="
                + metadata.size() + ']';
    }
}
