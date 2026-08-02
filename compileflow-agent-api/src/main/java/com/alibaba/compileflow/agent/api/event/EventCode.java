package com.alibaba.compileflow.agent.api.event;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

/** Evolvable event code; unlike an enum, readers may retain unknown codes. */
public record EventCode(String value) {

    public EventCode {
        value = AgentApiValues.requireText(value, "value", 128);
        if (!value.matches("[a-z][a-z0-9_.-]*")) {
            throw new IllegalArgumentException("Invalid event code: " + value);
        }
    }

    public static EventCode of(String value) {
        return new EventCode(value);
    }

    @Override
    public String toString() {
        return value;
    }
}
