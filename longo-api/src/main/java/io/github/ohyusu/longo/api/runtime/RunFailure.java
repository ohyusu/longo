package io.github.ohyusu.longo.api.runtime;

import io.github.ohyusu.longo.api.validation.ApiValues;

/**
 * Explicit terminal failure facts for a non-completed Agent run.
 *
 * @param reasonCode stable machine-readable reason code
 * @param reason human-readable bounded explanation
 * @param commitOutcomeUnknown whether a causal commit may have occurred
 */
public record RunFailure(String reasonCode, String reason, boolean commitOutcomeUnknown) {
    /**
     * Validates bounded, machine-readable and human-readable failure facts.
     *
     * @param reasonCode stable machine-readable reason code
     * @param reason human-readable bounded explanation
     * @param commitOutcomeUnknown whether a causal commit may have occurred
     */
    public RunFailure {
        reasonCode = ApiValues.requireText(reasonCode, "reasonCode", 128);
        reason = ApiValues.requireContent(reason, "reason", 4_194_304);
    }

    /**
     * Creates a failure unrelated to an uncertain causal commit.
     *
     * @param reasonCode stable machine-readable reason code
     * @param reason human-readable bounded explanation
     */
    public RunFailure(String reasonCode, String reason) {
        this(reasonCode, reason, false);
    }

    @Override
    public String toString() {
        return "RunFailure[reasonCode=" + reasonCode + ", reasonChars=" + reason.length() + ", commitOutcomeUnknown="
                + commitOutcomeUnknown + ']';
    }
}
