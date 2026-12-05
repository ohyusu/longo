package io.github.ohyusu.longo.protocol.decode;

import java.util.Objects;

/**
 * Input-free failure at the first-party content-material boundary.
 *
 * <p>This unstable diagnostic establishes no execution, authorization or
 * business-schema fact. It carries no input, original parser cause or location.</p>
 * @hidden
 */
public final class MaterialReadException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;
    /**
     * Input-free category retained for this failed material read.
     *
     * @serial Fixed category only; no input content, location or original cause is retained.
     */
    private final Reason reason;

    MaterialReadException(Reason reason) {
        super(message(Objects.requireNonNull(reason, "reason")), null);
        this.reason = reason;
    }

    /**
     * Returns the fixed category of the failed material read.
     *
     * @return input-free material failure category
     */
    public Reason reason() {
        return reason;
    }

    @Override
    public String toString() {
        return "MaterialReadException[" + reason + ']';
    }

    private static String message(Reason reason) {
        return switch (reason) {
            case BYTE_LIMIT -> "Content material exceeds the byte limit";
            case LENGTH_MISMATCH -> "Content material length does not match";
            case DIGEST_MISMATCH -> "Content material digest does not match";
            case UNSUPPORTED_SCHEMA -> "Content material schema is unsupported";
            case INVALID_MATERIAL -> "Content material does not match its contract";
            case INVALID_STRUCTURED_JSON -> "Structured content is not one strict JSON value";
            case NON_CANONICAL -> "Content material bytes are not canonical";
            case CONTENT_REPRESENTATION_UNAVAILABLE -> "Content cannot be represented by the current implementation";
            case ENCODING_FAILED -> "Content material could not be encoded within its contract";
        };
    }

    /**
     * Unstable first-party diagnostics, not public authority error codes.
     * @hidden
     */
    public enum Reason {
        /**
         * Complete original or expected material exceeds 16 MiB.
         */
        BYTE_LIMIT,
        /**
         * Expected byte length differs from the original snapshot.
         */
        LENGTH_MISMATCH,
        /**
         * Expected digest is malformed or differs from the original snapshot.
         */
        DIGEST_MISMATCH,
        /**
         * Exact schema has no reader at the selected entry point.
         */
        UNSUPPORTED_SCHEMA,
        /**
         * Outer JSON, closed shape, scalar domain or content rule is invalid.
         */
        INVALID_MATERIAL,
        /**
         * Nested structured content violates the strict JSON-value contract.
         */
        INVALID_STRUCTURED_JSON,
        /**
         * Re-encoding changes the original bytes.
         */
        NON_CANONICAL,
        /**
         * Valid wire content exceeds the current carrier's representation.
         */
        CONTENT_REPRESENTATION_UNAVAILABLE,
        /**
         * The sole material writer could not encode its input.
         */
        ENCODING_FAILED
    }
}
