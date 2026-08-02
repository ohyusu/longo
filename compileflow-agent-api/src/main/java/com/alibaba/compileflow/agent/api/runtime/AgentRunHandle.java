package com.alibaba.compileflow.agent.api.runtime;

import com.alibaba.compileflow.agent.api.event.AgentEvent;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.message.AgentMessage;

import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/** Live control and observation surface for one agent run. */
public interface AgentRunHandle {

    /** @return the run identity assigned before execution starts */
    RunId id();

    /** @return the latest observable live or terminal state */
    AgentRunState state();

    /** @return an ordered publisher that replays the bounded run history */
    Flow.Publisher<AgentEvent> events();

    /**
     * Queues user input for the next safe turn boundary.
     *
     * @param message USER message
     * @return acceptance decision
     */
    CompletionStage<ControlResult> steer(AgentMessage message);

    /**
     * Queues user input after the current candidate answer.
     *
     * @param message USER message
     * @return acceptance decision
     */
    CompletionStage<ControlResult> followUp(AgentMessage message);

    /**
     * Requests cooperative cancellation.
     *
     * @param reason bounded operator-visible reason
     * @return acceptance decision
     */
    CompletionStage<ControlResult> abort(String reason);

    /** @return terminal result stage, or an exceptional fatal runtime failure */
    CompletionStage<AgentResult> result();

    /** @return the terminal result, blocking the caller until completion */
    default AgentResult await() {
        return result().toCompletableFuture().join();
    }
}
