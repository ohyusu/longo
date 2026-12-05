package io.github.ohyusu.longo.durable.session;

/**
 * Closed internal authority failure; no caller key or payload is retained.
 * @hidden
 */
public final class SessionAuthorityException extends RuntimeException {
    /** Closed authority outcomes; unavailable evidence never establishes non-execution. */
    public enum Reason {
        /** The authenticated subject lacks the required current authority. */
        UNAUTHORIZED,
        /** The exact requested target or material is unavailable within the authorized scope. */
        NOT_FOUND,
        /** A retained command identity was reused with different canonical intent. */
        INTENT_CONFLICT,
        /** The scope no longer accepts new work. */
        NEW_WORK_CLOSED,
        /** The scope's command-acceptance boundary has been sealed. */
        COMMANDS_SEALED,
        /** The requested admission exceeds the retained scope or owner capacity. */
        CAPACITY_EXCEEDED,
        /** The original publication or exact runtime deployment cannot currently be resolved. */
        RELEASE_UNAVAILABLE,
        /** Current new-Session policy does not admit the requested publication. */
        RELEASE_NOT_ADMITTED,
        /** The requested effective profile is not available for this scope. */
        PROFILE_UNAVAILABLE,
        /** The authority cannot provide a guarantee required by the requested profile. */
        REQUIRED_GUARANTEE_UNAVAILABLE,
        /** The caller-selected committed-history horizon is not valid for this Session. */
        INVALID_HISTORY_HEAD,
        /** A frozen deadline no longer permits the requested admission or action. */
        DEADLINE_EXCEEDED,
        /** A Session update names a configuration revision other than the current one. */
        CONFIG_REVISION_CONFLICT,
        /** Exact required Child work cut changed before settlement. */
        CHILD_WORK_REVISION_CONFLICT,
        /** Settlement does not cover exactly the original unresolved Child work set. */
        CHILD_WORK_COVERAGE_MISMATCH,
        /** The original delivered source differs from the explicit settlement expectation. */
        CHILD_DELIVERY_CHANGED,
        /** The exact Memory claim/source revision no longer matches the current original projection. */
        MEMORY_REVISION_CONFLICT,
        /** A required original Memory source has been revoked, superseded or expired. */
        MEMORY_SOURCE_INVALIDATED,
        /** The original shared Memory scope no longer accepts a new use. */
        MEMORY_SCOPE_CLOSED,
        /** The requested original Memory source proof is known to be unavailable. */
        MEMORY_PROVENANCE_UNAVAILABLE,
        /** Requested Session settings exceed the retained configuration ceilings. */
        CONFIGURATION_LIMIT_EXCEEDED,
        /** The exact Turn or interaction target has already terminalized. */
        TARGET_TERMINAL,
        /** The original pause cause already has a retained release command. */
        ALREADY_RELEASED,
        /** Current native state required for the observation cannot be established. */
        OBSERVATION_UNAVAILABLE,
        /** The original interaction already has an authoritative decision. */
        INTERACTION_ALREADY_DECIDED,
        /** The interaction revision required by the response differs from current state. */
        INTERACTION_REVISION_CONFLICT,
        /** The response does not identify the original frozen PreparedCall. */
        INTERACTION_PREPARED_CALL_MISMATCH,
        /** The required terminal, settled or no-active-work precondition has not been established. */
        NOT_QUIESCENT,
        /** The assembled profile or authority does not expose the requested capability. */
        UNSUPPORTED,
        /** Retained bytes, identities or source associations failed verification. */
        INTEGRITY_FAILURE,
        /** The required authoritative storage operation could not be completed. */
        STORE_UNAVAILABLE,
        /** The authority cannot establish whether its attempted transaction committed. */
        OUTCOME_UNKNOWN,
        /** Current disclosure permission differs from the view bound to the read. */
        VIEW_CHANGED,
        /** The fixed observation snapshot has expired or its cached items are no longer complete. */
        SNAPSHOT_EXPIRED,
        /** An observation page or retained snapshot would exceed its configured resource budget. */
        OBSERVATION_CAPACITY,
        /** The continuation cursor or the state required to resume it has expired. */
        CURSOR_EXPIRED,
        /** The supplied cursor fails syntax, authentication, type or position validation. */
        INVALID_CURSOR,
        /** An authenticated cursor cannot be connected to a complete retained source prefix. */
        CURSOR_GAP
    }

    /**
     * Closed failure classification retained without caller keys or payloads.
     * @serial authority failure classification
     */
    private final Reason reason;

    /**
     * Creates a failure whose message contains only the closed classification.
     *
     * @param reason authority outcome to expose without caller-supplied material
     */
    public SessionAuthorityException(Reason reason) {
        super(reason.name());
        this.reason = reason;
    }

    /**
     * Preserves an internal diagnostic cause while keeping the public message to the closed classification.
     *
     * @param reason authority outcome to expose without caller-supplied material
     * @param cause underlying diagnostic failure, or null when absent
     */
    public SessionAuthorityException(Reason reason, Throwable cause) {
        super(reason.name(), cause);
        this.reason = reason;
    }

    /**
     * @return the retained closed authority classification
     */
    public Reason reason() {
        return reason;
    }
}
