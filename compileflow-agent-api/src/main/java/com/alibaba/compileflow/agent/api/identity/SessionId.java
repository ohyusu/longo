package com.alibaba.compileflow.agent.api.identity;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

/** Identity of an append-only conversation session. */
public record SessionId(String value) {

    public SessionId {
        value = AgentApiValues.requireText(value, "value", 160);
    }

    public static SessionId of(String value) {
        return new SessionId(value);
    }

    @Override
    public String toString() {
        return value;
    }
}
