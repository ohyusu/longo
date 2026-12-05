package io.github.ohyusu.longo.example.quickstart;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.JsonOutputSchema;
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
 * Native structured-output contract plus independent local validation.
 */
public final class StructuredOutputAgent {
    private StructuredOutputAgent() {
    }

    public static AgentResult run() {
        JsonOutputSchema schema = new JsonOutputSchema("classification", "A stable classification contract",
                """
                        {"type":"object",
                         "properties":{"label":{"enum":["POSITIVE","NEGATIVE"]}},
                         "required":["label"],"additionalProperties":false}
                        """);
        var agent = Agent
            .builder()
            .id("structured-output")
            .instructions("Classify the input.")
            .model(new StructuredModelAdapter())
            .outputSchema(schema)
            .build();
        try (var runner = AgentRunners.create()) {
            return runner.run(agent, AgentRequest.text("This is excellent"));
        }
    }

    public static void main(String[] args) {
        System.out.println(run().structuredOutput().orElseThrow().json());
    }

    private static final class StructuredModelAdapter implements AgentModel {
        @Override
        public String id() {
            return "example:structured";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.structuredOutputModel();
        }

        @Override
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            if (request.outputSchema().isEmpty()) {
                return CompletableFuture.failedFuture(new IllegalArgumentException("Missing output schema"));
            }
            return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                            "structured_answer"), "{\"label\":\"POSITIVE\"}", List.of())));
        }
    }
}
