package io.github.ohyusu.longo.api.runtime;

/**
 * Observable state of a local or durable agent run.
 */
public enum AgentRunState {
    /**
     * Accepted but not yet executing.
     */
    CREATED,
    /**
     * Validating and loading run inputs.
     */
    PREPARING,
    /**
     * Admitted to an execution runtime without a more specific model or tool phase.
     *
     * <p>This state can include native scheduling or external waits. It does not
     * establish that physical work is currently running.</p>
     */
    RUNNING,
    /**
     * Waiting for an authoritative provider response.
     */
    RUNNING_MODEL,
    /**
     * Preflighting or executing a tool batch.
     */
    RUNNING_TOOLS,
    /**
     * Final answer committed.
     */
    COMPLETED,
    /**
     * Run ended with a classified failure.
     */
    FAILED,
    /**
     * Run ended after accepted cancellation.
     */
    CANCELLED;
    /**
     * {@return whether no further work or controls can be accepted}
     */
    public boolean terminal() {
        return this == COMPLETED || this == FAILED || this == CANCELLED;
    }
}
