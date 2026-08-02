package com.alibaba.compileflow.agent.example.quickstart;

import com.alibaba.compileflow.agent.api.Agent;
import com.alibaba.compileflow.agent.api.Tool;
import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.ToolCallId;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.message.MessageRole;
import com.alibaba.compileflow.agent.api.model.AgentModel;
import com.alibaba.compileflow.agent.api.model.ModelCallContext;
import com.alibaba.compileflow.agent.api.model.ModelCapabilities;
import com.alibaba.compileflow.agent.api.model.ModelRequest;
import com.alibaba.compileflow.agent.api.model.ModelResponse;
import com.alibaba.compileflow.agent.api.model.ModelStreamEvent;
import com.alibaba.compileflow.agent.api.tool.Effects;
import com.alibaba.compileflow.agent.api.tool.ToolCall;
import com.alibaba.compileflow.agent.api.tool.ToolResult;
import com.alibaba.compileflow.agent.cli.AgentApplication;
import com.alibaba.compileflow.agent.cli.CompileFlowAgentCli;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Provider-free executable example; replace DemoModel with SpringAiModel. */
public final class QuickstartApplication implements AgentApplication {

    @Override
    public Agent agent() {
        return Agent.builder()
                .id("order-assistant")
                .version("1.0.0")
                .instructions("Answer order questions using available tools.")
                .model(new DemoModel())
                .tool(Tool.builder("lookupOrder")
                        .description("Look up an order by ID")
                        .inputSchema("""
                                {"type":"object","properties":{"id":{"type":"string"}},
                                 "required":["id"],"additionalProperties":false}
                                """)
                        .outputSchema("""
                                {"type":"object","properties":{
                                   "id":{"type":"string"},
                                   "status":{"type":"string"}},
                                 "required":["id","status"],
                                 "additionalProperties":false}
                                """)
                        .effect(Effects.recordedRead())
                        .synchronous((invocation, context) ->
                                ToolResult.successStructured(
                                        "Order A-1 is paid",
                                        "{\"id\":\"A-1\",\"status\":\"PAID\"}"))
                        .build())
                .build();
    }

    public static void main(String[] args) {
        List<String> arguments = args.length == 0
                ? List.of(
                "run",
                "--app",
                QuickstartApplication.class.getName(),
                "--events",
                "What is the status of order A-1?")
                : List.of(args);
        int code = new CompileFlowAgentCli(
                System.out,
                System.err,
                QuickstartApplication.class.getClassLoader())
                .execute(arguments);
        if (code != 0) {
            throw new IllegalStateException(
                    "Quickstart failed with exit code " + code);
        }
    }

    private static final class DemoModel implements AgentModel {

        private final AtomicInteger turns = new AtomicInteger();

        @Override
        public String id() {
            return "demo-model";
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
            if (turns.incrementAndGet() == 1) {
                return CompletableFuture.completedFuture(new ModelResponse(
                        AgentMessage.assistant(
                                MessageId.of("demo_assistant_1"),
                                "",
                                List.of(new ToolCall(
                                        ToolCallId.of("demo_call_1"),
                                        "lookupOrder",
                                        "{\"id\":\"A-1\"}"))),
                        java.util.Optional.of("demo_response_1"),
                        "tool_calls",
                        com.alibaba.compileflow.agent.api.model.ModelUsage.zero(),
                        Map.of()));
            }
            String toolResult = request.messages().stream()
                    .filter(message -> message.role() == MessageRole.TOOL)
                    .reduce((first, second) -> second)
                    .orElseThrow()
                    .structuredJson()
                    .orElseThrow();
            String answer = toolResult.contains("PAID")
                    ? "Order A-1 is paid."
                    : "Order status is unavailable.";
            eventSink.accept(new ModelStreamEvent.OutputTextDelta(answer));
            return CompletableFuture.completedFuture(
                    ModelResponse.completed(AgentMessage.assistant(
                            MessageId.of("demo_assistant_2"),
                            answer,
                            List.of())));
        }
    }
}
