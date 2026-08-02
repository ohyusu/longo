package com.alibaba.compileflow.agent.api.identity;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

/** Stable logical identity of an agent definition. */
public record AgentId(String value) {

    /**
     * Validates and normalizes an agent identity.
     *
     * @param value logical identity text
     */
    public AgentId {
        value = AgentApiValues.requireText(value, "value", 128);
        if (!value.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            throw new IllegalArgumentException(
                    "AgentId must contain only letters, digits, '.', '_' or '-'");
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
