package io.github.ohyusu.longo.example.quickstart;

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
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.core.AgentRunners;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/**
 * Smallest provider-neutral text agent: one agent, one request, one result.
 */
public final class MinimalTextAgent {
    private MinimalTextAgent() {
    }

    public static AgentResult run() {
        Agent agent =
                Agent
            .builder()
            .id("minimal-text")
            .instructions("Answer concisely.")
            .model(new TextModelAdapter())
            .build();
        try (var runner = AgentRunners.create()) {
            return runner.run(agent, AgentRequest.text("hello"));
        }
    }

    public static void main(String[] args) {
        System.out.println(run().text());
    }

    /**
     * Replace this class with any vendor adapter implementing the same SPI.
     */
    public static final class TextModelAdapter implements AgentModel {
        @Override
        public String id() {
            return "example:text-adapter";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.minimal();
        }

        @Override
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                            "minimal_answer"), "Hello from Longo.", List.of())));
        }
    }
}
