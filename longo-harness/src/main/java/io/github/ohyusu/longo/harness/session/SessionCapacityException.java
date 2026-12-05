package io.github.ohyusu.longo.harness.session;

/**
 * Admission capacity is exhausted; no command was accepted or evicted.
 */
public final class SessionCapacityException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates a bounded-capacity rejection.
     */
    public SessionCapacityException() {
        super("Process-local Session admission capacity is exhausted");
    }
}
