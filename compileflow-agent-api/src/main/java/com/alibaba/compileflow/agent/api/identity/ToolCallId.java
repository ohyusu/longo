package com.alibaba.compileflow.agent.api.identity;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

/** Provider-assigned or runtime-assigned identity of one tool call. */
public record ToolCallId(String value) {

    public ToolCallId {
        value = AgentApiValues.requireText(value, "value", 160);
    }

    public static ToolCallId of(String value) {
        return new ToolCallId(value);
    }

    @Override
    public String toString() {
        return value;
    }
}
