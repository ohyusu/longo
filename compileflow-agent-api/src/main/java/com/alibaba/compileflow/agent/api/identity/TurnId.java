package com.alibaba.compileflow.agent.api.identity;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

/** Stable identity of one provider turn in an agent run. */
public record TurnId(String value) {

    public TurnId {
        value = AgentApiValues.requireText(value, "value", 160);
    }

    public static TurnId of(String value) {
        return new TurnId(value);
    }

    @Override
    public String toString() {
        return value;
    }
}
