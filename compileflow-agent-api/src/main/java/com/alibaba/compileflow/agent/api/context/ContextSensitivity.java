package com.alibaba.compileflow.agent.api.context;

/** Data classification carried independently of the context text. */
public enum ContextSensitivity {
    PUBLIC,
    INTERNAL,
    CONFIDENTIAL,
    RESTRICTED
}
