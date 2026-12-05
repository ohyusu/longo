package io.github.ohyusu.longo.core.model;

/**
 * Pre-dispatch rejection of an unreservable physical model attempt.
 */
public final class ModelAttemptBudgetException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates a rejection with the supplied admission diagnostic.
     *
     * @param message diagnostic explaining why the attempt could not be reserved
     */
    public ModelAttemptBudgetException(String message) {
        super(message);
    }
}
