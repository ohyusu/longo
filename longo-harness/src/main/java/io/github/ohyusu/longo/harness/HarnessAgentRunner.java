package io.github.ohyusu.longo.harness;

import io.github.ohyusu.longo.harness.step.HarnessStepMaterializer;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.core.interpreter.CausalCommitterFactory;
import io.github.ohyusu.longo.core.interpreter.AgentLoopRunner;
import java.util.Objects;
import java.util.Optional;

/**
 * Process-local runner that freezes a typed Harness snapshot every step.
 */
public final class HarnessAgentRunner implements AgentRunner {
    private final AgentLoopRunner loopRunner;
    private final HarnessStepMaterializer materializer;

    /**
     * Creates a runner borrowing the supplied Harness and all its providers.
     * Closing this runner does not close the Harness.
     *
     * @param harness borrowed typed Harness composition
     * @param options shared runner bindings
     */
    public HarnessAgentRunner(AgentHarness harness, AgentRunnerOptions options) {
        this.loopRunner = new AgentLoopRunner(Objects.requireNonNull(options, "options"));
        this.materializer = new HarnessStepMaterializer(Objects.requireNonNull(harness, "harness"), Optional.empty());
    }

    @Override
    public AgentRunHandle start(Agent agent, AgentRequest request) {
        return loopRunner.start(agent, request, CausalCommitterFactory.none(), materializer);
    }

    @Override
    public void close() {
        loopRunner.close();
    }
}
