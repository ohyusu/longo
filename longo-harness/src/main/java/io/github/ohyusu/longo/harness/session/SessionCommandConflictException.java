package io.github.ohyusu.longo.harness.session;

/**
 * A retained idempotency key was reused with a different command intention.
 */
public final class SessionCommandConflictException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates a conflict without exposing either request body or key.
     */
    public SessionCommandConflictException() {
        super("Idempotency key already identifies a different command intention");
    }
}
