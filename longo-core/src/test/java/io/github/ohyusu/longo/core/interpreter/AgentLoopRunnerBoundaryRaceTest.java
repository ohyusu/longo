package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.runtime.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import java.time.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static org.assertj.core.api.Assertions.*;

class AgentLoopRunnerBoundaryRaceTest {
    private static final Instant NOW = Instant.parse("2026-10-25T00:00:00Z");

    @ParameterizedTest
    @EnumSource(EffectKind.class)
    void expiredAcceptedTaskCannotEnterAfterItsRunFinishesAndTheSameRunnerIsReused(EffectKind effect) throws Exception {
        MutableClock clock = new MutableClock();
        BeforeDispatchExecutor boundaryExecutor = new BeforeDispatchExecutor(clock);
        AtomicInteger entries = new AtomicInteger();
        AtomicBoolean armOnce = new AtomicBoolean(true);
        Tool tool = Tool
            .builder("observe")
            .description("count actual handler entry")
            .effect(effect)
            .timeout(Duration.ofSeconds(1))
            .synchronous((invocation, context) -> {
                entries.incrementAndGet();
                return ToolResult.success("done");
            })
            .build();
        Agent agent = agent(tool, () -> {
            if (armOnce.compareAndSet(true, false)) {
                boundaryExecutor.arm.set(true);
            }
        });
        try (AgentLoopRunner runner = new AgentLoopRunner(AgentRunnerOptions
                    .builder()
                    .clock(clock)
                    .maxToolConcurrency(1)
                    .build(), CausalCommitterFactory.none(), boundaryExecutor)) {
            AgentResult first =
                    runner
                .start(agent, AgentRequest.text("first"))
                .result()
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);
            assertThat(boundaryExecutor.entered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(entries).hasValue(0);
            ToolResultFact firstFact = toolFact(first);
            assertThat(firstFact.errorCode())
                .isEqualTo("TOOL_TIMEOUT_BEFORE_DISPATCH");
            assertThat(firstFact.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(first.termination())
                .isEqualTo(RunTermination.TOOL_FAILURE);
            // The original worker is still at beforeExecute. A distinct Run uses this same long-lived owner.
            AgentResult second =
                    runner
                .start(agent, AgentRequest.text("second"))
                .result()
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);
            assertThat(second.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(toolFact(second).outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(entries).hasValue(1);
            boundaryExecutor.release.countDown();
            assertThat(boundaryExecutor.finished.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(entries).hasValue(1);
        } finally {
            boundaryExecutor.release.countDown();
            boundaryExecutor.shutdownNow();
        }
        assertThat(boundaryExecutor.isShutdown()).isTrue();
    }

    @ParameterizedTest
    @EnumSource(EffectKind.class)
    void expiredDeadlineAtActualDispatchCannotEnterHandlerBeforeAwaitObservesIt(EffectKind effect) throws Exception {
        MutableClock clock = new MutableClock();
        AtDispatchExecutor boundaryExecutor = new AtDispatchExecutor(clock);
        AtomicInteger entries = new AtomicInteger();
        Tool tool = Tool.builder("observe")
            .description("deadline expires between submission and actual dispatch")
            .effect(effect)
            .timeout(Duration.ofSeconds(1))
            .synchronous((invocation, context) -> {
                entries.incrementAndGet();
                return ToolResult.success("too late");
            })
            .build();
        try (AgentLoopRunner runner = new AgentLoopRunner(AgentRunnerOptions.builder().clock(clock).build(),
                CausalCommitterFactory.none(), boundaryExecutor)) {
            AgentResult result = runner.start(agent(tool, () -> boundaryExecutor.arm.set(true)),
                    AgentRequest.text("run")).result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(entries).hasValue(0);
            assertThat(toolFact(result).errorCode()).isEqualTo("TOOL_TIMEOUT_BEFORE_DISPATCH");
            assertThat(toolFact(result).outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(result.termination()).isEqualTo(RunTermination.TOOL_FAILURE);
        }
    }

    @ParameterizedTest
    @EnumSource(EffectKind.class)
    void sourceAdmissionRechecksTheRunnerClockBeforeActualEntry(EffectKind effect) throws Exception {
        MutableClock clock = new MutableClock();
        AtomicInteger checks = new AtomicInteger();
        AtomicInteger entries = new AtomicInteger();
        var handler = new GuardedToolHandler((invocation, context) -> {
            entries.incrementAndGet();
            return CompletableFuture.completedFuture(ToolResult.success("too late"));
        }, (invocation, context) -> {
            checks.incrementAndGet();
            clock.advance();
            return AdmissionDecision.accept();
        });
        Tool tool = Tool.builder("observe").description("source validation takes the entire timeout")
                .effect(effect).timeout(Duration.ofSeconds(2)).handler(handler).build();
        // Run the worker inline so the Awaiter cannot time out before it returns.
        try (var runner = new AgentLoopRunner(AgentRunnerOptions.builder().clock(clock).build(),
                CausalCommitterFactory.none(), new AtDispatchExecutor(clock))) {
            var result = runner.start(agent(tool, () -> {}), AgentRequest.text("run"))
                    .result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(checks).hasValue(1);
            assertThat(entries).hasValue(0);
            assertThat(result.termination()).isEqualTo(RunTermination.TOOL_FAILURE);
            assertThat(toolFact(result).errorCode()).isEqualTo("TOOL_TIMEOUT_BEFORE_DISPATCH");
        }
    }

    @ParameterizedTest
    @EnumSource(EffectKind.class)
    void actualStartedHandlerKeepsItsTimeoutClassification(EffectKind effect) throws Exception {
        MutableClock clock = new MutableClock();
        AfterDispatchExecutor boundaryExecutor = new AfterDispatchExecutor(clock);
        AtomicInteger entries = new AtomicInteger();
        CompletableFuture<ToolResult> pending = new CompletableFuture<>();
        Tool tool = Tool
            .builder("observe")
            .description("started async boundary")
            .effect(effect)
            .timeout(Duration.ofSeconds(1))
            .handler((invocation, context) -> {
                entries.incrementAndGet();
                return pending;
            })
            .build();
        try (AgentLoopRunner runner = new AgentLoopRunner(AgentRunnerOptions.builder().clock(clock).build(),
                CausalCommitterFactory.none(), boundaryExecutor)) {
            AgentResult result = runner
                .start(agent(tool, () -> boundaryExecutor.arm.set(true)), AgentRequest.text("run"))
                .result()
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);
            assertThat(entries).hasValue(1);
            assertThat(pending).isCancelled();
            ToolResultFact fact = toolFact(result);
            assertThat(fact.errorCode()).isEqualTo("TOOL_TIMEOUT_OUTCOME_UNKNOWN");
            assertThat(fact.outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
            assertThat(fact.disposition()).isEqualTo(ToolResult.Disposition.STOP);
            assertThat(result.termination()).isEqualTo(RunTermination.TOOL_OUTCOME_UNKNOWN);
        }
    }

    @ParameterizedTest
    @EnumSource(EffectKind.class)
    void authoritativeToolCompletionWinsAnAlreadyElapsedToolDeadline(EffectKind effect) throws Exception {
        MutableClock clock = new MutableClock();
        AfterDispatchExecutor boundaryExecutor = new AfterDispatchExecutor(clock);
        AtomicInteger entries = new AtomicInteger();
        Tool tool = Tool.builder("observe")
            .description("completed original boundary")
            .effect(effect)
            .timeout(Duration.ofSeconds(1))
            .synchronous((invocation, context) -> {
                entries.incrementAndGet();
                return ToolResult.success("authoritative original result");
            })
            .build();
        try (AgentLoopRunner runner = new AgentLoopRunner(AgentRunnerOptions.builder().clock(clock).build(),
                CausalCommitterFactory.none(), boundaryExecutor)) {
            AgentResult result = runner
                .start(agent(tool, () -> boundaryExecutor.arm.set(true)), AgentRequest.text("run"))
                .result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(entries).hasValue(1);
            assertThat(clock.instant()).isEqualTo(NOW.plusSeconds(2));
            assertThat(toolFact(result).outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(toolFact(result).disposition()).isEqualTo(ToolResult.Disposition.CONTINUE);
            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
        }
    }

    @ParameterizedTest
    @EnumSource(EffectKind.class)
    void acceptedCancellationBeforeActualHandlerEntryCannotDispatchTool(EffectKind effect) throws Exception {
        AtomicInteger entries = new AtomicInteger();
        AtomicBoolean armed = new AtomicBoolean();
        CountDownLatch queued = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var executor = new ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS, new SynchronousQueue<>()) {
            @Override
            public void execute(Runnable task) {
                if (armed.compareAndSet(true, false)) {
                    queued.countDown();
                    // Execute may itself retain a task before returning to the Awaiter.
                    BoundaryAdmissionRaceTest.uninterruptibly(release);
                }
                task.run();
            }
        };
        Tool tool = Tool.builder("observe").description("count actual handler entry")
                .effect(effect).timeout(Duration.ofMinutes(1))
                .synchronous((invocation, context) -> {
                    entries.incrementAndGet();
                    return ToolResult.success("must not execute");
                }).build();
        try (AgentLoopRunner runner = new AgentLoopRunner(AgentRunnerOptions.defaults(),
                CausalCommitterFactory.none(), executor)) {
            AgentRunHandle handle = runner.start(agent(tool, () -> armed.set(true)), AgentRequest.text("run"));
            try {
                assertThat(queued.await(3, TimeUnit.SECONDS)).isTrue();
                handle.cancel("stop before handler").toCompletableFuture().get(3, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            AgentResult result = handle.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(entries).as("an accepted cancellation must not enter a not-yet-started Tool").hasValue(0);
            assertThat(result.termination()).isEqualTo(RunTermination.CANCELLED);
            assertThat(toolFact(result).outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @ParameterizedTest
    @EnumSource(EffectKind.class)
    void cancellationAfterActualEntryCannotBecomeNotDispatched(EffectKind effect) throws Exception {
        CountDownLatch entered = new CountDownLatch(1), cancelled = new CountDownLatch(1);
        CompletableFuture<ToolResult> pending = new CompletableFuture<>();
        pending.whenComplete((value, failure) -> {
            if (pending.isCancelled()) {
                cancelled.countDown();
            }
        });
        AtomicInteger entries = new AtomicInteger();
        Tool tool = Tool
            .builder("observe")
            .description("started cancellable boundary")
            .effect(effect)
            .timeout(Duration.ofMinutes(1))
            .handler((invocation, context) -> {
                entries.incrementAndGet();
                entered.countDown();
                return pending;
            })
            .build();
        try (AgentLoopRunner runner = new AgentLoopRunner(AgentRunnerOptions.defaults())) {
            AgentRunHandle handle = runner.start(agent(tool, () -> {}), AgentRequest.text("run"));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            handle.cancel("stop").toCompletableFuture().get(2, TimeUnit.SECONDS);
            AgentResult result = handle.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(entries).hasValue(1);
            assertThat(cancelled.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(pending).isCancelled();
            if (effect == EffectKind.WRITE) {
                assertThat(toolFact(result).outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
                assertThat(toolFact(result).errorCode()).isEqualTo("TOOL_CANCELLED_OUTCOME_UNKNOWN");
            } else {
                assertThat(result.termination()).isEqualTo(RunTermination.CANCELLED);
            }
        }
    }

    @Test
    void logicalToolPermitCanBeReusedWhileCooperativeCleanupRemainsUnconfirmed() throws Exception {
        AtomicInteger physicalCleanup = new AtomicInteger();
        AtomicInteger entries = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(2), cleanupStarted = new CountDownLatch(2), releaseCleanup =
                new CountDownLatch(1), cleanupFinished = new CountDownLatch(2);
        Tool tool = Tool
            .builder("observe")
            .description("cooperative boundary with separately owned cleanup")
            .effect(EffectKind.READ_ONLY)
            .handler((invocation, context) -> {
                CompletableFuture<ToolResult> result = new CompletableFuture<>();
                CountDownLatch cancelled = new CountDownLatch(1);
                result.whenComplete((value, failure) -> {
                    if (result.isCancelled()) {
                        cancelled.countDown();
                    }
                });
                entries.incrementAndGet();
                physicalCleanup.incrementAndGet();
                entered.countDown();
                Thread worker = new Thread(() -> {
                    // Work observes cancellation promptly; only its cleanup waits for the explicit owner release.
                    BoundaryAdmissionRaceTest.uninterruptibly(cancelled);
                    cleanupStarted.countDown();
                    BoundaryAdmissionRaceTest.uninterruptibly(releaseCleanup);
                    physicalCleanup.decrementAndGet();
                    cleanupFinished.countDown();
                }, "boundary-test-cleanup");
                worker.setDaemon(true);
                worker.start();
                return result;
            })
            .build();
        try (AgentLoopRunner runner = new AgentLoopRunner(AgentRunnerOptions.builder().maxToolConcurrency(1).build())) {
            Agent agent = agent(tool, () -> {});
            AgentRunHandle first = runner.start(agent, AgentRequest.text("first"));
            awaitCount(entries, 1);
            first.cancel("stop first");
            assertThat(first.result().toCompletableFuture().get(5, TimeUnit.SECONDS).termination())
                .isEqualTo(RunTermination.CANCELLED);
            AgentRunHandle second = runner.start(agent, AgentRequest.text("second"));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(physicalCleanup).hasValue(2);
            second.cancel("stop second");
            assertThat(second.result().toCompletableFuture().get(5, TimeUnit.SECONDS).termination())
                .isEqualTo(RunTermination.CANCELLED);
            assertThat(cleanupStarted.await(2, TimeUnit.SECONDS)).isTrue();
        } finally {
            releaseCleanup.countDown();
            assertThat(cleanupFinished.await(2, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static Agent agent(Tool tool, Runnable beforeTool) {
        AgentModel model = new AgentModel() {
            @Override
            public String id() {
                return "boundary-race-model";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.toolCallingModel();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                if (request
                    .messages()
                    .stream()
                    .anyMatch(message -> message.role() == MessageRole.TOOL)) {
                    return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                                    "answer-" + context.runId().value()), "done", List.of())));
                }
                beforeTool.run();
                return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                                "call-" + context.runId().value()), "",
                        List.of(new ToolCall(ToolCallId.of("tool-" + context.runId().value()), "observe", "{}")))));
            }
        };
        return Agent
            .builder()
            .id("boundary-race-agent")
            .instructions("Use the declared tool once")
            .model(model)
            .tool(tool)
            .build();
    }

    private static ToolResultFact toolFact(AgentResult result) {
        return result
            .messages()
            .stream()
            .filter(message -> message.role() == MessageRole.TOOL)
            .findFirst()
            .orElseThrow()
            .toolResult()
            .orElseThrow();
    }

    private static void awaitCount(AtomicInteger counter, int expected) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (counter.get() < expected && System.nanoTime() < end) {
            Thread.onSpinWait();
        }
        assertThat(counter).hasValue(expected);
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now = new AtomicReference<>(NOW);

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            if (!zone.equals(ZoneOffset.UTC)) {
                throw new IllegalArgumentException();
            }
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }

        void advance() {
            now.updateAndGet(value -> value.plusSeconds(2));
        }
    }

    private static final class AtDispatchExecutor extends ThreadPoolExecutor {
        final AtomicBoolean arm = new AtomicBoolean();
        private final MutableClock clock;

        AtDispatchExecutor(MutableClock clock) {
            super(0, 4, 30, TimeUnit.SECONDS, new SynchronousQueue<>());
            this.clock = clock;
        }

        @Override
        public void execute(Runnable task) {
            if (arm.compareAndSet(true, false)) {
                clock.advance();
            }
            // The task runs before execute returns, so Awaiter cannot observe or cancel it first.
            task.run();
        }
    }

    private static final class AfterDispatchExecutor extends ThreadPoolExecutor {
        final AtomicBoolean arm = new AtomicBoolean();
        private final CountDownLatch returned = new CountDownLatch(1);
        private final MutableClock clock;
        private volatile Runnable selected;

        AfterDispatchExecutor(MutableClock clock) {
            super(0, 4, 30, TimeUnit.SECONDS, new SynchronousQueue<>());
            this.clock = clock;
        }

        @Override
        public void execute(Runnable task) {
            boolean waitForStart = arm.compareAndSet(true, false);
            if (waitForStart) {
                selected = task;
            }
            super.execute(task);
            if (waitForStart) {
                // The entire synchronous prefix, including delegated-stage registration, is complete.
                BoundaryAdmissionRaceTest.uninterruptibly(returned);
                clock.advance();
            }
        }

        @Override
        protected void afterExecute(Runnable task, Throwable failure) {
            if (task == selected) {
                returned.countDown();
            }
        }
    }

    private static final class BeforeDispatchExecutor extends ThreadPoolExecutor {
        final AtomicBoolean arm = new AtomicBoolean();
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1), finished =
                new CountDownLatch(1);
        private final MutableClock clock;
        private volatile Runnable gated;

        BeforeDispatchExecutor(MutableClock clock) {
            super(0, 4, 30, TimeUnit.SECONDS, new SynchronousQueue<>());
            this.clock = clock;
        }

        @Override
        public void execute(Runnable task) {
            boolean selected = arm.compareAndSet(true, false);
            if (selected) {
                gated = task;
            }
            super.execute(task);
            if (selected) {
                clock.advance();
            }
        }

        @Override
        protected void beforeExecute(Thread thread, Runnable task) {
            if (task == gated) {
                entered.countDown();
                BoundaryAdmissionRaceTest.uninterruptibly(release);
            }
        }

        @Override
        protected void afterExecute(Runnable task, Throwable failure) {
            if (task == gated) {
                finished.countDown();
            }
        }
    }
}
