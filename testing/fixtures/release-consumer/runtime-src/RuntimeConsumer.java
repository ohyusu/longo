package org.example;

import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.core.AgentRunners;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

public final class RuntimeConsumer {

    private RuntimeConsumer() {
    }

    public static void main(String[] args) {
        TwoTurnModel model = new TwoTurnModel();
        AtomicInteger toolExecutions = new AtomicInteger();
        Agent agent = Agent.builder()
                .id("minimal-release-consumer")
                .instructions("Call ping once, then return the final answer.")
                .model(model)
                .tool(Tool.builder("ping")
                        .description("Return a deterministic response")
                        .effect(EffectKind.READ_ONLY)
                        .synchronous((invocation, context) -> {
                            toolExecutions.incrementAndGet();
                            return ToolResult.success("pong");
                        })
                        .build())
                .build();

        try (var runner = AgentRunners.create()) {
            var result = runner.run(agent, AgentRequest.text("run"));
            if (result.termination() != RunTermination.COMPLETED
                    || !result.text().equals("release-consumer-ok")
                    || model.turns() != 2
                    || toolExecutions.get() != 1) {
                throw new IllegalStateException(
                        "Minimal staged consumer did not complete one tool loop");
            }
        }
        System.out.println(
                "Minimal release consumer verified: dependencies=api,core owned-tool-loop=1");
    }

    private static final class TwoTurnModel implements AgentModel {

        private final AtomicInteger turns = new AtomicInteger();

        @Override
        public String id() {
            return "minimal-release-consumer-model";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.toolCallingModel();
        }

        @Override
        public CompletionStage<ModelResponse> generate(
                ModelRequest request,
                ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            int turn = turns.incrementAndGet();
            if (turn == 1) {
                return CompletableFuture.completedFuture(new ModelResponse(
                        AgentMessage.assistant(
                                MessageId.of("minimal_consumer_tool_request"),
                                "",
                                List.of(new ToolCall(
                                        ToolCallId.of("minimal_consumer_call"),
                                        "ping",
                                        "{}"))),
                        Optional.empty(),
                        ModelResponseStatus.COMPLETE,
                        "tool_calls",
                        ModelUsage.unreported(),
                        Map.of()));
            }
            boolean observedToolResult = request.messages().stream()
                    .anyMatch(message -> message.role() == MessageRole.TOOL
                            && message.toolResultPayload().orElseThrow().requireTextOnly().equals("pong"));
            if (!observedToolResult) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException("Tool result was not observed"));
            }
            return CompletableFuture.completedFuture(
                    ModelResponse.completed(AgentMessage.assistant(
                            MessageId.of("minimal_consumer_answer"),
                            "release-consumer-ok",
                            List.of())));
        }

        private int turns() {
            return turns.get();
        }
    }
}
