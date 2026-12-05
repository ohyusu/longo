package io.github.ohyusu.longo.protocol.decode;

import java.util.Objects;

/**
 * Fixed, input-free failure while reading an error statement.
 *
 * <p>This unstable first-party diagnostic is never an authoritative rejection.
 * No input body, parser location, message or original cause is retained.</p>
 * @hidden
 */
public final class ErrorReadException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;
    /**
     * Input-free category retained for this failed error-envelope read.
     *
     * @serial Fixed category only; no input content, location or original cause is retained.
     */
    private final Reason reason;

    ErrorReadException(Reason reason) {
        super(message(Objects.requireNonNull(reason, "reason")), null);
        this.reason = reason;
    }

    /**
     * Returns the fixed category of the failed error-envelope read.
     *
     * @return input-free error-envelope failure category
     */
    public Reason reason() {
        return reason;
    }

    @Override
    public String toString() {
        return "ErrorReadException[" + reason + ']';
    }

    private static String message(Reason reason) {
        return switch (reason) {
            case BYTE_LIMIT -> "Error envelope exceeds the byte limit";
            case INVALID_ENVELOPE -> "Error envelope has invalid syntax or structure";
            case UNSUPPORTED_API_VERSION -> "Error envelope API version is unsupported";
            case UNSUPPORTED_REQUIRED_SEMANTICS -> "Error envelope contains unsupported required semantics";
            case INCONSISTENT_ERROR -> "Error statement does not match the selected code contract";
        };
    }

    /**
     * Unstable diagnostics with no admission or recovery consequence.
     * @hidden
     */
    public enum Reason {
        /**
         * The explicit original-body byte limit was exceeded.
         */
        BYTE_LIMIT,
        /**
         * Strict syntax, closed shape or scalar-domain validation failed.
         */
        INVALID_ENVELOPE,
        /**
         * The envelope names an unsupported API version.
         */
        UNSUPPORTED_API_VERSION,
        /**
         * A phase, knowledge or action kind has no interpretation in this reader.
         */
        UNSUPPORTED_REQUIRED_SEMANTICS,
        /**
         * A known code contradicts its permitted phase, knowledge or action set.
         */
        INCONSISTENT_ERROR
    }
}
