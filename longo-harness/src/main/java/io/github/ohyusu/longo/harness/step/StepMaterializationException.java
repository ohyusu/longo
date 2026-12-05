package io.github.ohyusu.longo.harness.step;

import java.util.Objects;

/**
 * Fail-closed error produced before a Provider request can observe a partial step.
 */
public final class StepMaterializationException extends RuntimeException {
    /**
     * Stable Harness failure code.
     */
    private final String code;

    /**
     * Creates one stable Harness composition failure.
     *
     * @param code stable Harness failure code
     * @param message bounded failure explanation
     */
    public StepMaterializationException(String code, String message) {
        super(message);
        this.code = Objects.requireNonNull(code, "code");
    }

    /**
     * Creates one stable Harness composition failure with its local cause.
     *
     * @param code stable Harness failure code
     * @param message bounded failure explanation
     * @param cause local failure cause
     */
    public StepMaterializationException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = Objects.requireNonNull(code, "code");
    }

    /**
     * {@return stable failure code}
     */
    public String code() {
        return code;
    }
}
