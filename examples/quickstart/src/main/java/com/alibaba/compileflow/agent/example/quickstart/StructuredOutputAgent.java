package com.alibaba.compileflow.agent.example.quickstart;

import com.alibaba.compileflow.agent.api.Agent;
import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.model.AgentModel;
import com.alibaba.compileflow.agent.api.model.JsonOutputSchema;
import com.alibaba.compileflow.agent.api.model.ModelCallContext;
import com.alibaba.compileflow.agent.api.model.ModelCapabilities;
import com.alibaba.compileflow.agent.api.model.ModelRequest;
import com.alibaba.compileflow.agent.api.model.ModelResponse;
import com.alibaba.compileflow.agent.api.model.ModelStreamEvent;
import com.alibaba.compileflow.agent.api.runtime.AgentRequest;
import com.alibaba.compileflow.agent.api.runtime.AgentResult;
import com.alibaba.compileflow.agent.core.AgentRunners;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/** Native structured-output contract plus independent local validation. */
public final class StructuredOutputAgent {

    private StructuredOutputAgent() {
    }

    public static AgentResult run() {
        JsonOutputSchema schema = new JsonOutputSchema(
                "classification",
                "A stable classification contract",
                """
                        {"type":"object",
                         "properties":{"label":{"enum":["POSITIVE","NEGATIVE"]}},
                         "required":["label"],"additionalProperties":false}
                        """);
        var agent = Agent.builder()
                .id("structured-output")
                .instructions("Classify the input.")
                .model(new StructuredModelAdapter())
                .outputSchema(schema)
                .build();
        try (var runner = AgentRunners.local()) {
            return runner.run(
                    agent, AgentRequest.text("This is excellent"));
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
        public CompletionStage<ModelResponse> generate(
                ModelRequest request,
                ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            if (request.outputSchema().isEmpty()) {
                return CompletableFuture.failedFuture(
                        new IllegalArgumentException("Missing output schema"));
            }
            return CompletableFuture.completedFuture(ModelResponse.completed(
                    AgentMessage.assistant(
                            MessageId.of("structured_answer"),
                            "{\"label\":\"POSITIVE\"}",
                            List.of())));
        }
    }
}
