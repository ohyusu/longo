package io.github.ohyusu.longo.api.runtime;

/**
 * Cooperative cancellation signal passed across provider and tool boundaries.
 */
@FunctionalInterface
public interface CancellationToken {
    /**
     * {@return whether cooperative cancellation has been requested}
     */
    boolean isCancellationRequested();

    /**
     * Throws when cooperative cancellation has been requested.
     */
    default void throwIfCancellationRequested() {
        if (isCancellationRequested()) {
            throw new AgentCancellationException("Agent run was cancelled");
        }
    }
}
