package io.github.ohyusu.longo.api.identity;

import io.github.ohyusu.longo.api.validation.ApiValues;

/**
 * Stable identity of one provider turn in an agent run.
 *
 * @param value non-blank identity text
 */
public record TurnId(String value) {
    /**
     * Validates a provider-turn identity.
     *
     * @param value non-blank identity text
     */
    public TurnId {
        value = ApiValues.requireText(value, "value", 160);
    }

    /**
     * Creates a validated provider-turn identity.
     *
     * @param value non-blank identity text
     * @return validated identity
     */
    public static TurnId of(String value) {
        return new TurnId(value);
    }

    @Override
    public String toString() {
        return value;
    }
}
