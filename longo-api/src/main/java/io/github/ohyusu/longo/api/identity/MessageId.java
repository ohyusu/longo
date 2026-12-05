package io.github.ohyusu.longo.api.identity;

import io.github.ohyusu.longo.api.validation.ApiValues;

/**
 * Stable identity of a message within a run or session.
 *
 * @param value non-blank identity text
 */
public record MessageId(String value) {
    /**
     * Validates a message identity.
     *
     * @param value non-blank identity text
     */
    public MessageId {
        value = ApiValues.requireText(value, "value", 160);
    }

    /**
     * Creates a validated message identity.
     *
     * @param value non-blank identity text
     * @return validated identity
     */
    public static MessageId of(String value) {
        return new MessageId(value);
    }

    @Override
    public String toString() {
        return value;
    }
}
