package com.alibaba.compileflow.agent.api.tool;

/** Known execution outcome communicated by a tool binding. */
public enum ToolFailureKind {
    RETRYABLE,
    TERMINAL,
    UNKNOWN
}
