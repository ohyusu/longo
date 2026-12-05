package io.github.ohyusu.longo.websearch;

import io.github.ohyusu.longo.api.validation.ApiValues;
import java.util.Objects;
import java.util.Optional;

/**
 * Typed failure reported by a web search or page-fetch adapter.
 */
public final class WebSearchException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    /**
     * Certainty classification of the external attempt.
     */
    private final WebSearchFailureKind kind;
    /**
     * Stable adapter-owned diagnostic code.
     */
    private final String errorCode;
    /**
     * Provider request identity when observed before failure.
     */
    private final String providerRequestId;

    /**
     * Creates a failure without provider request evidence.
     *
     * @param kind known failure or unknown external outcome
     * @param errorCode stable adapter-defined error code
     * @param message bounded non-secret diagnostic
     */
    public WebSearchException(WebSearchFailureKind kind, String errorCode, String message) {
        this(kind, errorCode, message, null, Optional.empty());
    }

    /**
     * Creates a fully evidenced adapter failure.
     *
     * @param kind known failure or unknown external outcome
     * @param errorCode stable adapter-defined error code
     * @param message bounded non-secret diagnostic
     * @param cause underlying failure when available
     * @param providerRequestId optional provider request identity
     */
    public WebSearchException(WebSearchFailureKind kind, String errorCode, String message, Throwable cause,
            Optional<String> providerRequestId) {
        super(ApiValues.requireText(message, "message", 2_048), cause);
        this.kind = Objects.requireNonNull(kind, "kind");
        this.errorCode = ApiValues.requireText(errorCode, "errorCode", 128);
        this.providerRequestId = Objects
            .requireNonNull(providerRequestId, "providerRequestId")
            .map(value -> ApiValues.requireText(value, "providerRequestId", 512))
            .orElse(null);
    }

    /**
     * @return outcome knowledge classification
     */
    public WebSearchFailureKind kind() {
        return kind;
    }

    /**
     * @return stable adapter error code
     */
    public String errorCode() {
        return errorCode;
    }

    /**
     * @return provider request identity when observed
     */
    public Optional<String> providerRequestId() {
        return Optional.ofNullable(providerRequestId);
    }
}
