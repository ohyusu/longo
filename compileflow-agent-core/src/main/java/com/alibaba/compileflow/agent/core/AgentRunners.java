package com.alibaba.compileflow.agent.core;

import com.alibaba.compileflow.agent.api.runtime.AgentRunner;
/** Entry point for reference runner implementations. */
public final class AgentRunners {

    private AgentRunners() {
    }

    /** @return a local runner owning its worker executor */
    public static AgentRunner local() {
        return local(LocalAgentRunnerOptions.defaults());
    }

    /**
     * Creates a local runner from explicit host bindings.
     *
     * @param options immutable runner options
     * @return local reference runner
     */
    public static AgentRunner local(LocalAgentRunnerOptions options) {
        return new LocalAgentRunner(options);
    }
}
