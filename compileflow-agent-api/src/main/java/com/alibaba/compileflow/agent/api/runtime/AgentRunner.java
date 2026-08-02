package com.alibaba.compileflow.agent.api.runtime;

import com.alibaba.compileflow.agent.api.Agent;

import java.util.concurrent.CompletionStage;
import java.util.concurrent.RejectedExecutionException;

/** Closeable execution strategy for a portable {@link Agent}. */
public interface AgentRunner extends AutoCloseable {

    /**
     * Starts one logical run and returns its live control surface.
     *
     * @param agent immutable executable definition
     * @param request unprivileged user input
     * @return live run handle
     * @throws RejectedExecutionException when the runner cannot admit a run
     */
    AgentRunHandle start(Agent agent, AgentRequest request);

    /**
     * Starts a run and exposes only its terminal result stage.
     *
     * @param agent immutable executable definition
     * @param request unprivileged user input
     * @return terminal result stage
     */
    default CompletionStage<AgentResult> runAsync(
            Agent agent, AgentRequest request) {
        return start(agent, request).result();
    }

    /**
     * Runs synchronously until the terminal result is available.
     *
     * @param agent immutable executable definition
     * @param request unprivileged user input
     * @return terminal result
     */
    default AgentResult run(
            Agent agent, AgentRequest request) {
        return start(agent, request).await();
    }

    @Override
    void close();
}
