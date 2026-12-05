package io.github.ohyusu.longo.api.runtime;

/**
 * Stable reason a run reached a terminal state.
 */
public enum RunTermination {
    /**
     * The provider returned a final answer and all commits succeeded.
     */
    COMPLETED,
    /**
     * The host or caller cancelled the run.
     */
    CANCELLED,
    /**
     * A configured count, time, character, token, cost, or effect budget ended the run.
     */
    LIMIT_REACHED,
    /**
     * Required Provider usage evidence was unavailable, so the budget could not be proven.
     */
    LIMIT_UNVERIFIABLE,
    /**
     * The model attempt failed with a known non-success outcome.
     */
    MODEL_FAILURE,
    /**
     * The model outcome became uncertain after external I/O began.
     */
    MODEL_OUTCOME_UNKNOWN,
    /**
     * A tool attempt failed with a known non-success outcome.
     */
    TOOL_FAILURE,
    /**
     * Whether a tool's external effect occurred cannot be proven.
     */
    TOOL_OUTCOME_UNKNOWN,
    /**
     * A typed admission gate deliberately rejected the candidate or invocation.
     */
    REJECTED,
    /**
     * A required host capability, projection, policy, or commit boundary failed.
     */
    HOST_FAILURE,
    /**
     * An invariant failed outside a more specific public failure boundary.
     */
    INTERNAL_FAILURE
}
