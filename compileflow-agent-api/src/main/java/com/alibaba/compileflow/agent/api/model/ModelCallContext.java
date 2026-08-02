package com.alibaba.compileflow.agent.api.model;

import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.TurnId;
import com.alibaba.compileflow.agent.api.runtime.CancellationToken;

import java.time.Instant;
import java.util.Objects;

/** Runtime identity, deadline and cancellation for one model call. */
public record ModelCallContext(
        RunId runId,
        TurnId turnId,
        Instant deadline,
        CancellationToken cancellationToken) {

    public ModelCallContext {
        runId = Objects.requireNonNull(runId, "runId");
        turnId = Objects.requireNonNull(turnId, "turnId");
        deadline = Objects.requireNonNull(deadline, "deadline");
        cancellationToken = Objects.requireNonNull(
                cancellationToken, "cancellationToken");
    }
}
