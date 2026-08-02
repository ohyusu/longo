package com.alibaba.compileflow.agent.api.tool;

import com.alibaba.compileflow.agent.api.runtime.CancellationToken;

import java.time.Instant;
import java.util.Objects;

/** Deadline and cooperative cancellation delivered to a tool handler. */
public record ToolExecutionContext(
        Instant deadline,
        CancellationToken cancellationToken) {

    public ToolExecutionContext {
        deadline = Objects.requireNonNull(deadline, "deadline");
        cancellationToken = Objects.requireNonNull(
                cancellationToken, "cancellationToken");
    }
}
