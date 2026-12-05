package io.github.ohyusu.longo.harness.session.input;

/**
 * Closed result set for an optimistic retained-input mutation.
 */
public enum SessionInputMutationOutcome {
    /**
     * The requested mutation was committed.
     */
    APPLIED,
    /**
     * No input with the exact identity exists in the Session inbox.
     */
    NOT_FOUND,
    /**
     * The supplied revision is stale.
     */
    REVISION_CONFLICT,
    /**
     * The input has crossed the claim boundary and can no longer be changed.
     */
    NOT_EDITABLE,
    /**
     * The requested placement or state transition is not valid.
     */
    INVALID_TRANSITION
}
