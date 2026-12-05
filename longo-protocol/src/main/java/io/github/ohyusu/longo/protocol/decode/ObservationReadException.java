package io.github.ohyusu.longo.protocol.decode;

import java.util.Objects;

/**
 * A bounded observation could not be safely interpreted. Contains no response content. @hidden
 */
public final class ObservationReadException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;
    /**
     * Input-free category retained for this failed observation read.
     *
     * @serial Fixed category only; no response bytes, field values or source failure are retained.
     */
    private final Reason reason;

    ObservationReadException(Reason reason) {
        super("Observation could not be interpreted: " + Objects.requireNonNull(reason, "reason"));
        this.reason = reason;
    }

    /**
     * Returns the fixed category of the failed read.
     *
     * @return input-free observation failure category
     */
    public Reason reason() {
        return reason;
    }

    /**
     * Closed categories for a failed bounded observation read.
     */
    public enum Reason {
        /**
         * The observation body exceeds the reader's byte bound.
         */
        BYTE_LIMIT,
        /**
         * The observation does not satisfy the required syntax, shape or value invariants.
         */
        INVALID_OBSERVATION,
        /**
         * The envelope declares an API version this reader does not support.
         */
        UNSUPPORTED_API_VERSION,
        /**
         * The observation requires semantics this reader does not support.
         */
        UNSUPPORTED_REQUIRED_SEMANTICS
    }
}
