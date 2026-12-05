package io.github.ohyusu.longo.harness.session;

/**
 * Raised when an append races with another writer of the same session.
 */
public final class SessionConflictException extends RuntimeException {
    /**
     * Creates an optimistic-version conflict.
     *
     * @param message conflict detail
     */
    public SessionConflictException(String message) {
        super(message);
    }
}
