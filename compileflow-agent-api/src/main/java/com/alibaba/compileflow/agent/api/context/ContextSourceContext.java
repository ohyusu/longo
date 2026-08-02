package com.alibaba.compileflow.agent.api.context;

import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.TurnId;
import com.alibaba.compileflow.agent.api.internal.AgentApiValues;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.runtime.CancellationToken;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Immutable, typed input available while loading one turn's context. */
public record ContextSourceContext(
        RunId runId,
        TurnId turnId,
        List<AgentMessage> conversation,
        Map<String, String> runMetadata,
        Instant deadline,
        CancellationToken cancellationToken) {

    public ContextSourceContext {
        runId = Objects.requireNonNull(runId, "runId");
        turnId = Objects.requireNonNull(turnId, "turnId");
        conversation = AgentApiValues.immutableList(
                conversation, "conversation");
        runMetadata = AgentApiValues.immutableMap(
                runMetadata, "runMetadata");
        deadline = Objects.requireNonNull(deadline, "deadline");
        cancellationToken = Objects.requireNonNull(
                cancellationToken, "cancellationToken");
    }
}
