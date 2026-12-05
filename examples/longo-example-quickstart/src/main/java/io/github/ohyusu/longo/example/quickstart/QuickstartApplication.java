package io.github.ohyusu.longo.example.quickstart;

import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelUsage;
import java.util.Optional;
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
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.cli.AgentApplication;
import io.github.ohyusu.longo.cli.LongoCli;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Provider-free executable example; replace DemoModel with SpringAiModel.
 */
public final class QuickstartApplication implements AgentApplication {
    @Override
    public Agent agent() {
        return Agent
            .builder()
            .id("order-assistant")
            .version("1.0.0")
            .instructions("Answer order questions using available tools.")
            .model(new DemoModel())
            .tool(Tool
                .builder("lookupOrder")
                .description("Look up an order by ID")
                .inputSchema(
                        """
                                {"type":"object","properties":{"id":{"type":"string"}},
                                 "required":["id"],"additionalProperties":false}
                                """)
                .outputSchema(
                        """
                                {"type":"object","properties":{
                                   "id":{"type":"string"},
                                   "status":{"type":"string"}},
                                 "required":["id","status"],
                                 "additionalProperties":false}
                                """)
                .effect(EffectKind.READ_ONLY)
                .synchronous((invocation, context) -> ToolResult.successStructured("Order A-1 is paid",
                        "{\"id\":\"A-1\",\"status\":\"PAID\"}"))
                .build())
            .build();
    }

    public static void main(String[] args) {
        List<String> arguments = args.length == 0
                ? List.of("run", "--app", QuickstartApplication.class.getName(), "--events",
                        "What is the status of order A-1?")
                : List.of(args);
        int code = new LongoCli(System.out, System.err, QuickstartApplication.class.getClassLoader())
            .execute(arguments);
        if (code != 0) {
            throw new IllegalStateException("Quickstart failed with exit code " + code);
        }
    }

    private static final class DemoModel implements AgentModel {
        private final AtomicInteger calls = new AtomicInteger();

        @Override
        public String id() {
            return "demo-model";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.toolCallingModel();
        }

        @Override
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            // Allocate identities per call; the current request determines the tool-loop phase.
            int call = calls.incrementAndGet();
            if (request.messages().isEmpty()
                    || request.messages().get(request.messages().size() - 1).role() != MessageRole.TOOL) {
                return CompletableFuture.completedFuture(
                        new ModelResponse(AgentMessage.assistant(MessageId.of("demo_assistant_" + call), "",
                                        List.of(
                                                new ToolCall(ToolCallId.of("demo_call_" + call), "lookupOrder",
                                                        "{\"id\":\"A-1\"}"))), Optional.of("demo_response_" + call),
                                ModelResponseStatus.COMPLETE, "tool_calls",
                                ModelUsage.zero(), Map.of()));
            }
            String toolResult = request
                .messages()
                .stream()
                .filter(message -> message.role() == MessageRole.TOOL)
                .reduce((first, second) -> second)
                .orElseThrow()
                .toolResultPayload()
                .orElseThrow()
                .structuredJson()
                .orElseThrow();
            String answer = toolResult.contains("PAID") ? "Order A-1 is paid." : "Order status is unavailable.";
            eventSink.accept(new ModelStreamEvent.OutputTextDelta(answer));
            return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                            "demo_assistant_" + call), answer, List.of())));
        }
    }
}
