package io.github.ohyusu.longo.cli;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.session.SessionStore;
import java.util.Optional;

/**
 * Trusted classpath binding discovered or explicitly selected by the CLI.
 */
public interface AgentApplication {
    /**
     * @return the executable agent exposed by this application
     */
    Agent agent();

    /**
     * @return default invocation limits selected by this product profile
     */
    default RunLimits limits() {
        return RunLimits.defaults();
    }

    /**
     * @return trusted host bindings for Agent execution
     */
    default AgentRunnerOptions runnerOptions() {
        return AgentRunnerOptions.defaults();
    }

    /**
     * @return Harness-owned Session backend when the CLI may use --session
     */
    default Optional<SessionStore> sessionStore() {
        return Optional.empty();
    }
}
