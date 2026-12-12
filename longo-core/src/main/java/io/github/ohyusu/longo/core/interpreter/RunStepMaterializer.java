package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.model.projection.ToolResultFactProjection;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelTool;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.CancellationToken;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Fixed first-party seam used to freeze one exact Harness step.
 */
@FunctionalInterface
public interface RunStepMaterializer {
    /**
     * Freezes the Agent, context and Provider request for one exact step.
     *
     * @param baseAgent requested Agent definition
     * @param request run request
     * @param runId run identity
     * @param turnId turn identity
     * @param providerTurnNumber one-based Provider turn number
     * @param causalConversation persisted causal conversation
     * @param cumulativeUsage exact usage observed before this Provider turn
     * @param deadline absolute run deadline
     * @param cancellationToken run cancellation signal
     * @return asynchronous immutable step binding
     */
    CompletionStage<RunStepBinding> materialize(Agent baseAgent, AgentRequest request, RunId runId, TurnId turnId,
            int providerTurnNumber, List<AgentMessage> causalConversation, ModelUsage cumulativeUsage, Instant deadline,
            CancellationToken cancellationToken);

    /**
     * {@return a process-local materializer that preserves the base Agent and conversation}
     */
    static RunStepMaterializer none() {
        return fixed(Optional.empty());
    }

    /**
     * Creates a fixed materializer without Harness composition while retaining an
     * optional logical-conversation affinity for Provider prefix caches.
     *
     * @param promptCacheScope stable logical conversation identity when available
     * @return a process-local materializer that preserves the base Agent and conversation
     */
    static RunStepMaterializer fixed(Optional<String> promptCacheScope) {
        Optional<String> exactScope = Objects.requireNonNull(promptCacheScope, "promptCacheScope");
        return (agent, request, runId, turnId, providerTurnNumber, conversation, cumulativeUsage, deadline,
                       cancellation
               ) -> {
            List<AgentMessage> visible = conversation.stream().map(ToolResultFactProjection::forProvider).toList();
            return CompletableFuture.completedFuture(
                new RunStepBinding(agent, visible,
                        new ModelRequest(visible,
                                agent
                                    .tools()
                                    .stream()
                                    .map(tool -> ModelTool.from(tool.spec()))
                                    .toList(), agent.modelOptions(), agent.outputSchema()), "kernel-static", exactScope));
        };
    }
}
