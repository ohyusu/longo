package io.github.ohyusu.longo.producthost.context;

import static org.junit.jupiter.api.Assertions.*;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelTool;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.core.interpreter.RunModelCallScope;
import io.github.ohyusu.longo.core.interpreter.RunStepAuthority;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgentRunner;
import io.github.ohyusu.longo.producthost.provider.ProductProviderTelemetryModel;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class ProductCompactionModelTest {
    @Test
    void requiresOneExplicitBindingAndKeepsTheFixedModelInStatelessHarness() throws Exception {
        var entries = new AtomicInteger();
        var delegate = model((request, context) -> {
            entries.incrementAndGet();
            return CompletableFuture.completedFuture(answer("summary", 7, 3));
        });
        var bridge = new ProductCompactionModel(delegate, RunStepAuthority.UNRESTRICTED);
        assertSame(delegate.capabilities(), bridge.capabilities());
        assertEquals(delegate.id(), bridge.id());
        failed(bridge.generate(request(), new ModelCallContext(RunId.of("unbound"),
                TurnId.of("summary"), Instant.now().plusSeconds(30), () -> false), ignored -> {}));
        assertEquals(0, entries.get());
        try (var run = new ScopeRun(bridge)) {
            assertThrows(IllegalStateException.class, () -> bridge.bind(run.scope));
            var actual = bridge.generate(request(), run.context("summary"), ignored -> {})
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals("summary", actual.message().requireTextOnly());
            assertEquals(1, entries.get());
            var result = run.finish();
            assertEquals(RunTermination.COMPLETED, result.termination());
            assertEquals(12, result.usage().inputTokens());
            assertEquals(5, result.usage().outputTokens());
        }
    }

    @Test
    void rejectsMismatchedRunDeadlineLimitsPhysicalContextsAndNonSummaryRequests() throws Exception {
        var entries = new AtomicInteger();
        var bridge = new ProductCompactionModel(model((request, context) -> {
            entries.incrementAndGet();
            return CompletableFuture.completedFuture(answer("summary", 7, 3));
        }), RunStepAuthority.UNRESTRICTED);
        try (var run = new ScopeRun(bridge)) {
            var exact = run.context("summary");
            List<ModelCallContext> invalid = List.of(
                    new ModelCallContext(RunId.of("different-run"), exact.turnId(), exact.deadline(),
                            () -> false, exact.promptCacheScope(), run.scope.limits()),
                    new ModelCallContext(exact.runId(), exact.turnId(), exact.deadline().plusSeconds(1),
                            () -> false, exact.promptCacheScope(), run.scope.limits()),
                    new ModelCallContext(exact.runId(), exact.turnId(), exact.deadline(),
                            () -> false, exact.promptCacheScope(), RunLimits.builder().build()),
                    exact.physicalAttempt(1, exact.deadline()));
            for (var context : invalid) {
                assertInstanceOf(IllegalArgumentException.class, failed(bridge.generate(request(), context, ignored -> {})));
            }
            assertInstanceOf(IllegalArgumentException.class, failed(bridge.generate(
                    new ModelRequest(request().messages(), List.of(), Map.of()), exact, ignored -> {})));
            assertInstanceOf(IllegalArgumentException.class, failed(bridge.generate(
                    new ModelRequest(request().messages(), List.of(new ModelTool("effect", "test", "{}")),
                            request().options()), exact, ignored -> {})));
            assertEquals(0, entries.get());
            assertEquals(1, run.scope.snapshot().admittedCalls());
            assertEquals(RunTermination.COMPLETED, run.finish().termination());
        }
    }

    @Test
    void fixedSourceAuthorityCanPreventProviderEntry() throws Exception {
        var entries = new AtomicInteger();
        var admissions = new AtomicInteger();
        var observations = new AtomicInteger();
        var authority = new RunStepAuthority() {
            public AdmissionDecision admitProvider(ModelRequest request, ModelCallContext context) {
                admissions.incrementAndGet();
                return AdmissionDecision.reject("context.source-stale", "Original source changed");
            }
            public AdmissionDecision observeProvider(ModelResponse response) {
                observations.incrementAndGet();
                return AdmissionDecision.accept();
            }
        };
        var bridge = new ProductCompactionModel(model((request, context) -> {
            entries.incrementAndGet();
            return CompletableFuture.completedFuture(answer("must-not-enter", 7, 3));
        }), authority);
        try (var run = new ScopeRun(bridge)) {
            failed(bridge.generate(request(), run.context("summary"), ignored -> {}));
            assertEquals(1, admissions.get());
            assertEquals(0, observations.get());
            assertEquals(0, entries.get());
            assertFalse(run.scope.snapshot().revoked());
            assertEquals(RunTermination.COMPLETED, run.finish().termination());
        }
    }

    @Test
    void sourceRejectionAfterObservationRetainsUsageButDoesNotDeliverTheCandidate() throws Exception {
        var entries = new AtomicInteger();
        var observed = new AtomicInteger();
        var authority = new RunStepAuthority() {
            public AdmissionDecision admitProvider(ModelRequest request, ModelCallContext context) {
                return AdmissionDecision.accept();
            }
            public AdmissionDecision observeProvider(ModelResponse response) {
                observed.incrementAndGet();
                assertEquals(7, response.usage().inputTokens());
                return AdmissionDecision.reject("context.source-stale", "Original source changed");
            }
        };
        var bridge = new ProductCompactionModel(model((request, context) -> {
            entries.incrementAndGet();
            return CompletableFuture.completedFuture(answer("rejected-summary", 7, 3));
        }), authority);
        try (var run = new ScopeRun(bridge)) {
            failed(bridge.generate(request(), run.context("summary"), ignored -> {}));
            assertEquals(1, entries.get());
            assertEquals(1, observed.get());
            assertEquals(7, run.scope.snapshot().usage().inputTokens());
            var result = run.finish();
            assertEquals(RunTermination.COMPLETED, result.termination());
            assertEquals(12, result.usage().inputTokens());
        }
    }

    @Test
    void cancellingSummaryViewCancelsOnlyItsCallAndLateUsageCannotRewriteTerminalResult() throws Exception {
        var cancellationRequested = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var returnStage = new CompletableFuture<Void>();
        var pending = new CompletableFuture<ModelResponse>() {
            @Override public boolean cancel(boolean interrupt) {
                cancellationRequested.countDown();
                return false;
            }
        };
        var bridge = new ProductCompactionModel(model((request, context) -> {
            entered.countDown();
            returnStage.join();
            return pending;
        }), RunStepAuthority.UNRESTRICTED);
        try (var run = new ScopeRun(bridge)) {
            var view = bridge.generate(request(), run.context("summary"), ignored -> {}).toCompletableFuture();
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertTrue(view.cancel(true));
                assertTrue(view.isCancelled());
            } finally {
                returnStage.complete(null);
            }
            assertTrue(cancellationRequested.await(5, TimeUnit.SECONDS));
            assertFalse(run.scope.snapshot().revoked());
            assertFalse(run.main.isCancelled());
            var result = run.finish();
            assertEquals(RunTermination.COMPLETED, result.termination());
            assertEquals(5, result.usage().inputTokens());
            assertFalse(result.usage().complete());
            assertTrue(pending.complete(answer("late-summary", 9, 4)));
            assertEquals(14, run.scope.snapshot().usage().inputTokens());
            assertEquals(5, result.usage().inputTokens());
            assertFalse(result.usage().complete());
            assertTrue(view.isCancelled());
        }
    }

    @Test
    void normalFreezeRejectsNewCallsButOriginalSuccessOnlyLosesAdoptionWhenRevoked() throws Exception {
        var entries = new AtomicInteger();
        var response = answer("summary", 7, 3);
        var bridge = new ProductCompactionModel(model((request, context) -> {
            entries.incrementAndGet();
            return CompletableFuture.completedFuture(response);
        }), RunStepAuthority.UNRESTRICTED);
        try (var run = new ScopeRun(bridge)) {
            var originalRequest = request();
            var originalContext = run.context("summary");
            assertSame(response, bridge.generate(originalRequest, originalContext, ignored -> {})
                    .toCompletableFuture().get(5, TimeUnit.SECONDS));
            var result = run.finish();
            failed(bridge.generate(originalRequest, run.context("new-summary"), ignored -> {}));
            assertSame(response, bridge.generate(originalRequest, originalContext, ignored -> {})
                    .toCompletableFuture().get(5, TimeUnit.SECONDS));
            run.scope.revoke("test original owner closed");
            failed(bridge.generate(originalRequest, originalContext, ignored -> {}));
            assertEquals(1, entries.get());
            assertEquals(12, result.usage().inputTokens());
            assertEquals(RunTermination.COMPLETED, result.termination());
        }
    }

    private static Throwable failed(CompletionStage<ModelResponse> stage) {
        var error = assertThrows(CompletionException.class,
                () -> stage.toCompletableFuture().orTimeout(5, TimeUnit.SECONDS).join());
        assertInstanceOf(RuntimeException.class, error.getCause(), "A timeout is not a proved rejection");
        return error.getCause();
    }

    private static ModelRequest request() {
        return new ModelRequest(List.of(AgentMessage.user(MessageId.of("summary-input"), "Summarize old turns")),
                List.of(), Map.of(ProductProviderTelemetryModel.PURPOSE_OPTION, "conversation-compaction"));
    }

    private static ModelResponse answer(String text, long input, long output) {
        return new ModelResponse(AgentMessage.assistant(MessageId.of(text), text, List.of()), Optional.empty(),
                ModelResponseStatus.COMPLETE, "stop", new ModelUsage(input, output, BigDecimal.ZERO), Map.of());
    }

    private static AgentModel model(BiFunction<ModelRequest, ModelCallContext, CompletionStage<ModelResponse>> body) {
        ModelCapabilities capabilities = ModelCapabilities.minimal();
        return new AgentModel() {
            public String id() { return "fixed-summary-model"; }
            public ModelCapabilities capabilities() { return capabilities; }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) { return body.apply(request, context); }
        };
    }

    /** Public stateless runner path; no package-private scope constructors or synthetic authority. */
    private static final class ScopeRun implements AutoCloseable {
        final CompletableFuture<ModelResponse> main = new CompletableFuture<>();
        final HarnessAgentRunner runner;
        final AgentRunHandle handle;
        final RunModelCallScope scope;

        ScopeRun(ProductCompactionModel bridge) throws Exception {
            var bound = new CompletableFuture<RunModelCallScope>();
            var entered = new CountDownLatch(1);
            var options = AgentRunnerOptions.builder().modelCallsBinding(original -> {
                bridge.bind(original);
                bound.complete(original);
            }).build();
            runner = new HarnessAgentRunner(AgentHarness.builder().build(), options);
            AgentRunHandle startedHandle = null;
            try {
                AgentModel mainModel = model((request, context) -> { entered.countDown(); return main; });
                startedHandle = runner.start(Agent.builder().id("bridge-contract").instructions("Answer").model(mainModel).build(),
                        AgentRequest.text("go"));
                handle = startedHandle;
                scope = bound.get(5, TimeUnit.SECONDS);
                assertTrue(entered.await(5, TimeUnit.SECONDS));
            } catch (Exception | Error failure) {
                cleanup(() -> main.complete(answer("cleanup-main", 5, 2)), failure);
                AgentRunHandle exactHandle = startedHandle;
                if (exactHandle != null) {
                    cleanup(() -> exactHandle.cancel("test constructor cleanup"), failure);
                }
                cleanup(runner::close, failure);
                throw failure;
            }
        }

        private static void cleanup(Runnable action, Throwable failure) {
            try {
                action.run();
            } catch (Throwable cleanupFailure) {
                if (cleanupFailure != failure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
        }

        ModelCallContext context(String call) {
            return new ModelCallContext(scope.runId(), TurnId.of(call), scope.deadline(), () -> false,
                    Optional.of("summary-cache"), scope.limits());
        }

        AgentResult finish() throws Exception {
            main.complete(answer("main", 5, 2));
            return handle.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }

        @Override public void close() {
            main.complete(answer("cleanup-main", 5, 2));
            handle.cancel("test cleanup");
            runner.close();
        }
    }
}
