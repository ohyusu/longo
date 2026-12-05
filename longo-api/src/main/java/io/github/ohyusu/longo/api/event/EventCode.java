package io.github.ohyusu.longo.api.event;

import io.github.ohyusu.longo.api.validation.ApiValues;

/**
 * Evolvable event code; unlike an enum, readers may retain unknown codes.
 *
 * @param value stable lowercase code safe for persisted event streams
 */
public record EventCode(String value) {
    /**
     * Validates the bounded lowercase code without restricting it to a closed event vocabulary.
     *
     * @param value stable lowercase code safe for persisted event streams
     */
    public EventCode {
        value = ApiValues.requireText(value, "value", 128);
        if (!value.matches("[a-z][a-z0-9_.-]*")) {
            throw new IllegalArgumentException("Invalid event code: " + value);
        }
    }

    /**
     * Creates a validated event code while preserving codes introduced by future producers.
     *
     * @param value stable lowercase code safe for persisted event streams
     * @return a validated, forward-compatible event code
     */
    public static EventCode of(String value) {
        return new EventCode(value);
    }

    @Override
    public String toString() {
        return value;
    }
}
