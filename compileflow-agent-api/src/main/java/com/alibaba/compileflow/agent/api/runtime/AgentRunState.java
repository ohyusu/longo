package com.alibaba.compileflow.agent.api.runtime;

/** Observable state of a local or durable agent run. */
public enum AgentRunState {
    /** Accepted but not yet executing. */
    CREATED,
    /** Validating and loading run inputs. */
    PREPARING,
    /** Waiting for an authoritative provider response. */
    RUNNING_MODEL,
    /** Preflighting or executing a tool batch. */
    RUNNING_TOOLS,
    /** Waiting for an external approval decision. */
    WAITING_APPROVAL,
    /** Final answer committed. */
    COMPLETED,
    /** Run ended with a classified failure. */
    FAILED,
    /** Run ended after accepted cancellation. */
    CANCELLED;

    /** @return whether no further work or controls can be accepted */
    public boolean terminal() {
        return this == COMPLETED || this == FAILED || this == CANCELLED;
    }
}
