package io.github.ohyusu.longo.core.interpreter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class MalformedModelBoundaryTest {
    @Test
    void missingCompletionStageDoesNotProveNoProviderEffect() throws Exception {
        assertUnknownAfterEntry(false);
    }

    @Test
    void missingTerminalResponseDoesNotProveNoProviderEffect() throws Exception {
        assertUnknownAfterEntry(true);
    }

    private static void assertUnknownAfterEntry(boolean completedStage) throws Exception {
        var providerEntries = new AtomicInteger();
        AgentModel model = new AgentModel() {
            @Override
            public String id() {
                return "malformed-boundary";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.toolCallingModel();
            }

            @Override
            public CompletionStage<ModelResponse> generate(
                    ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink) {
                providerEntries.incrementAndGet();
                return completedStage ? CompletableFuture.completedFuture(null) : null;
            }
        };
        Agent agent = Agent.builder().id("malformed-boundary").instructions("test").model(model).build();
        try (var runner = new AgentLoopRunner(AgentRunnerOptions.defaults())) {
            var result = runner.start(agent, AgentRequest.text("input"))
                    .result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(1, providerEntries.get());
            assertEquals(RunTermination.MODEL_OUTCOME_UNKNOWN, result.termination());
            assertFalse(result.usage().complete());
        }
    }
}
