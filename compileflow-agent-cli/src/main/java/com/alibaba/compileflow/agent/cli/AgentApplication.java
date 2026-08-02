package com.alibaba.compileflow.agent.cli;

import com.alibaba.compileflow.agent.api.Agent;
import com.alibaba.compileflow.agent.core.LocalAgentRunnerOptions;

/** Trusted classpath binding discovered or explicitly selected by the CLI. */
public interface AgentApplication {

    /** @return the executable agent exposed by this application */
    Agent agent();

    /** @return trusted host bindings for the local runner */
    default LocalAgentRunnerOptions runnerOptions() {
        return LocalAgentRunnerOptions.defaults();
    }
}
