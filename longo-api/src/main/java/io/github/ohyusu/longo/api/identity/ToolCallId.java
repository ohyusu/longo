package io.github.ohyusu.longo.api.identity;

import io.github.ohyusu.longo.api.validation.ApiValues;

/**
 * Provider-assigned or runtime-assigned identity of one tool call.
 *
 * @param value non-blank identity text
 */
public record ToolCallId(String value) {
    /**
     * Validates a tool-call identity.
     *
     * @param value non-blank identity text
     */
    public ToolCallId {
        value = ApiValues.requireText(value, "value", 160);
    }

    /**
     * Creates a validated tool-call identity.
     *
     * @param value non-blank identity text
     * @return validated identity
     */
    public static ToolCallId of(String value) {
        return new ToolCallId(value);
    }

    @Override
    public String toString() {
        return value;
    }
}
