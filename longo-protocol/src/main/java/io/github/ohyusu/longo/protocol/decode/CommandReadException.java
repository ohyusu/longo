package io.github.ohyusu.longo.protocol.decode;

import java.util.Objects;

/**
 * A fixed, input-free failure while interpreting an explicitly selected command contract.
 *
 * <p>This is an unstable first-party implementation, not a supported extension contract.
 * A read failure establishes no command admission or execution fact.</p>
 */
public final class CommandReadException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;
    /**
     * Input-free failure category retained in the serialized exception.
     */
    private final Reason reason;

    CommandReadException(Reason reason) {
        super(message(Objects.requireNonNull(reason, "reason")), null);
        this.reason = reason;
    }

    /**
     * Returns the fixed failure classification without source details.
     *
     * @return input-free failure category
     */
    public Reason reason() {
        return reason;
    }

    @Override
    public String toString() {
        return "CommandReadException[" + reason + ']';
    }

    private static String message(Reason reason) {
        return switch (reason) {
            case INTENT_VERSION_UNAVAILABLE -> "Selected intent version is unavailable";
            case REQUEST_TOO_LARGE -> "Command request exceeds the byte limit";
            case INVALID_REQUEST -> "Command request does not match the selected contract";
            case CONTENT_REPRESENTATION_UNAVAILABLE -> "Command content cannot be represented by the current "
                    + "implementation";
            case INTENT_NORMALIZATION_FAILED -> "Command intent could not be normalized within the selected contract";
        };
    }

    /**
     * Failure categories for this unstable first-party reader.
     * These categories are not public authority error codes.
     */
    public enum Reason {
        /**
         * The exact requested intent version has no retained reader.
         */
        INTENT_VERSION_UNAVAILABLE,
        /**
         * The complete original request exceeds its byte budget.
         */
        REQUEST_TOO_LARGE,
        /**
         * The selected request contract rejects a field or shape.
         */
        INVALID_REQUEST,
        /**
         * Valid wire content cannot be represented by the current carrier.
         */
        CONTENT_REPRESENTATION_UNAVAILABLE,
        /**
         * The sole intent writer could not encode within its contract.
         */
        INTENT_NORMALIZATION_FAILED
    }
}
