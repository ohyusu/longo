package io.github.ohyusu.longo.protocol.decode;

/**
 * Input-free diagnostic from structural receipt reading, never admission knowledge.
 * @hidden
 */
public final class ReceiptReadException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;
    /**
     * Input-free category retained for this failed receipt read.
     *
     * @serial Fixed category only; no input content, location or original cause is retained.
     */
    private final Reason reason;

    ReceiptReadException(Reason reason) {
        super("Receipt reading failed: " + reason, null);
        this.reason = reason;
    }

    /**
     * Returns the fixed category of the failed receipt read.
     *
     * @return input-free receipt failure category
     */
    public Reason reason() {
        return reason;
    }

    /**
     * Structural categories; no authority or retry claim.
     */
    public enum Reason {
        /**
         * Original bytes exceeded the bound.
         */
        BYTE_LIMIT,
        /**
         * Malformed syntax, shape, digest or cross-field relationship.
         */
        INVALID_RECEIPT,
        /**
         * No reader for the declared envelope version.
         */
        UNSUPPORTED_API_VERSION,
        /**
         * No interpretation for a required kind, intent or profile.
         */
        UNSUPPORTED_REQUIRED_SEMANTICS
    }
}
