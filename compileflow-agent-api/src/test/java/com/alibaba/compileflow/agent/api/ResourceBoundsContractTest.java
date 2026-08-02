package com.alibaba.compileflow.agent.api;

import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.ToolCallId;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.model.AgentModel;
import com.alibaba.compileflow.agent.api.model.ModelCallContext;
import com.alibaba.compileflow.agent.api.model.ModelCapabilities;
import com.alibaba.compileflow.agent.api.model.ModelRequest;
import com.alibaba.compileflow.agent.api.model.ModelResponse;
import com.alibaba.compileflow.agent.api.model.ModelStreamEvent;
import com.alibaba.compileflow.agent.api.runtime.AgentRequest;
import com.alibaba.compileflow.agent.api.tool.ToolCall;
import com.alibaba.compileflow.agent.api.tool.ToolResult;
import com.alibaba.compileflow.agent.api.tool.ToolSpec;
import com.alibaba.compileflow.agent.api.tool.Effects;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ResourceBoundsContractTest {

    @Test
    void runBudgetRejectsConfigurationThatWouldMakeLocalStateUnbounded() {
        assertThatThrownBy(() -> RunBudget.builder()
                .maxProviderTurns(4_097)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxProviderTurns");
        assertThatThrownBy(() -> RunBudget.builder()
                .maxEvents(10_001)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxEvents");
        assertThatThrownBy(() -> RunBudget.builder()
                .maxDuration(Duration.ofDays(8))
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxDuration");
        assertThatThrownBy(() -> RunBudget.builder()
                .maxCost(new BigDecimal("0.0000000000000000001"))
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxCost");
    }

    @Test
    void providerMessagesHaveAHardToolCallShapeLimit() {
        ToolCall call = new ToolCall(
                ToolCallId.of("call_1"), "lookup", "{}");

        assertThatThrownBy(() -> AgentMessage.assistant(
                MessageId.of("message_1"),
                "",
                Collections.nCopies(4_097, call)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at most 4096 calls");
    }

    @Test
    void oneRequestCannotBypassInputBoundsWithAnUnboundedList() {
        AgentMessage message = AgentMessage.user(
                MessageId.of("message_1"), "hello");

        assertThatThrownBy(() -> new AgentRequest(
                Collections.nCopies(4_097, message),
                Optional.empty(),
                Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at most 4096 messages");
    }

    @Test
    void oneAgentDefinitionCannotExposeAnUnboundedToolList() {
        Tool tool = Tool.builder("lookup")
                .description("Look up an order")
                .synchronous((invocation, context) ->
                        ToolResult.success("unused"))
                .build();

        assertThatThrownBy(() -> Agent.builder()
                .id("oversized-agent")
                .instructions("Use tools")
                .model(toolCallingModel())
                .tools(Collections.nCopies(4_097, tool))
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at most 4096 tools");
    }

    @Test
    void oneToolCannotDeclareAnUnboundedCapabilitySet() {
        Set<String> capabilities = IntStream.range(0, 257)
                .mapToObj(index -> "capability." + index)
                .collect(Collectors.toSet());

        assertThatThrownBy(() -> new ToolSpec(
                "lookup",
                "Look up an order",
                "{\"type\":\"object\"}",
                Effects.pure(),
                capabilities,
                Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("requiredCapabilities");
    }

    private static AgentModel toolCallingModel() {
        return new AgentModel() {
            @Override
            public String id() {
                return "tool-model";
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
                return CompletableFuture.failedFuture(
                        new AssertionError("model must not run"));
            }
        };
    }
}
