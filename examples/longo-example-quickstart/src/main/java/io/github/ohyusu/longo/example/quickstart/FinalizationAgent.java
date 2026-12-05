package io.github.ohyusu.longo.example.quickstart;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.admission.FinalizationDecision;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.core.AgentRunners;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import java.util.concurrent.CompletableFuture;

/**
 * Minimal finalization policy without a generic middleware pipeline.
 */
public final class FinalizationAgent {
    private FinalizationAgent() {
    }

    public static AgentResult run() {
        Agent agent = Agent
            .builder()
            .id("finalization-agent")
            .instructions("Answer concisely without secrets.")
            .model(new MinimalTextAgent.TextModelAdapter())
            .build();
        AgentRunnerOptions options = AgentRunnerOptions
            .builder()
            .finalizationGate(context -> CompletableFuture.completedFuture(
                    context.candidate().requireTextOnly().contains("Longo")
                    ? FinalizationDecision.reject("admission.example-protected-text",
                            "The candidate answer contains protected example text")
                    : FinalizationDecision.accept()))
            .build();
        try (var runner = AgentRunners.create(options)) {
            return runner.run(agent, AgentRequest.text("hello"));
        }
    }

    public static void main(String[] args) {
        AgentResult result = run();
        System.out.println(
                result.termination() + ": " + result
                    .terminalFailure()
                    .map(failure -> failure.reasonCode())
                    .orElse("completed"));
    }
}
