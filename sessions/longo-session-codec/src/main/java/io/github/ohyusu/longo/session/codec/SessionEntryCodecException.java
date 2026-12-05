package io.github.ohyusu.longo.session.codec;

/**
 * A fixed, content-free failure from the first-party retained entry codec.
 *
 * <p>No input, parser location, original cause or suppressed exception is retained.</p>
 *
 * @hidden
 */
public final class SessionEntryCodecException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    /**
     * Fixed failure category retained in the serialized exception.
     */
    private final Reason reason;

    SessionEntryCodecException(Reason reason) {
        super(message(reason), null, false, true);
        this.reason = reason;
    }

    /**
     * Returns the machine-readable failure category.
     *
     * @return fixed failure reason
     */
    public Reason reason() {
        return reason;
    }

    private static String message(Reason reason) {
        return switch (reason) {
            case INVALID_CONFIGURATION -> "Invalid session codec configuration";
            case ENTRY_TOO_LARGE -> "Session entry exceeds its byte limit";
            case UNSUPPORTED_SCHEMA -> "Unsupported retained session schema";
            case INVALID_RETAINED_ENTRY -> "Invalid retained session entry";
            case SESSION_MISMATCH -> "Retained session identity does not match";
            case CONTENT_REPRESENTATION_UNAVAILABLE -> "Retained content representation is unavailable";
            case ENCODING_FAILURE -> "Session entry encoding failed";
        };
    }

    /**
     * Closed failure categories for this first-party codec.
     *
     * @hidden
     */
    public enum Reason {
        /**
         * A required argument or byte-cap configuration is invalid.
         */
        INVALID_CONFIGURATION,
        /**
         * Complete entry bytes exceed the explicit limit.
         */
        ENTRY_TOO_LARGE,
        /**
         * The retained schema is not supported by this codec.
         */
        UNSUPPORTED_SCHEMA,
        /**
         * The retained JSON or complete entry value is invalid.
         */
        INVALID_RETAINED_ENTRY,
        /**
         * The complete payload belongs to a different Session.
         */
        SESSION_MISMATCH,
        /**
         * Valid retained content cannot be represented by the current carriers.
         */
        CONTENT_REPRESENTATION_UNAVAILABLE,
        /**
         * An internal encoding or reconstruction invariant failed.
         */
        ENCODING_FAILURE
    }
}
