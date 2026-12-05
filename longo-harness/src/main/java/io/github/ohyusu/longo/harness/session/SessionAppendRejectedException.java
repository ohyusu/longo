package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.validation.ApiValues;

/**
 * A session store rejected an append before committing any entry.
 *
 * <p>Stores must use this exception only when they can prove that the append
 * did not mutate the session. Ambiguous transport or persistence failures must
 * remain ordinary failures so the runtime preserves an unknown outcome.
 */
public final class SessionAppendRejectedException extends RuntimeException {
    /**
     * Stable store-defined reason proving that no append committed.
     */
    private final String reasonCode;

    /**
     * Creates a proven zero-commit rejection.
     *
     * @param reasonCode stable rejection code
     * @param message bounded diagnostic message
     */
    public SessionAppendRejectedException(String reasonCode, String message) {
        super(ApiValues.requireText(message, "message", 2_048));
        this.reasonCode = ApiValues.requireText(reasonCode, "reasonCode", 128);
    }

    /**
     * Returns the stable machine-readable rejection code.
     *
     * @return rejection code
     */
    public String reasonCode() {
        return reasonCode;
    }
}
