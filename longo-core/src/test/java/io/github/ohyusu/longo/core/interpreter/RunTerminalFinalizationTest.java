package io.github.ohyusu.longo.core.interpreter;

import static org.assertj.core.api.Assertions.*;
import io.github.ohyusu.longo.api.*;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.runtime.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import org.junit.jupiter.api.Test;

class RunTerminalFinalizationTest {
    private static final long LARGE = Long.MAX_VALUE / 2 + 1;
    private static final ModelUsage LARGE_USAGE = new ModelUsage(LARGE, LARGE, BigDecimal.ZERO);
    private static final RunLimits LARGE_LIMITS = RunLimits.builder()
        .maxInputTokens(Long.MAX_VALUE).maxOutputTokens(Long.MAX_VALUE).build();

    @Test
    void twoValidMainResponsesOverflowWithoutStrandingHandleOrItsSingleRunPermit() throws Exception {
        var requests = new CopyOnWriteArrayList<ModelRequest>();
        var contexts = new CopyOnWriteArrayList<ModelCallContext>();
        var scope = new AtomicReference<RunModelCallScope>();
        AgentModel model = model((request, context) -> {
            requests.add(request); contexts.add(context);
            var message = contexts.size() == 1
                ? AgentMessage.assistant(MessageId.of("proposal"), "", List.of(new ToolCall(ToolCallId.of("next-call"), "next", "{}")))
                : AgentMessage.assistant(MessageId.of("answer"), "done", List.of());
            return CompletableFuture.completedFuture(response(message, LARGE_USAGE));
        });
        Tool next = Tool.builder("next").description("continue once").effect(EffectKind.READ_ONLY)
            .synchronous((invocation, context) -> ToolResult.success("continue")).build();
        Agent agent = Agent.builder().id("overflow").instructions("Answer").model(model).tool(next).build();
        try (var runner = new AgentLoopRunner(AgentRunnerOptions.builder().maxConcurrentRuns(1).build())) {
            var handle = runner.start(agent, AgentRequest.text("go").withLimits(LARGE_LIMITS),
                CausalCommitterFactory.none(), RunStepMaterializer.none(), RunControlInboxFactory.inMemory(), scope::set);
            AgentResult result = handle.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(contexts).hasSize(2);
            assertThat(result.termination()).isEqualTo(RunTermination.LIMIT_REACHED);
            assertThat(result.terminalFailure().orElseThrow().reasonCode()).isEqualTo("budget.usage-overflow");
            assertThat(result.usage().inputTokens()).isEqualTo(Long.MAX_VALUE);
            assertThat(result.usage().complete()).isFalse();
            var frozen = scope.get().freeze();
            assertThat(frozen.overflow()).isTrue();
            assertThat(scope.get().freeze()).isSameAs(frozen);
            for (int i = 0; i < 2; i++) {
                var original = scope.get().submit(contexts.get(i).turnId(), model, requests.get(i), Optional.empty(),
                    RunStepAuthority.UNRESTRICTED, ignored -> {});
                assertThat(original.usage()).isEqualTo(LARGE_USAGE);
            }
            assertThat(runner.start(healthyAgent(), AgentRequest.text("successor")).result().toCompletableFuture()
                .get(5, TimeUnit.SECONDS).termination()).isEqualTo(RunTermination.COMPLETED);
        }
    }

    @Test
    void liveOverflowRejectsNewAdmissionAndAdoptionWhileKeepingExactCallFacts() throws Exception {
        var scope = new RunModelCallScope(RunId.of("overflow-scope"), LARGE_LIMITS, Instant.now().plusSeconds(30),
            Clock.systemUTC(), new BoundaryInvoker(Runnable::run), () -> false);
        AgentModel model = model((request, context) -> CompletableFuture.completedFuture(answer(LARGE_USAGE)));
        var first = submit(scope, "first", model);
        first.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        var second = submit(scope, "second", model);
        assertThatThrownBy(() -> second.result().toCompletableFuture().get(5, TimeUnit.SECONDS)).cause()
            .isInstanceOfSatisfying(RunStop.class, failure -> {
                assertThat(failure.termination()).isEqualTo(RunTermination.LIMIT_REACHED);
                assertThat(failure.reasonCode()).isEqualTo("budget.usage-overflow");
            });
        assertThatThrownBy(() -> submit(scope, "third", model)).isInstanceOfSatisfying(RunStop.class,
            failure -> assertThat(failure.reasonCode()).isEqualTo("budget.usage-overflow"));
        assertThatThrownBy(first::requireAdoption).isInstanceOfSatisfying(RunStop.class,
            failure -> assertThat(failure.reasonCode()).isEqualTo("budget.usage-overflow"));
        assertThat(scope.snapshot().admittedCalls()).isEqualTo(2);
        assertThat(scope.snapshot().overflow()).isTrue();
        assertThat(scope.freeze().usage().complete()).isFalse();
        assertThat(first.usage()).isEqualTo(LARGE_USAGE);
        assertThat(second.usage()).isEqualTo(LARGE_USAGE);
    }

    @Test
    void lateSideOverflowDoesNotRewriteTheSuccessfulOriginalRunResult() throws Exception {
        var scope = new AtomicReference<RunModelCallScope>();
        var side = new AtomicReference<RunModelCallScope.Call>();
        var pending = new CompletableFuture<ModelResponse>();
        AgentModel sideModel = model((request, context) -> pending);
        AgentModel mainModel = model((request, context) -> CompletableFuture.completedFuture(answer(LARGE_USAGE)));
        Agent agent = Agent.builder().id("late-overflow").instructions("Answer").model(mainModel).build();
        try (var runner = new AgentLoopRunner(AgentRunnerOptions.builder().maxConcurrentRuns(1).build())) {
            var result = runner.start(agent, AgentRequest.text("go").withLimits(LARGE_LIMITS),
                CausalCommitterFactory.none(), RunStepMaterializer.none(), RunControlInboxFactory.inMemory(), bound -> {
                    scope.set(bound); side.set(submit(bound, "side", sideModel));
                }).result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(result.usage().inputTokens()).isEqualTo(LARGE);
            assertThat(result.usage().complete()).isFalse();
            var frozen = scope.get().freeze();
            assertThat(frozen.overflow()).isFalse();
            pending.complete(answer(LARGE_USAGE));
            assertThatThrownBy(() -> side.get().result().toCompletableFuture().get(5, TimeUnit.SECONDS)).cause()
                .isInstanceOfSatisfying(RunStop.class, failure -> assertThat(failure.reasonCode()).isEqualTo("budget.usage-overflow"));
            assertThat(scope.get().snapshot().overflow()).isTrue();
            assertThat(scope.get().freeze()).isSameAs(frozen);
            assertThat(result.usage().inputTokens()).isEqualTo(LARGE);
            assertThat(frozen.usage()).isEqualTo(result.usage());
            assertThat(side.get().usage()).isEqualTo(LARGE_USAGE);
            assertThat(runner.start(healthyAgent(), AgentRequest.text("successor")).result().toCompletableFuture()
                .get(5, TimeUnit.SECONDS).termination()).isEqualTo(RunTermination.COMPLETED);
        }
    }

    @Test
    void terminalClockFailureCompletesExceptionallyAndReleasesTheSingleRunPermit() throws Exception {
        var directExecuteReads = new AtomicInteger();
        Clock clock = new Clock() {
            public ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(ZoneId zone) { return this; }
            public Instant instant() {
                var caller = StackWalker.getInstance().walk(frames -> frames.skip(1).findFirst().orElseThrow());
                if (caller.getClassName().equals(AgentLoopRunner.class.getName()) && caller.getMethodName().equals("execute")
                        && directExecuteReads.incrementAndGet() == 2) {
                    throw new IllegalStateException("terminal-clock-failed");
                }
                return Instant.now();
            }
        };
        try (var runner = new AgentLoopRunner(AgentRunnerOptions.builder().clock(clock).maxConcurrentRuns(1).build())) {
            var failed = runner.start(healthyAgent(), AgentRequest.text("first"));
            assertThatThrownBy(() -> failed.result().toCompletableFuture().get(5, TimeUnit.SECONDS)).cause()
                .isInstanceOf(IllegalStateException.class).hasMessage("terminal-clock-failed");
            assertThat(runner.start(healthyAgent(), AgentRequest.text("successor")).result().toCompletableFuture()
                .get(5, TimeUnit.SECONDS).termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(directExecuteReads).hasValue(4);
        }
    }

    @Test
    void initialClockFailureCompletesExceptionallyAndReleasesTheSingleRunPermit() throws Exception {
        assertInitialClockFailure(new IllegalStateException("initial-clock-failed"));
    }

    @Test
    void initialClockErrorCompletesExceptionallyReleasesCapacityAndRemainsFatal() throws Exception {
        assertInitialClockFailure(new AssertionError("initial-clock-fatal"));
    }

    private static void assertInitialClockFailure(Throwable initialFailure) throws Exception {
        var reads = new AtomicInteger();
        var escaped = new CompletableFuture<Throwable>();
        var settlements = new AtomicInteger();
        Clock clock = new Clock() {
            public ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(ZoneId zone) { return this; }
            public Instant instant() {
                if (reads.getAndIncrement() == 0) {
                    if (initialFailure instanceof Error fatal) throw fatal;
                    throw (RuntimeException) initialFailure;
                }
                return Instant.now();
            }
        };
        ExecutorService workers = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "initial-clock-test-worker");
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((ignored, failure) -> escaped.complete(failure));
            return thread;
        });
        ExecutorService boundaries = Executors.newSingleThreadExecutor();
        RunControlInbox inbox = RunControlInbox.inMemory();
        RunControlInbox observedInbox = new RunControlInbox() {
            public void offer(Placement placement, AgentMessage message) { inbox.offer(placement, message); }
            public List<AgentMessage> claim(Placement placement) { return inbox.claim(placement); }
            public void markConsumed(List<AgentMessage> messages) { inbox.markConsumed(messages); }
            public void settleRun(RunTermination termination) {
                assertThat(termination).isEqualTo(RunTermination.INTERNAL_FAILURE);
                inbox.settleRun(termination);
                settlements.incrementAndGet();
            }
        };
        try (var runner = new AgentLoopRunner(AgentRunnerOptions.builder().clock(clock).executor(workers)
                .maxConcurrentRuns(1).build(), CausalCommitterFactory.none(), boundaries)) {
            var failed = runner.start(healthyAgent(), AgentRequest.text("first"), CausalCommitterFactory.none(),
                RunStepMaterializer.none(), ignored -> observedInbox);
            assertThatThrownBy(() -> failed.result().toCompletableFuture().get(5, TimeUnit.SECONDS)).cause()
                .isSameAs(initialFailure);
            assertThat(settlements).hasValue(1);
            if (initialFailure instanceof Error) {
                assertThat(escaped.get(5, TimeUnit.SECONDS)).isSameAs(initialFailure);
            }
            assertThat(runner.start(healthyAgent(), AgentRequest.text("successor")).result().toCompletableFuture()
                .get(5, TimeUnit.SECONDS).termination()).isEqualTo(RunTermination.COMPLETED);
            runner.close();
            assertThat(boundaries.isShutdown()).isTrue();
        } finally {
            workers.shutdownNow();
            boundaries.shutdownNow();
        }
    }

    @Test
    void inboxOpenErrorReleasesTheSingleRunPermit() throws Exception {
        var fatal = new AssertionError("inbox-open-fatal");
        try (var runner = new AgentLoopRunner(AgentRunnerOptions.builder().maxConcurrentRuns(1).build())) {
            assertThatThrownBy(() -> runner.start(healthyAgent(), AgentRequest.text("first"),
                CausalCommitterFactory.none(), RunStepMaterializer.none(), ignored -> { throw fatal; }))
                .isSameAs(fatal);
            assertThat(runner.start(healthyAgent(), AgentRequest.text("successor")).result().toCompletableFuture()
                .get(5, TimeUnit.SECONDS).termination()).isEqualTo(RunTermination.COMPLETED);
        }
    }

    @Test
    void executorErrorSettlesTheUnstartedInboxAndReleasesCapacity() throws Exception {
        var fatal = new AssertionError("executor-admission-fatal");
        var submissions = new AtomicInteger();
        var settlements = new AtomicInteger();
        Executor executor = task -> {
            if (submissions.getAndIncrement() == 0) throw fatal;
            task.run();
        };
        RunControlInbox inbox = settlementInbox(termination -> settlements.incrementAndGet());
        try (var runner = new AgentLoopRunner(AgentRunnerOptions.builder().executor(executor)
                .maxConcurrentRuns(1).build())) {
            assertThatThrownBy(() -> runner.start(healthyAgent(), AgentRequest.text("first"),
                CausalCommitterFactory.none(), RunStepMaterializer.none(), ignored -> inbox)).isSameAs(fatal);
            assertThat(settlements).hasValue(1);
            assertThat(runner.start(healthyAgent(), AgentRequest.text("successor")).result().toCompletableFuture()
                .get(5, TimeUnit.SECONDS).termination()).isEqualTo(RunTermination.COMPLETED);
        }
    }

    @Test
    void rejectedExecutorSettlementErrorRemainsFatalWithoutLeakingCapacity() throws Exception {
        var rejected = new RejectedExecutionException("executor-rejected");
        var fatal = new AssertionError("unstarted-inbox-settlement-fatal");
        var submissions = new AtomicInteger();
        Executor executor = task -> {
            if (submissions.getAndIncrement() == 0) throw rejected;
            task.run();
        };
        RunControlInbox inbox = settlementInbox(termination -> { throw fatal; });
        try (var runner = new AgentLoopRunner(AgentRunnerOptions.builder().executor(executor)
                .maxConcurrentRuns(1).build())) {
            assertThatThrownBy(() -> runner.start(healthyAgent(), AgentRequest.text("first"),
                CausalCommitterFactory.none(), RunStepMaterializer.none(), ignored -> inbox)).isSameAs(fatal);
            assertThat(fatal.getSuppressed()).contains(rejected);
            assertThat(runner.start(healthyAgent(), AgentRequest.text("successor")).result().toCompletableFuture()
                .get(5, TimeUnit.SECONDS).termination()).isEqualTo(RunTermination.COMPLETED);
        }
    }

    @Test
    void inlineFatalExecutionReturnsExactlyOnePermitBeforeASuccessorOwnsIt() throws Exception {
        var fatal = new AssertionError("inline-initial-clock-fatal");
        var clockReads = new AtomicInteger();
        Clock clock = new Clock() {
            public ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(ZoneId zone) { return this; }
            public Instant instant() {
                if (clockReads.getAndIncrement() == 0) throw fatal;
                return Instant.now();
            }
        };
        var submissions = new AtomicInteger();
        ExecutorService workers = Executors.newSingleThreadExecutor();
        Executor executor = task -> {
            if (submissions.getAndIncrement() == 0) task.run();
            else workers.execute(task);
        };
        var pending = new CompletableFuture<ModelResponse>();
        var entered = new CountDownLatch(1);
        Agent waiting = Agent.builder().id("waiting-after-fatal").instructions("Answer")
            .model(model((request, context) -> { entered.countDown(); return pending; })).build();
        try (var runner = new AgentLoopRunner(AgentRunnerOptions.builder().clock(clock).executor(executor)
                .maxConcurrentRuns(1).build())) {
            assertThatThrownBy(() -> runner.start(healthyAgent(), AgentRequest.text("first"))).isSameAs(fatal);
            var successor = runner.start(waiting, AgentRequest.text("hold capacity"));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> runner.start(healthyAgent(), AgentRequest.text("must not fit")))
                .isInstanceOf(RejectedExecutionException.class)
                .hasMessage("Maximum concurrent Agent runs were reached");
            pending.complete(answer(ModelUsage.zero()));
            assertThat(successor.result().toCompletableFuture().get(5, TimeUnit.SECONDS).termination())
                .isEqualTo(RunTermination.COMPLETED);
            assertThat(runner.start(healthyAgent(), AgentRequest.text("after release")).result().toCompletableFuture()
                .get(5, TimeUnit.SECONDS).termination()).isEqualTo(RunTermination.COMPLETED);
        } finally {
            pending.complete(answer(ModelUsage.zero()));
            workers.shutdownNow();
        }
    }

    private static RunControlInbox settlementInbox(Consumer<RunTermination> settled) {
        RunControlInbox inbox = RunControlInbox.inMemory();
        return new RunControlInbox() {
            public void offer(Placement placement, AgentMessage message) { inbox.offer(placement, message); }
            public List<AgentMessage> claim(Placement placement) { return inbox.claim(placement); }
            public void markConsumed(List<AgentMessage> messages) { inbox.markConsumed(messages); }
            public void settleRun(RunTermination termination) {
                assertThat(termination).isEqualTo(RunTermination.INTERNAL_FAILURE);
                inbox.settleRun(termination);
                settled.accept(termination);
            }
        };
    }

    private static RunModelCallScope.Call submit(RunModelCallScope scope, String call, AgentModel model) {
        return scope.submit(TurnId.of(call), model, new ModelRequest(List.of(AgentMessage.user(MessageId.of("input"), call)),
            List.of(), Map.of()), Optional.empty(), RunStepAuthority.UNRESTRICTED, ignored -> {});
    }
    private static Agent healthyAgent() {
        return Agent.builder().id("healthy").instructions("Answer")
            .model(model((request, context) -> CompletableFuture.completedFuture(answer(ModelUsage.zero())))).build();
    }
    private static ModelResponse answer(ModelUsage usage) {
        return response(AgentMessage.assistant(MessageId.of("answer"), "done", List.of()), usage);
    }
    private static ModelResponse response(AgentMessage message, ModelUsage usage) {
        return new ModelResponse(message, Optional.empty(), ModelResponseStatus.COMPLETE, "stop", usage, Map.of());
    }
    private static AgentModel model(BiFunction<ModelRequest, ModelCallContext, CompletionStage<ModelResponse>> generate) {
        return new AgentModel() {
            public String id() { return "terminal-test-model"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink) {
                return generate.apply(request, context);
            }
        };
    }
}
