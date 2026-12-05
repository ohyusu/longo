package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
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
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.core.AgentRunners;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class AgentLoopObservationBoundaryTest {
    private static final ModelUsage REPORTED = new ModelUsage(17, 3, new BigDecimal("0.12"));

    @Test
    void nonStreamOutputRejectionRetainsObservedUsage() throws Exception {
        assertReportedUsage(false);
    }

    @Test
    void streamOutputRejectionRetainsObservedUsage() throws Exception {
        assertReportedUsage(true);
    }

    private void assertReportedUsage(boolean streamed) throws Exception {
        AgentModel model = new AgentModel() {
            @Override
            public String id() {
                return "observed-usage-model";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.minimal();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                String text = "x".repeat(100);
                if (streamed) {
                    sink.accept(new ModelStreamEvent.OutputTextDelta(text));
                }
                return CompletableFuture.completedFuture(
                        new ModelResponse(AgentMessage.assistant(MessageId.of("answer"), text, List.of()),
                                Optional.of("provider-response"), ModelResponseStatus.COMPLETE, "stop", REPORTED,
                                Map.of()));
            }
        };
        Agent agent = Agent.builder().id("observed-usage").instructions("Answer").model(model).build();
        try (var runner = AgentRunners.create()) {
            AgentResult result = runner
                .start(agent, AgentRequest.text("go").withLimits(RunLimits.builder().maxOutputCharacters(10).build()))
                .result()
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);
            assertThat(result.termination()).isEqualTo(RunTermination.LIMIT_REACHED);
            assertThat(result.usage()).isEqualTo(REPORTED);
            assertThat(result.messages()).noneMatch(message -> message.role() == MessageRole.ASSISTANT);
        }
    }

    @Test
    void hostInterruptionAfterWriteDispatchRetainsUnknownEffect() throws Exception {
        AtomicReference<Thread> worker = new AtomicReference<>();
        ExecutorService executor = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "observation-boundary-test");
            worker.set(thread);
            return thread;
        });
        CountDownLatch dispatched = new CountDownLatch(1);
        AtomicInteger writes = new AtomicInteger();
        AtomicInteger modelCalls = new AtomicInteger();
        CompletableFuture<ToolResult> unacknowledged = new CompletableFuture<>();
        Tool tool = Tool
            .builder("write")
            .description("Record one external effect")
            .inputSchema("{\"type\":\"object\"}")
            .effect(EffectKind.WRITE)
            .handler((invocation, context) -> {
                writes.incrementAndGet();
                dispatched.countDown();
                return unacknowledged;
            })
            .build();
        AgentModel model = new AgentModel() {
            @Override
            public String id() {
                return "write-boundary-model";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.toolCallingModel();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                modelCalls.incrementAndGet();
                return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                                "proposal"), "", List.of(new ToolCall(ToolCallId.of("call-1"), "write", "{}")))));
            }
        };
        Agent agent = Agent.builder().id("write-boundary").instructions("Execute").model(model).tool(tool).build();
        try (var runner = AgentRunners.create(AgentRunnerOptions.builder().executor(executor).build())) {
            var handle = runner.start(agent, AgentRequest.text("go"));
            assertThat(dispatched.await(5, TimeUnit.SECONDS)).isTrue();
            worker.get().interrupt();
            AgentResult result = handle.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(writes).hasValue(1);
            assertThat(modelCalls).hasValue(1);
            assertThat(result.termination()).isEqualTo(RunTermination.TOOL_OUTCOME_UNKNOWN);
            var fact = result
                .messages()
                .stream()
                .filter(message -> message.role() == MessageRole.TOOL)
                .findFirst()
                .orElseThrow()
                .toolResult()
                .orElseThrow();
            assertThat(fact.outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
        } finally {
            executor.shutdownNow();
        }
    }
}
