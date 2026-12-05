package io.github.ohyusu.longo.api.tool;

import io.github.ohyusu.longo.api.validation.ApiValues;
import java.util.Objects;

/**
 * Explicit exceptional outcome from a tool binding. Ordinary business
 * failures should be returned as {@link ToolResult}; UNKNOWN means the
 * external outcome cannot be proven and must never be converted into an
 * ordinary failure or retry.
 */
public final class ToolExecutionException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    /**
     * Authoritative knowledge about the external tool outcome.
     */
    private final ToolFailureKind kind;
    /**
     * Stable tool-binding diagnostic code.
     */
    private final String errorCode;

    /**
     * Creates a tool failure without an underlying cause.
     *
     * @param kind known failure or unknown outcome
     * @param errorCode stable tool error code
     * @param message bounded diagnostic message
     */
    public ToolExecutionException(ToolFailureKind kind, String errorCode, String message) {
        this(kind, errorCode, message, null);
    }

    /**
     * Creates a tool failure with its underlying cause.
     *
     * @param kind known failure or unknown outcome
     * @param errorCode stable tool error code
     * @param message bounded diagnostic message
     * @param cause underlying host or transport failure, if available
     */
    public ToolExecutionException(ToolFailureKind kind, String errorCode, String message, Throwable cause) {
        super(ApiValues.requireText(message, "message", 2_048), cause);
        this.kind = Objects.requireNonNull(kind, "kind");
        this.errorCode = ApiValues.requireText(errorCode, "errorCode", 128);
    }

    /**
     * Returns the outcome classification.
     *
     * @return failure kind
     */
    public ToolFailureKind kind() {
        return kind;
    }

    /**
     * Returns the stable machine-readable tool code.
     *
     * @return error code
     */
    public String errorCode() {
        return errorCode;
    }
}
