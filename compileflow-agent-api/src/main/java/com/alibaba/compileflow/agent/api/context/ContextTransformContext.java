package com.alibaba.compileflow.agent.api.context;

import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.TurnId;
import com.alibaba.compileflow.agent.api.runtime.CancellationToken;

import java.time.Instant;
import java.util.Objects;

/** Runtime identity and cancellation for one context transformation. */
public record ContextTransformContext(
        RunId runId,
        TurnId turnId,
        Instant deadline,
        CancellationToken cancellationToken) {

    public ContextTransformContext {
        runId = Objects.requireNonNull(runId, "runId");
        turnId = Objects.requireNonNull(turnId, "turnId");
        deadline = Objects.requireNonNull(deadline, "deadline");
        cancellationToken = Objects.requireNonNull(
                cancellationToken, "cancellationToken");
    }
}
