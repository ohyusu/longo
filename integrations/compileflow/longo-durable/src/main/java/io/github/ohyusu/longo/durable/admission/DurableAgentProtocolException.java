package io.github.ohyusu.longo.durable.admission;

/**
 * Stable admission, Session and delivery failures independent of the storage profile.
 */
public final class DurableAgentProtocolException extends RuntimeException {
    /**
     * Stable failure categories for admission, projection and queued-input operations.
     */
    public enum Failure {
        /** The requested identity is unavailable within the authority's scope. */
        NOT_FOUND,
        /** An identity is already bound to incompatible intent or an incompatible admission. */
        INTENT_CONFLICT,
        /** A prior Run still holds the Session gate or has not finished its required projection. */
        SESSION_BUSY,
        /** The supplied Session head or history horizon does not match the committed prefix. */
        HEAD_CONFLICT,
        /** Retained facts or supplied preparation violate a protocol invariant. */
        PROTOCOL_CONFLICT,
        /** The Session has reached its bounded pending-input capacity. */
        QUEUE_FULL,
        /** Earlier accepted input or a paused queued Turn prevents the requested operation. */
        QUEUE_PENDING,
        /** Storage access failed; this category is not a business execution outcome. */
        STORE_UNAVAILABLE,
        /** The attempted transaction may have committed; absence or failure of a lookup cannot prove rollback. */
        OUTCOME_UNKNOWN
    }

    /** Storage-profile-independent classification returned to the caller. */
    private final Failure failure;

    /**
     * Reports a protocol failure without an underlying exception.
     *
     * @param failure stable classification for the failed operation
     * @param message diagnostic detail, separate from the machine-readable classification
     */
    public DurableAgentProtocolException(Failure failure, String message) {
        super(message);
        this.failure = failure;
    }

    /**
     * Reports a protocol failure while retaining its underlying diagnostic cause.
     *
     * @param failure stable classification for the failed operation
     * @param message diagnostic detail, separate from the machine-readable classification
     * @param cause underlying failure, or null when unavailable
     */
    public DurableAgentProtocolException(Failure failure, String message, Throwable cause) {
        super(message, cause);
        this.failure = failure;
    }

    /**
     * @return the supplied stable classification, without interpreting diagnostic text
     */
    public Failure failure() {
        return failure;
    }
}
