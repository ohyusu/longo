package io.github.ohyusu.longo.harness;

import java.util.function.Function;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.step.HarnessStepMaterializer;
import io.github.ohyusu.longo.harness.tool.ToolProvider;
import io.github.ohyusu.longo.harness.tool.ToolExposurePolicy;
import io.github.ohyusu.longo.harness.model.StepModelSelector;
import io.github.ohyusu.longo.harness.model.ResolvedModel;
import io.github.ohyusu.longo.harness.model.ModelSelectionContext;
import io.github.ohyusu.longo.harness.model.ModelOptionsContributor;
import io.github.ohyusu.longo.harness.context.ContextItem;
import io.github.ohyusu.longo.harness.context.ContextContributor;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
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
import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.core.interpreter.RunStepBinding;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HarnessAgentRunnerTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void stepMaterializationPreservesRunCancellation(boolean cancelledBeforeStart) {
        var cancelled = new AtomicBoolean(cancelledBeforeStart);
        var contribution = new CompletableFuture<List<ContextItem>>();
        var harness = AgentHarness.builder().contextContributor(new ContextContributor() {
            @Override
            public ContributionIdentity identity() { return ContributionIdentity.of("pending-context", "1"); }

            @Override
            public CompletionStage<List<ContextItem>> contribute(HarnessStepContext context) { return contribution; }
        }).build();
        var agent = Agent.builder().id("cancelled-step").instructions("Answer the request")
                .model(textModel("unused-model", request -> { throw new AssertionError("Model was dispatched"); }))
                .build();
        var request = AgentRequest.text("question");
        var step = new HarnessStepMaterializer(harness, Optional.empty()).materialize(agent, request, RunId.of("run"),
                TurnId.of("step"), 1, request.messages(), ModelUsage.zero(), Instant.MAX, cancelled::get)
                .toCompletableFuture();
        if (!cancelledBeforeStart) {
            assertThat(step).isNotDone();
            cancelled.set(true);
            contribution.complete(List.of());
        }
        assertThatThrownBy(step::join).hasCauseInstanceOf(AgentCancellationException.class);
    }

    @Test
    void freezesFreshContextAndExactToolsForEveryCausalStep() {
        String instructions = " \tUse the dynamic tool\r\n";
        AtomicInteger contextSteps = new AtomicInteger();
        AtomicInteger toolSteps = new AtomicInteger();
        AtomicInteger toolDispatches = new AtomicInteger();
        ContextContributor context = new ContextContributor() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("context", "1");
            }

            @Override
            public CompletionStage<List<ContextItem>> contribute(HarnessStepContext step) {
                assertThat(step.conversation()).noneMatch(message -> message.role() == MessageRole.CONTEXT);
                int number = contextSteps.incrementAndGet();
                assertThat(step.providerTurnNumber()).isEqualTo(number);
                assertThat(step.cumulativeUsage().inputTokens()).isEqualTo(number == 1 ? 0 : 12);
                return CompletableFuture.completedFuture(List.of(ContextItem
                    .builder("context-" + number, "step context " + number, Instant.now())
                    .build()));
            }
        };
        Tool dynamic = new Tool(ToolSpec
            .builder("dynamic")
            .description("Dynamic tool")
            .inputSchema("{\"type\":\"object\"}")
            .build(), EffectKind.READ_ONLY, Duration.ofSeconds(5), (invocation, execution) -> {
            toolDispatches.incrementAndGet();
            return CompletableFuture.completedFuture(ToolResult.success("dynamic result"));
        });
        ToolProvider tools = new ToolProvider() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("tools", "1");
            }

            @Override
            public CompletionStage<List<Tool>> tools(HarnessStepContext context) {
                toolSteps.incrementAndGet();
                return CompletableFuture.completedFuture(List.of(dynamic));
            }
        };
        AtomicInteger modelTurns = new AtomicInteger();
        AgentModel model = new AgentModel() {
            @Override
            public String id() {
                return "model";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.toolCallingModel();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                int turn = modelTurns.incrementAndGet();
                assertThat(request.messages().get(0).role()).isEqualTo(MessageRole.SYSTEM);
                assertThat(request.messages().get(0).requireTextOnly()).isEqualTo(instructions);
                assertThat(request.tools())
                    .extracting(tool -> tool.name())
                    .containsExactly("dynamic");
                assertThat(request.messages().get(request.messages().size() - 1).role()).isEqualTo(MessageRole.CONTEXT);
                assertThat(request.messages().get(request.messages().size() - 1).requireTextOnly()).isEqualTo(
                        "step context " + turn);
                if (turn == 1) {
                    ToolCall call = new ToolCall(ToolCallId.of("dynamic-call"), "dynamic", "{}");
                    return CompletableFuture.completedFuture(
                            new ModelResponse(AgentMessage.assistant(MessageId.of("tool-intent"), "", List.of(call)),
                                    Optional.of("provider-tool-intent"), ModelResponseStatus.COMPLETE, "tool_calls",
                                    ModelUsage.tokens(12, 3), Map.of()));
                }
                return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                                "final"), "done", List.of())));
            }
        };
        Agent agent = Agent.builder().id("dynamic-agent").instructions(instructions).model(model).build();

        RunStepBinding binding = new HarnessStepMaterializer(AgentHarness.builder().build(), Optional.empty())
            .materialize(agent, AgentRequest.text("run"), RunId.of("instructions-run"), TurnId.of("instructions-turn"), 1, List.of(AgentMessage.system(MessageId.of(
                            "instructions-system"), instructions)), ModelUsage.zero(), Instant.now().plusSeconds(60), () -> false)
            .toCompletableFuture()
            .join();
        assertThat(binding.agent()).isNotSameAs(agent);
        assertThat(binding.agent().instructions()).isEqualTo(instructions);

        AgentHarness harness = AgentHarness.builder().contextContributor(context).toolProvider(tools).build();
        try (HarnessAgentRunner runner = new HarnessAgentRunner(harness, AgentRunnerOptions.defaults())) {
            AgentResult result = runner.run(agent, AgentRequest.text("run"));

            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(result.text()).isEqualTo("done");
            assertThat(modelTurns).hasValue(2);
            assertThat(contextSteps).hasValue(2);
            assertThat(toolSteps).hasValue(2);
            assertThat(toolDispatches).hasValue(1);
            assertThat(result.messages()).noneMatch(message -> message.role() == MessageRole.CONTEXT);
        }
    }

    @Test
    void hiddenToolIsNeitherAdvertisedNorDispatchableInTheBoundStep() {
        AtomicInteger hiddenDispatches = new AtomicInteger();
        Tool hidden = new Tool(ToolSpec
            .builder("hidden")
            .description("Hidden exact tool")
            .inputSchema("{\"type\":\"object\"}")
            .build(), EffectKind.READ_ONLY, Duration.ofSeconds(5), (invocation, execution) -> {
            hiddenDispatches.incrementAndGet();
            return CompletableFuture.completedFuture(ToolResult.success("must not execute"));
        });
        AtomicInteger modelTurns = new AtomicInteger();
        AgentModel model = new AgentModel() {
            @Override
            public String id() {
                return "adversarial-model";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.toolCallingModel();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                assertThat(request.tools()).isEmpty();
                if (modelTurns.incrementAndGet() == 1) {
                    return CompletableFuture.completedFuture(
                            new ModelResponse(AgentMessage.assistant(MessageId.of("hidden-intent"), "",
                                            List.of(new ToolCall(ToolCallId.of("hidden-call"), "hidden", "{}"))),
                                    Optional.of("hidden-intent"), ModelResponseStatus.COMPLETE, "tool_calls",
                                    ModelUsage.zero(), Map.of()));
                }
                assertThat(request.messages())
                    .filteredOn(message -> message.role() == MessageRole.TOOL)
                    .singleElement()
                    .satisfies(message -> assertThat(message.toolResultPayload().orElseThrow().requireTextOnly())
                        .contains("not available"));
                return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                                "hidden-final"), "done", List.of())));
            }
        };
        Agent agent =
                Agent
            .builder()
            .id("hidden-agent")
            .instructions("Attempt hidden tool")
            .model(model)
            .tool(hidden)
            .build();
        ToolExposurePolicy hideAll = new ToolExposurePolicy() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("hide-all", "1");
            }

            @Override
            public CompletionStage<Set<String>> exposedToolNames(List<ToolSpec> tools, HarnessStepContext context) {
                return CompletableFuture.completedFuture(Set.of());
            }
        };

        AgentHarness harness = AgentHarness.builder().toolExposurePolicy(hideAll).build();
        try (HarnessAgentRunner runner = new HarnessAgentRunner(harness, AgentRunnerOptions.defaults())) {
            AgentResult result = runner.run(agent, AgentRequest.text("run"));

            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(hiddenDispatches).hasValue(0);
            assertThat(modelTurns).hasValue(2);
        }
    }

    @Test
    void runnerDispatchesOnlyTheModelFrozenInTheStepSnapshot() {
        AtomicInteger baseCalls = new AtomicInteger();
        AtomicInteger selectedCalls = new AtomicInteger();
        AgentModel base = textModel("base", request -> {
            baseCalls.incrementAndGet();
            throw new AssertionError("base Model must not be dispatched");
        });
        AgentModel selectedAdapter = textModel("selected", request -> {
            selectedCalls.incrementAndGet();
            assertThat(request.options()).containsEntry("reasoning", "high").containsEntry("temperature", 0.1);
            return ModelResponse.completed(AgentMessage.assistant(MessageId.of("selected-final"), "selected answer",
                    List.of()));
        });
        ResolvedModel selected = new ResolvedModel(ContributionIdentity.of("approved.selected", "1"), selectedAdapter);
        StepModelSelector selector = new StepModelSelector() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("select-approved", "1");
            }

            @Override
            public CompletionStage<ContributionIdentity> select(ModelSelectionContext context) {
                return CompletableFuture.completedFuture(selected.provider());
            }
        };
        ModelOptionsContributor sampling = new ModelOptionsContributor() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("sampling", "1");
            }

            @Override
            public CompletionStage<Map<String, Object>> contribute(ResolvedModel model,
                    Map<String, Object> lockedOptions, HarnessStepContext context) {
                return CompletableFuture.completedFuture(Map.of("temperature", 0.1));
            }
        };
        Agent agent = Agent
            .builder()
            .id("selected-model-agent")
            .instructions("Answer")
            .model(base)
            .modelOptions(Map.of("reasoning", "high"))
            .build();

        AgentHarness harness = AgentHarness
            .builder()
            .modelCandidate(selected)
            .modelSelector(selector)
            .modelOptionsContributor(sampling)
            .build();
        try (HarnessAgentRunner runner = new HarnessAgentRunner(harness, AgentRunnerOptions.defaults())) {
            AgentResult result = runner.run(agent, AgentRequest.text("run"));

            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(result.text()).isEqualTo("selected answer");
            assertThat(baseCalls).hasValue(0);
            assertThat(selectedCalls).hasValue(1);
        }
    }

    private static AgentModel textModel(String id, Function<ModelRequest, ModelResponse> generate) {
        return new AgentModel() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.minimal();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                return CompletableFuture.completedFuture(generate.apply(request));
            }
        };
    }
}
