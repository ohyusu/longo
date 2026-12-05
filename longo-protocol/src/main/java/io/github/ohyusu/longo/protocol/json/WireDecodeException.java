package io.github.ohyusu.longo.protocol.json;

import java.util.Objects;

/**
 * A fixed, input-free syntax failure classification.
 *
 * <p>This is an unstable first-party implementation, not a supported extension
 * contract. A syntax failure is not an authoritative command rejection and
 * carries no original parser message, source location or cause.</p>
 */
public final class WireDecodeException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;
    /**
     * Input-free failure category retained in the serialized exception.
     */
    private final Reason reason;

    WireDecodeException(Reason reason) {
        super(message(Objects.requireNonNull(reason, "reason")), null);
        this.reason = reason;
    }

    /**
     * Returns the input-free syntax failure category.
     *
     * @return fixed failure category
     */
    public Reason reason() {
        return reason;
    }

    private static String message(Reason reason) {
        return switch (reason) {
            case BYTE_LIMIT -> "JSON input exceeds the byte limit";
            case INVALID_UTF8 -> "JSON input is not valid UTF-8";
            case BOM -> "JSON input must not start with a byte order mark";
            case INVALID_JSON -> "JSON input has invalid syntax";
            case ROOT_NOT_OBJECT -> "JSON input root must be an object";
            case DEPTH_LIMIT -> "JSON input exceeds the nesting limit";
        };
    }

    /**
     * Syntax failure categories, without command or admission semantics.
     * This is an unstable first-party diagnostic value.
     */
    public enum Reason {
        /**
         * The explicit transport byte limit was exceeded.
         */
        BYTE_LIMIT,
        /**
         * The transport bytes do not encode strict UTF-8.
         */
        INVALID_UTF8,
        /**
         * The input starts with a forbidden UTF-8 byte order mark.
         */
        BOM,
        /**
         * The JSON syntax, decoded Unicode or member uniqueness is invalid.
         */
        INVALID_JSON,
        /**
         * A parsed root token is not an object.
         */
        ROOT_NOT_OBJECT,
        /**
         * More than the allowed number of containers are nested.
         */
        DEPTH_LIMIT
    }
}
