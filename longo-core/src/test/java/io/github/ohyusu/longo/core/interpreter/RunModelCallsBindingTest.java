package io.github.ohyusu.longo.core.interpreter;

import static org.junit.jupiter.api.Assertions.*;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class RunModelCallsBindingTest {
    @Test
    void copiedOptionsBindTheOriginalScopeAfterOwnerAndObserverBeforeMaterialization() throws Exception {
        var order = new CopyOnWriteArrayList<String>();
        var original = new AtomicReference<RunModelCallScope>();
        var bound = new AtomicReference<RunModelCallScope>();
        Consumer<RunModelCallScope> binding = scope -> {
            assertEquals(List.of("owner", "observer"), order);
            assertSame(original.get(), scope);
            bound.set(scope);
            order.add("binding");
        };
        var options = AgentRunnerOptions.builder().modelCallsBinding(binding).build().toBuilder().build();
        assertSame(binding, options.modelCallsBinding().orElseThrow());
        RunStepMaterializer materializer = (agent, request, run, turn, number, messages, usage, deadline, token) -> {
            assertNotNull(bound.get());
            order.add("materialize");
            return RunStepMaterializer.none().materialize(agent, request, run, turn, number, messages, usage, deadline, token);
        };
        try (var runner = new AgentLoopRunner(options)) {
            var result = runner.start(agent(new AtomicInteger()), AgentRequest.text("go"),
                    (run, deadline, token) -> { order.add("owner"); return CausalCommitter.none(); },
                    materializer, RunControlInboxFactory.inMemory(),
                    scope -> { original.set(scope); order.add("observer"); })
                    .result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunTermination.COMPLETED, result.termination());
            assertEquals(List.of("owner", "observer", "binding", "materialize"), order);
            assertEquals(result.runId(), bound.get().runId());
        }
    }

    @Test
    void bindingFailureStopsBeforeMaterializationAndClosesFurtherAdmission() throws Exception {
        var entries = new AtomicInteger();
        var materializations = new AtomicInteger();
        var bound = new AtomicReference<RunModelCallScope>();
        var options = AgentRunnerOptions.builder().modelCallsBinding(scope -> {
            bound.set(scope);
            throw new IllegalStateException("test binding rejected");
        }).build();
        RunStepMaterializer materializer = (agent, request, run, turn, number, messages, usage, deadline, token) -> {
            materializations.incrementAndGet();
            return RunStepMaterializer.none().materialize(agent, request, run, turn, number, messages, usage, deadline, token);
        };
        try (var runner = new AgentLoopRunner(options)) {
            var result = runner.start(agent(entries), AgentRequest.text("go"), CausalCommitterFactory.none(),
                    materializer, RunControlInboxFactory.inMemory(), ignored -> {})
                    .result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunTermination.INTERNAL_FAILURE, result.termination());
            assertEquals("runtime.unexpected-failure", result.terminalFailure().orElseThrow().reasonCode());
            assertEquals(0, entries.get());
            assertEquals(0, materializations.get());
            assertThrows(RuntimeException.class, () -> bound.get().submit(TurnId.of("after-failure"),
                    model(entries, 7), sideRequest(), Optional.empty(), RunStepAuthority.UNRESTRICTED, ignored -> {}));
            assertEquals(0, entries.get());
        }
    }

    @Test
    void materializationReceivesCompletedSideUsageFromTheOriginalScope() throws Exception {
        var entries = new AtomicInteger();
        var seen = new AtomicReference<ModelUsage>();
        var options = AgentRunnerOptions.builder().modelCallsBinding(scope -> scope.submit(TurnId.of("summary"),
                model(new AtomicInteger(), 7), sideRequest(), Optional.empty(), RunStepAuthority.UNRESTRICTED,
                ignored -> {}).result().toCompletableFuture().orTimeout(5, TimeUnit.SECONDS).join()).build();
        RunStepMaterializer materializer = (agent, request, run, turn, number, messages, usage, deadline, token) -> {
            seen.set(usage);
            return RunStepMaterializer.none().materialize(agent, request, run, turn, number, messages, usage, deadline, token);
        };
        try (var runner = new AgentLoopRunner(options)) {
            var result = runner.start(agent(entries), AgentRequest.text("go"), CausalCommitterFactory.none(),
                    materializer, RunControlInboxFactory.inMemory(), ignored -> {})
                    .result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunTermination.COMPLETED, result.termination());
            assertEquals(7, seen.get().inputTokens());
            assertEquals(1, seen.get().outputTokens());
            assertEquals(12, result.usage().inputTokens());
            assertEquals(2, result.usage().outputTokens());
            assertEquals(1, entries.get());
        }
    }

    @Test
    void ordinaryMaterializationFailureIsNotReclassifiedFromBudgetLikeText() throws Exception {
        var entries = new AtomicInteger();
        RunStepMaterializer materializer = (agent, request, run, turn, number, messages, usage, deadline, token) ->
                CompletableFuture.failedFuture(new RunStepMaterializationException(
                        "harness.test-rejection", "budget.input-tokens",
                        new IllegalStateException("budget.provider-turns")));
        try (var runner = new AgentLoopRunner(AgentRunnerOptions.defaults())) {
            var result = runner.start(agent(entries), AgentRequest.text("go"), CausalCommitterFactory.none(),
                    materializer, RunControlInboxFactory.inMemory(), ignored -> {})
                    .result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunTermination.HOST_FAILURE, result.termination());
            assertEquals("harness.test-rejection", result.terminalFailure().orElseThrow().reasonCode());
            assertEquals(0, entries.get());
        }
    }

    @Test
    void finalizationReceivesAllOriginalRunUsageIncludingSideCalls() throws Exception {
        var seen = new AtomicReference<ModelUsage>();
        var options = AgentRunnerOptions.builder().modelCallsBinding(scope -> scope.submit(TurnId.of("summary"),
                model(new AtomicInteger(), 7), sideRequest(), Optional.empty(), RunStepAuthority.UNRESTRICTED,
                ignored -> {}).result().toCompletableFuture().orTimeout(5, TimeUnit.SECONDS).join())
                .finalizationGate(context -> {
                    seen.set(context.usage());
                    return CompletableFuture.completedFuture(
                            io.github.ohyusu.longo.api.admission.FinalizationDecision.accept());
                }).build();
        try (var runner = new AgentLoopRunner(options)) {
            var result = runner.start(agent(new AtomicInteger()), AgentRequest.text("go"))
                    .result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunTermination.COMPLETED, result.termination());
            assertEquals(12, seen.get().inputTokens());
            assertEquals(2, seen.get().outputTokens());
            assertEquals(result.usage(), seen.get());
        }
    }

    @Test
    void runnerReleasesCompletedScopeAfterItsLastRetainedSideCallSettles() throws Exception {
        var original = new AtomicReference<RunModelCallScope>();
        var sideObservation = new AtomicReference<CompletionStage<ModelResponse>>();
        var pending = new CompletableFuture<ModelResponse>();
        AgentModel sideModel = new AgentModel() {
            public String id() { return "retained-side-model"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) { return pending; }
        };
        var options = AgentRunnerOptions.builder().modelCallsBinding(scope -> {
            original.set(scope);
            sideObservation.set(scope.submit(TurnId.of("summary"), sideModel, sideRequest(), Optional.empty(),
                    RunStepAuthority.UNRESTRICTED, ignored -> {}).result());
        }).build();
        // This worker binds the side observation before it can dispatch the main
        // call. Completing pending below therefore delivers the whole original
        // completion chain on this test thread, without GC or scheduling polls.
        var boundaries = Executors.newSingleThreadExecutor();
        try (var runner = new AgentLoopRunner(options, CausalCommitterFactory.none(), boundaries)) {
            var result = runner.start(agent(new AtomicInteger()), AgentRequest.text("go"))
                    .result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunTermination.COMPLETED, result.termination());
            assertFalse(sideObservation.get().toCompletableFuture().isDone());
            var owner = AgentLoopRunner.class.getDeclaredField("lifecycle");
            owner.setAccessible(true);
            var registry = AgentLoopLifecycle.class.getDeclaredField("modelScopes");
            registry.setAccessible(true);
            var retained = (Map<?, ?>) registry.get(owner.get(runner));
            assertTrue(retained.containsValue(original.get()));
            assertFalse(original.get().settlement().toCompletableFuture().isDone());

            pending.complete(ModelResponse.completed(AgentMessage.assistant(
                    MessageId.of("retained-side-answer"), "summary", List.of())));
            sideObservation.get().toCompletableFuture().get(5, TimeUnit.SECONDS);
            original.get().settlement().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertTrue(retained.isEmpty(),
                    "A live runner must release a closed scope after every original call has settled");
        } finally {
            pending.completeExceptionally(new IllegalStateException("test cleanup"));
            boundaries.shutdownNow();
        }
    }

    @Test
    void terminalTokenProjectionDoesNotExpandOrReencodeOriginalCostValues() throws Exception {
        BigDecimal cost = new BigDecimal("1E-8192");
        AgentModel exactCost = new AgentModel() {
            public String id() { return "exact-cost-model"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
            public java.util.concurrent.CompletionStage<ModelResponse> generate(ModelRequest request,
                    ModelCallContext context, Consumer<ModelStreamEvent> sink) {
                return CompletableFuture.completedFuture(new ModelResponse(
                        AgentMessage.assistant(MessageId.of("exact-cost-answer"), "done", List.of()), Optional.empty(),
                        ModelResponseStatus.COMPLETE, "stop", new ModelUsage(1, 1, cost), Map.of()));
            }
        };
        try (var runner = new AgentLoopRunner(AgentRunnerOptions.defaults())) {
            var result = runner.start(Agent.builder().id("exact-cost-agent").instructions("Answer").model(exactCost).build(),
                    AgentRequest.text("go")).result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunTermination.COMPLETED, result.termination());
            assertEquals(cost, result.usage().cost());
            assertTrue(result.usage().costReported());
        }
    }

    private static Agent agent(AtomicInteger entries) {
        return Agent.builder().id("model-binding-contract").instructions("Answer").model(model(entries, 5)).build();
    }

    private static ModelRequest sideRequest() {
        return new ModelRequest(List.of(AgentMessage.user(MessageId.of("summary-input"), "Summarize")), List.of(), Map.of());
    }

    private static AgentModel model(AtomicInteger entries, long input) {
        return new AgentModel() {
            public String id() { return "binding-test-model"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
            public java.util.concurrent.CompletionStage<ModelResponse> generate(ModelRequest request,
                    ModelCallContext context, Consumer<ModelStreamEvent> sink) {
                entries.incrementAndGet();
                return CompletableFuture.completedFuture(new ModelResponse(
                        AgentMessage.assistant(MessageId.of("answer-" + input), "done", List.of()), Optional.empty(),
                        ModelResponseStatus.COMPLETE, "stop", new ModelUsage(input, 1, BigDecimal.ZERO), Map.of()));
            }
        };
    }
}
