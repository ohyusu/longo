package com.alibaba.compileflow.agent.example.quickstart;

import com.alibaba.compileflow.agent.api.Agent;
import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.model.AgentModel;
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

/** Smallest provider-neutral text agent: one agent, one request, one result. */
public final class MinimalTextAgent {

    private MinimalTextAgent() {
    }

    public static AgentResult run() {
        Agent agent = Agent.builder()
                .id("minimal-text")
                .instructions("Answer concisely.")
                .model(new TextModelAdapter())
                .build();
        try (var runner = AgentRunners.local()) {
            return runner.run(agent, AgentRequest.text("hello"));
        }
    }

    public static void main(String[] args) {
        System.out.println(run().text());
    }

    /** Replace this class with any vendor adapter implementing the same SPI. */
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
        public CompletionStage<ModelResponse> generate(
                ModelRequest request,
                ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            return CompletableFuture.completedFuture(ModelResponse.completed(
                    AgentMessage.assistant(
                            MessageId.of("minimal_answer"),
                            "Hello from CompileFlow Agent.",
                            List.of())));
        }
    }
}
