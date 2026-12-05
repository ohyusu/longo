package io.github.ohyusu.longo.api.identity;

import io.github.ohyusu.longo.api.validation.ApiValues;

/**
 * Stable identity of one logical agent run.
 *
 * @param value non-blank identity text
 */
public record RunId(String value) {
    /**
     * Validates a run identity.
     *
     * @param value non-blank identity text
     */
    public RunId {
        value = ApiValues.requireText(value, "value", 160);
    }

    /**
     * Creates a validated run identity.
     *
     * @param value non-blank identity text
     * @return validated identity
     */
    public static RunId of(String value) {
        return new RunId(value);
    }

    @Override
    public String toString() {
        return value;
    }
}
