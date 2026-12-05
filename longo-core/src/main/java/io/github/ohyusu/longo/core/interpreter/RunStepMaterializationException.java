package io.github.ohyusu.longo.core.interpreter;

import java.util.Objects;

/**
 * Classified Harness step failure crossing the fixed first-party collaboration seam.
 */
public final class RunStepMaterializationException extends RuntimeException {
    /**
     * Stable failure code.
     */
    private final String reasonCode;

    /**
     * Creates a classified Harness step failure.
     *
     * @param reasonCode stable failure code
     * @param message safe failure detail
     * @param cause underlying failure
     */
    public RunStepMaterializationException(String reasonCode, String message, Throwable cause) {
        super(message, cause);
        this.reasonCode = Objects.requireNonNull(reasonCode, "reasonCode");
    }

    /**
     * {@return stable failure code}
     */
    public String reasonCode() {
        return reasonCode;
    }
}
