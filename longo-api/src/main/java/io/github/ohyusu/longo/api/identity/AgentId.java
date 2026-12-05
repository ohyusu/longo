package io.github.ohyusu.longo.api.identity;

import io.github.ohyusu.longo.api.validation.ApiValues;

/**
 * Stable logical identity of an agent definition.
 *
 * @param value logical identity text
 */
public record AgentId(String value) {
    /**
     * Validates and normalizes an agent identity.
     *
     * @param value logical identity text
     */
    public AgentId {
        value = ApiValues.requireText(value, "value", 128);
        if (!value.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            throw new IllegalArgumentException("AgentId must contain only letters, digits, '.', '_' or '-'");
        }
    }

    /**
     * Creates a validated agent identity.
     *
     * @param value logical identity text
     * @return validated identity
     */
    public static AgentId of(String value) {
        return new AgentId(value);
    }

    @Override
    public String toString() {
        return value;
    }
}
