package com.alibaba.compileflow.agent.api.identity;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

/** Stable identity of a message within a run or session. */
public record MessageId(String value) {

    public MessageId {
        value = AgentApiValues.requireText(value, "value", 160);
    }

    public static MessageId of(String value) {
        return new MessageId(value);
    }

    @Override
    public String toString() {
        return value;
    }
}
