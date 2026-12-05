package io.github.ohyusu.longo.producthost.provider;

import java.net.URI;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

/**
 * Minimal immutable configuration exposed to optional Product Provider packs.
 *
 * <p>The carrier deliberately excludes workspace, session, container, and
 * model-profile state owned by Product Host.</p>
 *
 * @param model provider model identity
 * @param apiKey provider credential
 * @param baseUrl optional provider endpoint override
 * @param modelTimeout provider request timeout
 * @param maxOutputTokens maximum requested output tokens
 */
public record ProductProviderConfiguration(String model, String apiKey, Optional<URI> baseUrl, Duration modelTimeout,
        int maxOutputTokens) {
    /**
     * Creates a validated Provider boundary configuration.
     */
    public ProductProviderConfiguration {
        model = requireText(model, "model");
        apiKey = requireText(apiKey, "apiKey");
        baseUrl = Objects.requireNonNull(baseUrl, "baseUrl");
        modelTimeout = Objects.requireNonNull(modelTimeout, "modelTimeout");
        if (modelTimeout.isZero() || modelTimeout.isNegative()) {
            throw new IllegalArgumentException("modelTimeout must be positive");
        }
        if (maxOutputTokens <= 0) {
            throw new IllegalArgumentException("maxOutputTokens must be positive");
        }
    }

    @Override
    public String toString() {
        return "ProductProviderConfiguration[model=" + model + ", apiKey=[REDACTED], baseUrl=" + baseUrl
                + ", modelTimeout=" + modelTimeout + ", maxOutputTokens=" + maxOutputTokens + "]";
    }

    private static String requireText(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }
}
