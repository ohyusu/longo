package io.github.ohyusu.longo.api.message;

import io.github.ohyusu.longo.api.validation.ApiValues;
import java.util.Objects;
import java.util.Optional;

/**
 * Opaque, provider-issued continuation state required to replay one assistant
 * turn without exposing private protocol data as visible message text.
 *
 * <p>The Runtime persists and returns this value losslessly but never interprets,
 * renders or emits its payload. Only the matching Provider adapter may consume
 * it. Applications that export Sessions must treat the payload as sensitive.
 *
 * @param providerId stable Provider identity
 * @param modelId optional exact model identity
 * @param protocol continuation protocol/version identity
 * @param payload opaque Provider-private payload
 */
public record ProviderContinuation(String providerId, Optional<String> modelId, String protocol, String payload) {
    /**
     * Maximum private continuation payload retained for one message.
     */
    public static final int MAX_PAYLOAD_CHARACTERS = 4_194_304;

    /**
     * Validates and freezes one opaque continuation envelope.
     *
     * @param providerId stable Provider identity
     * @param modelId optional exact model identity
     * @param protocol continuation protocol/version identity
     * @param payload opaque Provider-private payload
     */
    public ProviderContinuation {
        providerId = ApiValues.requireText(providerId, "providerId", 64);
        modelId = Objects
            .requireNonNull(modelId, "modelId")
            .map(value -> ApiValues.requireText(value, "modelId", 256));
        protocol = ApiValues.requireText(protocol, "protocol", 128);
        payload = ApiValues.requireContent(payload, "payload", MAX_PAYLOAD_CHARACTERS);
    }

    /**
     * Redacts the opaque payload so diagnostics cannot accidentally print
     * Provider-private state.
     */
    @Override
    public String toString() {
        return "ProviderContinuation[providerId=" + providerId + ", modelId=" + modelId + ", protocol=" + protocol
                + ", payload=<redacted:" + payload.length() + " characters>]";
    }
}
