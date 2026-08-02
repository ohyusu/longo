package com.alibaba.compileflow.agent.api.tool;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

import java.util.Objects;

/**
 * Explicit failure from a tool binding. UNKNOWN means the external outcome
 * cannot be proven and must never be converted into an ordinary retry.
 */
public final class ToolExecutionException extends RuntimeException {

    private final ToolFailureKind kind;
    private final String errorCode;

    public ToolExecutionException(
            ToolFailureKind kind,
            String errorCode,
            String message) {
        this(kind, errorCode, message, null);
    }

    public ToolExecutionException(
            ToolFailureKind kind,
            String errorCode,
            String message,
            Throwable cause) {
        super(AgentApiValues.requireText(message, "message", 2_048), cause);
        this.kind = Objects.requireNonNull(kind, "kind");
        this.errorCode = AgentApiValues.requireText(
                errorCode, "errorCode", 128);
    }

    public ToolFailureKind kind() {
        return kind;
    }

    public String errorCode() {
        return errorCode;
    }
}
