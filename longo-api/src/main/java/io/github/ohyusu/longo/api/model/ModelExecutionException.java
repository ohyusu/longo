package io.github.ohyusu.longo.api.model;

import java.math.BigDecimal;
import io.github.ohyusu.longo.api.validation.ApiValues;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

/**
 * Explicit failure from a model adapter. UNKNOWN is a first-class outcome and
 * must not be silently converted into an ordinary retry because doing so can
 * duplicate cost and produce a different continuation.
 */
public final class ModelExecutionException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    /**
     * Certainty classification of the provider outcome.
     */
    private final ModelFailureKind kind;
    /**
     * Stable adapter-defined diagnostic code.
     */
    private final String errorCode;
    /**
     * Provider identity available before the failure, when observed.
     */
    private final String providerResponseId;
    /**
     * Optional server-provided minimum wait before a retry. This is a hint,
     * never retry authorization or outcome-unknown failures.
     */
    private final Duration retryAfter;
    // Scalar fields preserve standard Throwable serialization without requiring
    // the independent ModelUsage value type to implement Java serialization.
    /**
     * Known input-token count retained for serialization; completeness is tracked separately.
     */
    private final long usageInputTokens;
    /**
     * Known output-token count retained for serialization; completeness is tracked separately.
     */
    private final long usageOutputTokens;
    /**
     * Known cost retained in the adapter's host-normalized billing unit.
     */
    private final BigDecimal usageCost;
    /**
     * Whether the serialized input-token count is a complete reported value.
     */
    private final boolean usageInputTokensReported;
    /**
     * Whether the serialized output-token count is a complete reported value.
     */
    private final boolean usageOutputTokensReported;
    /**
     * Whether the serialized cost is complete and Provider-reported.
     */
    private final boolean usageCostReported;

    /**
     * Creates a model failure without a cause or provider response identity.
     *
     * @param kind known failure or unknown outcome
     * @param errorCode stable adapter error code
     * @param message bounded diagnostic message
     */
    public ModelExecutionException(ModelFailureKind kind, String errorCode, String message) {
        this(kind, errorCode, message, null, Optional.empty());
    }

    /**
     * Creates a model failure with all available provider evidence.
     *
     * @param kind known failure or unknown outcome
     * @param errorCode stable adapter error code
     * @param message bounded diagnostic message
     * @param cause underlying SDK or transport failure, if available
     * @param providerResponseId response identity when one was observed
     */
    public ModelExecutionException(ModelFailureKind kind, String errorCode, String message, Throwable cause,
            Optional<String> providerResponseId) {
        this(kind, errorCode, message, cause, providerResponseId, Optional.empty());
    }

    /**
     * Creates a model failure with an optional transport retry hint.
     *
     * @param kind known failure or unknown Provider outcome
     * @param errorCode stable adapter error code
     * @param message bounded diagnostic message
     * @param cause underlying SDK or transport failure, or null when unavailable
     * @param providerResponseId response identity when one was observed
     * @param retryAfter optional non-negative server retry delay hint, not retry authorization
     */
    public ModelExecutionException(ModelFailureKind kind, String errorCode, String message, Throwable cause,
            Optional<String> providerResponseId, Optional<Duration> retryAfter) {
        this(kind, errorCode, message, cause, providerResponseId, retryAfter, ModelUsage.unreported());
    }

    /**
     * Creates a failure with independently observed usage; absent fields remain unreported.
     *
     * @param kind known failure or unknown Provider outcome
     * @param errorCode stable adapter error code
     * @param message bounded diagnostic message
     * @param cause underlying SDK or transport failure, or null when unavailable
     * @param providerResponseId response identity when one was observed
     * @param retryAfter optional non-negative server retry delay hint, not retry authorization
     * @param usage independently observed usage with its reported flags preserved
     */
    public ModelExecutionException(ModelFailureKind kind, String errorCode, String message, Throwable cause,
            Optional<String> providerResponseId, Optional<Duration> retryAfter, ModelUsage usage) {
        super(ApiValues.requireText(message, "message", 2_048), cause);
        this.kind = Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(usage, "usage");
        usageInputTokens = usage.inputTokens();
        usageOutputTokens = usage.outputTokens();
        usageCost = usage.cost();
        usageInputTokensReported = usage.inputTokensReported();
        usageOutputTokensReported = usage.outputTokensReported();
        usageCostReported = usage.costReported();
        this.errorCode = ApiValues.requireText(errorCode, "errorCode", 128);
        Objects.requireNonNull(providerResponseId, "providerResponseId");
        this.providerResponseId = providerResponseId
            .map(value -> ApiValues.requireText(value, "providerResponseId", 512))
            .orElse(null);
        this.retryAfter = Objects
            .requireNonNull(retryAfter, "retryAfter")
            .map(value -> {
                if (value.isNegative()) {
                    throw new IllegalArgumentException("retryAfter must be non-negative");
                }
                return value;
            })
            .orElse(null);
    }

    /**
     * Returns whether the provider outcome is a known failure or unknown.
     *
     * @return failure kind
     */
    public ModelFailureKind kind() {
        return kind;
    }

    /**
     * Returns the stable machine-readable adapter code.
     *
     * @return error code
     */
    public String errorCode() {
        return errorCode;
    }

    /**
     * Returns the Provider response identity when it was observed.
     *
     * @return optional Provider response identity
     */
    public Optional<String> providerResponseId() {
        return Optional.ofNullable(providerResponseId);
    }

    /**
     * Returns the adapter-parsed server minimum wait, when one was observed.
     *
     * @return optional non-negative retry delay hint; it does not authorize a retry
     */
    public Optional<Duration> retryAfter() {
        return Optional.ofNullable(retryAfter);
    }

    /**
     * {@return Provider-reported usage, independently of whether generation succeeded}
     */
    public ModelUsage usage() {
        return new ModelUsage(usageInputTokens, usageOutputTokens, usageCost, usageInputTokensReported,
                usageOutputTokensReported, usageCostReported);
    }
}
