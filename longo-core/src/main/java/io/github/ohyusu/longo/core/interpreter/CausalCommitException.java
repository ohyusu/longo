package io.github.ohyusu.longo.core.interpreter;

import java.util.Objects;

/**
 * Classified failure of the single host-owned causal commit boundary.
 */
public final class CausalCommitException extends RuntimeException {
    /**
     * Stable failure code.
     */
    private final String reasonCode;
    /**
     * Whether persistence may have committed before observation of the failure.
     */
    private final boolean outcomeUnknown;

    /**
     * Creates a classified causal-commit failure.
     *
     * @param reasonCode stable failure code
     * @param outcomeUnknown whether persistence may have committed before the failure became observable
     * @param message safe failure detail
     * @param cause underlying failure
     */
    public CausalCommitException(String reasonCode, boolean outcomeUnknown, String message, Throwable cause) {
        super(message, cause);
        this.reasonCode = Objects.requireNonNull(reasonCode, "reasonCode");
        this.outcomeUnknown = outcomeUnknown;
    }

    /**
     * {@return stable failure code}
     */
    public String reasonCode() {
        return reasonCode;
    }

    /**
     * {@return whether the persistence outcome is unknown}
     */
    public boolean outcomeUnknown() {
        return outcomeUnknown;
    }
}
