package com.alibaba.compileflow.agent.api.message;

/** Semantic role of a message in the agent context. */
public enum MessageRole {
    SYSTEM,
    CONTEXT,
    USER,
    ASSISTANT,
    TOOL
}
