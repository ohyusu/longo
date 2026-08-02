package com.alibaba.compileflow.agent.api.runtime;

/** Raised when a cooperative runtime boundary observes cancellation. */
public final class AgentCancellationException extends RuntimeException {

    /**
     * Creates a cooperative cancellation signal.
     *
     * @param message cancellation reason
     */
    public AgentCancellationException(String message) {
        super(message);
    }
}
