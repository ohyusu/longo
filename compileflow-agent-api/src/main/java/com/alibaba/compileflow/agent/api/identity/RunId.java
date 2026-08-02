package com.alibaba.compileflow.agent.api.identity;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

/** Stable identity of one logical agent run. */
public record RunId(String value) {

    public RunId {
        value = AgentApiValues.requireText(value, "value", 160);
    }

    public static RunId of(String value) {
        return new RunId(value);
    }

    @Override
    public String toString() {
        return value;
    }
}
