package io.github.ohyusu.longo.core;

import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.core.interpreter.AgentLoopRunner;

/**
 * Public factories for the supported Agent runner.
 */
public final class AgentRunners {
    private AgentRunners() {
    }

    /**
     * {@return a runner owning its worker executor}
     */
    public static AgentRunner create() {
        return create(AgentRunnerOptions.defaults());
    }

    /**
     * Creates a runner from explicit host bindings.
     *
     * @param options immutable runner options
     * @return supported Agent runner
     */
    public static AgentRunner create(AgentRunnerOptions options) {
        return new AgentLoopRunner(options);
    }
}
