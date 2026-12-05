package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class SessionPromptCacheScopeTest {
    @Test
    void minimalSessionRunnerKeepsOnePromptCacheScopeAcrossRuns() {
        SessionId sessionId = SessionId.of("stable-session");
        List<String> observedScopes = new ArrayList<>();
        AtomicInteger responses = new AtomicInteger();
        AgentModel model = new AgentModel() {
            @Override
            public String id() {
                return "cache-scope-model";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.minimal();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                observedScopes.add(context.promptCacheScope().orElseThrow());
                int response = responses.incrementAndGet();
                return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                                "response-" + response), "done " + response, List.of())));
            }
        };
        Agent agent = Agent.builder().id("cache-scope-agent").instructions("Answer").model(model).build();

        try (SessionAgentRunner runner =
                new SessionAgentRunner(sessionId, new InMemorySessionStore(), AgentRunnerOptions.defaults())) {
            assertThat(runner.run(agent, AgentRequest.text("first")).termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(runner.run(agent, AgentRequest.text("second")).termination()).isEqualTo(RunTermination.COMPLETED);
        }

        assertThat(observedScopes).containsExactly(sessionId.value(), sessionId.value());
    }
}
