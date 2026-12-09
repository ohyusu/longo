package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.core.ExecutionIdGenerator;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

class AgentLoopRunnerCloseTest {
    @Test
    void closeCancelsWhileTheHostExecutorRunsInline() throws Exception {
        var callers = Executors.newFixedThreadPool(2);
        var model = new ControlledModel(1);
        var runner = new AgentLoopRunner(AgentRunnerOptions.builder().executor(Runnable::run).build());
        var agent = Agent.builder().id("inline").instructions("Answer").model(model).build();
        try {
            var start = callers.submit(() -> runner.start(agent, AgentRequest.text("hold")));
            assertThat(model.entered.await(5, TimeUnit.SECONDS)).isTrue();
            callers.submit(runner::close).get(5, TimeUnit.SECONDS);
            assertThat(start.get(5, TimeUnit.SECONDS).await().termination()).isEqualTo(RunTermination.MODEL_OUTCOME_UNKNOWN);
        } finally {
            model.pending.keySet().forEach(model::complete);
            runner.close();
            callers.shutdownNow();
        }
    }

    @Test
    void closeBeforeSubmissionRejectionStillShutsDownOwnedWorkers() throws Exception {
        var callers = Executors.newFixedThreadPool(2);
        var boundaries = Executors.newSingleThreadExecutor();
        var submitting = new CountDownLatch(1);
        var release = new CompletableFuture<Void>();
        var runner = new AgentLoopRunner(AgentRunnerOptions.builder().executor(task -> {
            submitting.countDown();
            release.join();
            throw new RejectedExecutionException("unavailable");
        }).build(), CausalCommitterFactory.none(), boundaries);
        var agent = Agent.builder().id("rejected").instructions("Answer").model(new ControlledModel(1)).build();
        try {
            var start = callers.submit(() -> catchThrowable(() -> runner.start(agent, AgentRequest.text("hold"))));
            assertThat(submitting.await(5, TimeUnit.SECONDS)).isTrue();
            callers.submit(runner::close).get(5, TimeUnit.SECONDS);
            assertThat(boundaries.isShutdown()).isFalse();
            release.complete(null);
            assertThat(start.get(5, TimeUnit.SECONDS)).isInstanceOf(RejectedExecutionException.class);
            assertThat(boundaries.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            release.complete(null);
            runner.close();
            boundaries.shutdownNow();
            callers.shutdownNow();
        }
    }

    @Test
    void closeAttemptsRemainingRunsAndDefersOwnedShutdownWhenOneCancellationEventFails() throws Exception {
        RuntimeException failure = new IllegalStateException("injected cancellation event failure");
        verifyClose(List.of(failure), failure, 1);
    }

    @Test
    void closeRetainsTheSameFailureInstanceWithoutSelfSuppression() throws Exception {
        RuntimeException failure = new IllegalStateException("same injected failure");
        verifyClose(List.of(failure, failure), failure, 0);
    }

    @Test
    void closePrefersErrorAndRetainsTheEarlierCancellationFailure() throws Exception {
        RuntimeException first = new IllegalStateException("first cancellation event failure");
        Error second = new AssertionError("second cancellation event failure");
        verifyClose(List.of(first, second), second, 0, first);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedActiveCancellationStillClosesRetainedSideCallAfterOriginalRunFinishes(boolean bindAfterClose) throws Exception {
        var ids = new CloseThreadIds();
        var main = new ControlledModel(1);
        var side = new CompletableFuture<ModelResponse>();
        var sideCancelled = new CountDownLatch(1);
        var sideCall = new AtomicReference<RunModelCallScope.Call>();
        side.whenComplete((value, failure) -> sideCancelled.countDown());
        AgentModel sideModel = new AgentModel() {
            public String id() { return "close-retained-side"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) { return side; }
        };
        var options = AgentRunnerOptions.builder().idGenerator(ids).modelCallsBinding(scope ->
                sideCall.set(scope.submit(TurnId.of("summary"), sideModel,
                        new ModelRequest(List.of(AgentMessage.user(MessageId.of("summary-input"), "Summarize")),
                                List.of(), Map.of()), Optional.empty(), RunStepAuthority.UNRESTRICTED,
                        ignored -> {})));
        var submitted = new AtomicReference<Runnable>();
        if (bindAfterClose) options.executor(submitted::set);
        var delayedWorker = Executors.newSingleThreadExecutor();
        // The side call's forwarding is installed before the main Provider can enter.
        var boundaries = Executors.newSingleThreadExecutor();
        try (var runner = new AgentLoopRunner(options.build(), CausalCommitterFactory.none(), boundaries)) {
            var agent = Agent.builder().id("close-retained").instructions("Answer").model(main).build();
            var handle = (AgentLoopRunHandle) runner.start(agent, AgentRequest.text("go"));
            if (!bindAfterClose) assertThat(main.entered.await(5, TimeUnit.SECONDS)).isTrue();
            var failure = new IllegalStateException("active cancellation event unavailable");
            ids.arm(List.of(failure));
            try {
                assertThat(catchThrowable(runner::close)).isSameAs(failure);
            } finally {
                ids.disarm();
            }
            assertThat(handle.cancellationRequested()).isFalse();
            assertThat(handle.result().toCompletableFuture()).isNotDone();
            assertThat(boundaries.isShutdown()).isFalse();
            if (bindAfterClose) {
                delayedWorker.execute(submitted.get());
                assertThat(main.entered.await(5, TimeUnit.SECONDS)).isTrue();
            }
            assertThat(sideCall.get().result().toCompletableFuture()).isNotDone();

            main.complete(handle.id());

            assertThat(awaitResult(handle).termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(catchThrowable(() -> sideCall.get().result().toCompletableFuture().get(5, TimeUnit.SECONDS)))
                    .hasCauseInstanceOf(RunStop.class);
            assertThat(sideCancelled.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(side).isCancelled();
            assertThat(sideCall.get().context().cancellationToken().isCancellationRequested()).isTrue();
            assertThat(boundaries.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            ids.disarm();
            main.pending.keySet().forEach(main::complete);
            side.completeExceptionally(new IllegalStateException("test cleanup"));
            boundaries.shutdownNow();
            delayedWorker.shutdownNow();
        }
    }

    private static void verifyClose(List<Throwable> failures, Throwable expectedFailure, int expectedCancellations,
            Throwable... expectedSuppressed) throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.startBoth();
            // Only this close invocation can consume the injected failures. Background finalization and
            // fixture cleanup continue using the real identity source.
            fixture.ids.arm(failures);
            Throwable closeFailure;
            try {
                closeFailure = catchThrowable(fixture.runner::close);
            } finally {
                fixture.ids.disarm();
            }
            int cancellationAttempts = fixture.ids.attempts;
            List<AgentLoopRunHandle> cancelled = fixture.handles.stream()
                .filter(AgentLoopRunHandle::cancellationRequested).toList();
            List<AgentLoopRunHandle> stillRunning = fixture.handles.stream()
                .filter(handle -> !handle.cancellationRequested()).toList();
            List<RunTermination> terminations = new ArrayList<>();
            List<String> cancellationFailureCodes = new ArrayList<>();
            for (AgentLoopRunHandle handle : cancelled) {
                AgentResult result = awaitResult(handle);
                terminations.add(result.termination());
                cancellationFailureCodes.add(result.terminalFailure()
                    .map(failure -> failure.reasonCode()).orElse("missing-terminal-failure"));
            }
            List<Boolean> shutdownWhileRunsRemain = new ArrayList<>();
            for (AgentLoopRunHandle handle : stillRunning) {
                assertThat(handle.result().toCompletableFuture()).isNotDone();
                shutdownWhileRunsRemain.add(fixture.boundaryExecutor.isShutdown());
                fixture.model.complete(handle.id());
                terminations.add(awaitResult(handle).termination());
            }
            boolean ownedTerminated = fixture.boundaryExecutor.awaitTermination(2, TimeUnit.SECONDS);
            // Keep both original-regression observations: a failed cancel must not stop later attempts,
            // and every real result must still have the deferred owner-shutdown continuation.
            assertSoftly(soft -> {
                soft.assertThat(closeFailure).isSameAs(expectedFailure);
                soft.assertThat(expectedFailure.getSuppressed()).containsExactly(expectedSuppressed);
                soft.assertThat(cancellationAttempts).isEqualTo(2);
                soft.assertThat(cancelled).hasSize(expectedCancellations);
                // Accepted cancellation after dispatch cannot prove physical Provider settlement.
                soft.assertThat(terminations.stream().filter(value -> value == RunTermination.MODEL_OUTCOME_UNKNOWN).count())
                    .isEqualTo(expectedCancellations);
                soft.assertThat(cancellationFailureCodes).hasSize(expectedCancellations)
                    .allMatch("model.cancelled-outcome-unknown"::equals);
                soft.assertThat(terminations.stream().filter(value -> value == RunTermination.COMPLETED).count())
                    .isEqualTo(2 - expectedCancellations);
                soft.assertThat(shutdownWhileRunsRemain).isNotEmpty().containsOnly(false);
                soft.assertThat(fixture.boundaryExecutor.isShutdown()).isTrue();
                soft.assertThat(ownedTerminated).isTrue();
                soft.assertThat(fixture.runExecutor.isShutdown()).isFalse();
            });
        }
    }

    private static AgentResult awaitResult(AgentLoopRunHandle handle) throws Exception {
        return handle.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static final class Fixture implements AutoCloseable {
        private final ExecutorService runExecutor = Executors.newFixedThreadPool(2);
        private final ExecutorService boundaryExecutor = Executors.newFixedThreadPool(2);
        private final CloseThreadIds ids = new CloseThreadIds();
        private final ControlledModel model = new ControlledModel(2);
        private final AgentLoopRunner runner = new AgentLoopRunner(AgentRunnerOptions.builder()
                .maxConcurrentRuns(2).executor(runExecutor).idGenerator(ids).build(),
                CausalCommitterFactory.none(), boundaryExecutor);
        private final List<AgentLoopRunHandle> handles = new ArrayList<>();

        private void startBoth() throws Exception {
            Agent agent = Agent.builder().id("close-failure-agent")
                .instructions("Answer the request").model(model).build();
            handles.add((AgentLoopRunHandle) runner.start(agent, AgentRequest.text("first")));
            handles.add((AgentLoopRunHandle) runner.start(agent, AgentRequest.text("second")));
            assertThat(model.entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(model.pending).hasSize(2);
            handles.forEach(handle -> assertThat(handle.result().toCompletableFuture()).isNotDone());
        }

        @Override
        public void close() throws Exception {
            ids.disarm();
            try {
                model.pending.keySet().forEach(model::complete);
                runner.close();
                for (AgentLoopRunHandle handle : handles) {
                    awaitResult(handle);
                }
            } finally {
                // The test owns the borrowed run executor. Explicit fallback cleanup also keeps the
                // original failing implementation from leaking the injected boundary executor.
                boundaryExecutor.shutdownNow();
                runExecutor.shutdownNow();
                assertThat(boundaryExecutor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
                assertThat(runExecutor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    private static final class ControlledModel implements AgentModel {
        private final CountDownLatch entered;

        private ControlledModel(int expectedCalls) {
            entered = new CountDownLatch(expectedCalls);
        }
        private final Map<RunId, CompletableFuture<ModelResponse>> pending = new ConcurrentHashMap<>();

        @Override
        public String id() {
            return "close-failure-model";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.toolCallingModel();
        }

        @Override
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> sink) {
            CompletableFuture<ModelResponse> response = new CompletableFuture<>();
            if (pending.putIfAbsent(context.runId(), response) != null) {
                throw new AssertionError("The controlled model must be called once per run");
            }
            entered.countDown();
            return response;
        }

        private void complete(RunId runId) {
            pending.get(runId).complete(ModelResponse.completed(
                    AgentMessage.assistant(MessageId.of("answer-" + runId.value()), "done", List.of())));
        }
    }

    private static final class CloseThreadIds implements ExecutionIdGenerator {
        private final ExecutionIdGenerator delegate = ExecutionIdGenerator.uuid();
        private Thread closeThread;
        private List<Throwable> failures = List.of();
        private int attempts;

        private void arm(List<Throwable> values) {
            failures = List.copyOf(values);
            attempts = 0;
            closeThread = Thread.currentThread();
        }

        private void disarm() {
            closeThread = null;
        }

        @Override
        public RunId newRunId() {
            return delegate.newRunId();
        }

        @Override
        public TurnId newTurnId(RunId runId, int turnNumber) {
            return delegate.newTurnId(runId, turnNumber);
        }

        @Override
        public MessageId newMessageId() {
            return delegate.newMessageId();
        }

        @Override
        public String newEventId() {
            if (Thread.currentThread() == closeThread) {
                int attempt = attempts++;
                if (attempt < failures.size()) {
                    Throwable failure = failures.get(attempt);
                    if (failure instanceof Error error) {
                        throw error;
                    }
                    throw (RuntimeException) failure;
                }
            }
            return delegate.newEventId();
        }
    }
}
