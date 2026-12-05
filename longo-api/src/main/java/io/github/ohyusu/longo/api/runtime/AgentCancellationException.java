package io.github.ohyusu.longo.api.runtime;

/**
 * Raised when a cooperative runtime boundary observes cancellation.
 */
public final class AgentCancellationException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates a cooperative cancellation signal.
     *
     * @param message cancellation reason
     */
    public AgentCancellationException(String message) {
        super(message);
    }
}
