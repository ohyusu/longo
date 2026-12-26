package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.UsageEvidencePolicy;
import static org.assertj.core.api.Assertions.*;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.runtime.*;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.core.causal.AgentLoopState;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class RunModelCallScopeTest {
    enum Settlement { WITHIN_BUDGET, OVER_BUDGET, SOURCE_REVOKED, OWNER_CLOSED }

    @ParameterizedTest
    @EnumSource(Settlement.class)
    void sideCallSettlingDuringAdmissionNeverConsumesAnotherPermit(Settlement settlement) {
        var scope = scope(RunLimits.builder().maxInputTokens(10).build(), Runnable::run);
        var pending = new CompletableFuture<ModelResponse>();
        var side = submit(scope, "summary", model(context -> pending));
        var admissions = new AtomicInteger();
        var rechecks = new AtomicInteger();
        var entries = new AtomicInteger();
        var authority = new RunStepAuthority() {
            public AdmissionDecision admitProvider(ModelRequest request, ModelCallContext context) {
                assertThat(Thread.holdsLock(scope)).isFalse();
                assertThat(admissions.incrementAndGet()).isOne();
                pending.complete(answer("summary", settlement == Settlement.OVER_BUDGET ? 11 : 2, 1));
                if (settlement == Settlement.OWNER_CLOSED) scope.revoke("Session closed");
                return AdmissionDecision.accept();
            }
            public AdmissionDecision recheckProvider() {
                assertThat(Thread.holdsLock(scope)).isFalse();
                rechecks.incrementAndGet();
                return settlement == Settlement.SOURCE_REVOKED
                        ? AdmissionDecision.reject("context.source-invalidated", "Source was revoked")
                        : AdmissionDecision.accept();
            }
            public AdmissionDecision observeProvider(ModelResponse response) { throw new AssertionError(); }
        };
        var main = model(context -> {
            entries.incrementAndGet();
            return CompletableFuture.completedFuture(answer("main", 3, 1));
        });
        var request = new ModelRequest(List.of(AgentMessage.user(MessageId.of("input"), "main")), List.of(), Map.of());
        var call = scope.submitMain(TurnId.of("main"), main, request, Optional.empty(), authority, ignored -> {});
        if (settlement == Settlement.WITHIN_BUDGET) {
            assertThat(call.result().toCompletableFuture().join().message().requireTextOnly()).isEqualTo("main");
            assertThat(scope.snapshot().usage().inputTokens()).isEqualTo(5);
        } else if (settlement == Settlement.OVER_BUDGET) {
            assertThatThrownBy(() -> call.result().toCompletableFuture().join()).cause()
                    .isInstanceOfSatisfying(AgentLoopState.Failure.class,
                            failure -> assertThat(failure.reasonCode()).isEqualTo("budget.input-tokens"));
        } else {
            String reason = settlement == Settlement.OWNER_CLOSED ? "run.cancelled" : "context.source-invalidated";
            assertThatThrownBy(() -> call.result().toCompletableFuture().join()).cause()
                    .isInstanceOfSatisfying(RunStop.class,
                            failure -> assertThat(failure.reasonCode()).isEqualTo(reason));
        }
        assertThat(side.result().toCompletableFuture()).isDone();
        assertThat(scope.submitMain(call.callId(), main, request, Optional.empty(), authority, ignored -> {})).isSameAs(call);
        assertThat(admissions).hasValue(1);
        assertThat(rechecks).hasValue(settlement == Settlement.OVER_BUDGET || settlement == Settlement.OWNER_CLOSED ? 0 : 1);
        assertThat(entries).hasValue(settlement == Settlement.WITHIN_BUDGET ? 1 : 0);
        assertThat(call.possiblyStarted()).isEqualTo(settlement == Settlement.WITHIN_BUDGET);
    }

    @Test
    void mainAndSideCompeteForLastLogicalSlotAndOriginalReplayNeverDoubleCounts() throws Exception {
        var entries = new AtomicInteger();
        var response = new CompletableFuture<ModelResponse>();
        var model = model(context -> { entries.incrementAndGet(); return response; });
        var scope = scope(RunLimits.builder().maxProviderTurns(1).build(), Runnable::run);
        var gate = new CyclicBarrier(3);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var main = pool.submit(() -> { gate.await(5, TimeUnit.SECONDS); return submit(scope, "main", model); });
            var side = pool.submit(() -> { gate.await(5, TimeUnit.SECONDS); return submit(scope, "side", model); });
            gate.await(5, TimeUnit.SECONDS);
            RunModelCallScope.Call winner = null;
            int rejected = 0;
            for (var future : List.of(main, side)) {
                try { winner = future.get(5, TimeUnit.SECONDS); }
                catch (ExecutionException failure) {
                    assertThat(failure.getCause()).isInstanceOf(RunStop.class);
                    assertThat(((RunStop) failure.getCause()).reasonCode()).isEqualTo("budget.provider-turns");
                    rejected++;
                }
            }
            assertThat(rejected).isEqualTo(1);
            assertThat(entries).hasValue(1);
            assertThat(scope.snapshot().admittedCalls()).isEqualTo(1);
            response.complete(answer("winner", 2, 1));
            var accepted = winner.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            for (int replay = 0; replay < 2; replay++) {
                assertThat(submit(scope, winner.callId().value(), model)).isSameAs(winner);
                assertThat(winner.result().toCompletableFuture().join()).isEqualTo(accepted);
            }
            assertThat(entries).hasValue(1);
            assertThat(scope.snapshot().usage()).isEqualTo(accepted.usage());
        } finally { pool.shutdownNow(); assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue(); }
    }

    @Test
    void cumulativeTokensRejectSecondCandidateButRetainBothObservations() throws Exception {
        assertCumulativeRejection(RunLimits.builder().maxInputTokens(10).build(), answer("first", 6, 1),
                answer("second", 6, 1), "budget.input-tokens");
    }

    @Test
    void cumulativeOutputRejectsSecondCandidateButRetainsBothObservations() throws Exception {
        assertCumulativeRejection(RunLimits.builder().maxOutputCharacters(100).build(), answer("a".repeat(50), 1, 1),
                answer("b".repeat(50), 1, 1), "budget.output-characters");
    }

    private void assertCumulativeRejection(RunLimits limits, ModelResponse first, ModelResponse second, String code)
            throws Exception {
        var pending = Map.of("main", new CompletableFuture<ModelResponse>(), "side", new CompletableFuture<ModelResponse>());
        var scope = scope(limits, Runnable::run);
        var model = model(context -> pending.get(context.turnId().value()));
        var main = submit(scope, "main", model);
        var side = submit(scope, "side", model);
        pending.get("main").complete(first);
        assertThat(main.result().toCompletableFuture().get(5, TimeUnit.SECONDS)).isEqualTo(first);
        pending.get("side").complete(second);
        assertThatThrownBy(() -> side.result().toCompletableFuture().get(5, TimeUnit.SECONDS))
            .cause().isInstanceOfSatisfying(AgentLoopState.Failure.class,
                failure -> assertThat(failure.reasonCode()).isEqualTo(code));
        assertThat(side.usage()).isEqualTo(second.usage());
        assertThat(scope.snapshot().usage()).isEqualTo(first.usage().plus(second.usage()));
        assertThat(scope.snapshot().unresolvedCalls()).isZero();
        assertThat(submit(scope, "side", model)).isSameAs(side);
        assertThat(scope.snapshot().usage()).isEqualTo(first.usage().plus(second.usage()));
    }

    @Test
    void normalFreezeAllowsAlreadyAdmittedQueuedCallAndNeverMutatesFrozenResult() throws Exception {
        var queue = new ArrayList<Runnable>();
        var entries = new AtomicInteger();
        var scope = scope(RunLimits.defaults(), queue::add);
        var model = model(context -> { entries.incrementAndGet(); return CompletableFuture.completedFuture(answer("late", 3, 2)); });
        var original = submit(scope, "side", model);
        var frozen = scope.freeze();
        assertThat(frozen.unresolvedCalls()).isEqualTo(1);
        assertThat(frozen.usage().complete()).isFalse();
        assertThatThrownBy(() -> submit(scope, "new", model)).isInstanceOf(RunStop.class);
        queue.get(0).run();
        assertThat(original.result().toCompletableFuture().get(5, TimeUnit.SECONDS).message().requireTextOnly()).isEqualTo("late");
        assertThat(entries).hasValue(1);
        assertThat(scope.snapshot().usage().inputTokens()).isEqualTo(3);
        assertThat(scope.snapshot().usage().complete()).isTrue();
        assertThat(scope.freeze()).isSameAs(frozen);
        assertThat(frozen.usage().inputTokens()).isZero();
        assertThat(submit(scope, "side", model)).isSameAs(original);
    }

    @Test
    void explicitRevocationPreventsQueuedProviderAndKeepsStartedOutcomeUnknownWithLateUsage() throws Exception {
        var queue = new ArrayList<Runnable>();
        var entries = new AtomicInteger();
        var cancellationRequests = new AtomicInteger();
        var pending = new CompletableFuture<ModelResponse>() {
            @Override public boolean cancel(boolean mayInterruptIfRunning) {
                cancellationRequests.incrementAndGet();
                return false; // Physical work can outlive a rejected cancellation request.
            }
        };
        var model = model(context -> { entries.incrementAndGet(); return pending; });
        var before = scope(RunLimits.defaults(), queue::add);
        var queued = submit(before, "queued", model);
        before.revoke("owner-closed");
        queue.get(0).run();
        assertThat(entries).hasValue(0);
        assertThat(queued.possiblyStarted()).isFalse();
        assertThatThrownBy(() -> queued.result().toCompletableFuture().join()).cause()
            .isInstanceOfSatisfying(RunStop.class, failure -> {
                assertThat(failure.termination()).isEqualTo(RunTermination.CANCELLED);
                assertThat(failure.reasonCode()).isEqualTo("run.cancelled");
            });
        var after = scope(RunLimits.defaults(), Runnable::run);
        var started = submit(after, "started", model);
        assertThat(entries).hasValue(1);
        after.revoke("owner-closed");
        var frozen = after.freeze();
        assertThat(started.possiblyStarted()).isTrue();
        assertThatThrownBy(() -> started.result().toCompletableFuture().join()).cause()
            .isInstanceOfSatisfying(RunStop.class, failure -> {
                assertThat(failure.termination()).isEqualTo(RunTermination.MODEL_OUTCOME_UNKNOWN);
                assertThat(failure.reasonCode()).isEqualTo("model.cancelled-outcome-unknown");
            });
        assertThat(cancellationRequests.get()).isPositive();
        assertThat(pending.complete(answer("late-observation", 9, 4))).isTrue();
        assertThat(after.snapshot().usage().inputTokens()).isEqualTo(9);
        assertThat(frozen.usage().inputTokens()).isZero();
        assertThat(frozen.usage().complete()).isFalse();
        assertThatThrownBy(started::requireAdoption).isInstanceOf(RunStop.class);
    }

    @Test
    void originalRunnerUsesSameScopeAndSideUsageCannotMutateItsTerminalResult() throws Exception {
        var retained = new AtomicReference<RunModelCallScope>();
        var side = new AtomicReference<RunModelCallScope.Call>();
        var pending = new CompletableFuture<ModelResponse>();
        AgentModel sideModel = model(context -> pending);
        AgentModel mainModel = model(context -> CompletableFuture.completedFuture(answer("main", 2, 1)));
        Agent agent = Agent.builder().id("shared-run").instructions("Answer").model(mainModel).build();
        try (var runner = new AgentLoopRunner(AgentRunnerOptions.defaults())) {
            var handle = runner.start(agent, AgentRequest.text("go"), CausalCommitterFactory.none(),
                    RunStepMaterializer.none(), RunControlInboxFactory.inMemory(), scope -> {
                        retained.set(scope); side.set(submit(scope, "summary", sideModel));
                    });
            var result = handle.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(result.usage().inputTokens()).isEqualTo(2);
            assertThat(result.usage().complete()).isFalse();
            assertThat(side.get().context().runId()).isEqualTo(result.runId());
            assertThat(side.get().context().deadline()).isEqualTo(retained.get().deadline());
            pending.complete(answer("summary", 7, 3));
            side.get().result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(retained.get().snapshot().usage().inputTokens()).isEqualTo(9);
            assertThat(result.usage().inputTokens()).isEqualTo(2);
            assertThat(result.usage().complete()).isFalse();
        }
    }

    @Test
    void originalRunnerCannotBypassSideCallsLogicalReservation() throws Exception {
        var mainEntries = new AtomicInteger();
        AgentModel mainModel = model(context -> { mainEntries.incrementAndGet(); return CompletableFuture.completedFuture(answer("main", 1, 1)); });
        AgentModel sideModel = model(context -> CompletableFuture.completedFuture(answer("summary", 2, 1)));
        Agent agent = Agent.builder().id("single-slot").instructions("Answer").model(mainModel).build();
        try (var runner = new AgentLoopRunner(AgentRunnerOptions.defaults())) {
            var result = runner.start(agent, AgentRequest.text("go").withLimits(RunLimits.builder().maxProviderTurns(1).build()),
                    CausalCommitterFactory.none(), RunStepMaterializer.none(), RunControlInboxFactory.inMemory(),
                    scope -> submit(scope, "summary", sideModel).result().toCompletableFuture()
                        .orTimeout(5, TimeUnit.SECONDS).join()).result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(result.termination()).isEqualTo(RunTermination.LIMIT_REACHED);
            assertThat(mainEntries).hasValue(0);
            assertThat(result.usage().inputTokens()).isEqualTo(2);
        }
    }

    @Test
    void sameNameReplacementModelCannotReplayOriginalBinding() throws Exception {
        var scope = scope(RunLimits.defaults(), Runnable::run);
        var original = model(context -> CompletableFuture.completedFuture(answer("original", 1, 1)));
        var replacementEntries = new AtomicInteger();
        var replacement = model(context -> { replacementEntries.incrementAndGet(); return CompletableFuture.completedFuture(answer("replacement", 2, 2)); });
        var call = submit(scope, "stable", original);
        call.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertThatThrownBy(() -> submit(scope, "stable", replacement)).isInstanceOf(IllegalStateException.class);
        assertThat(replacementEntries).hasValue(0);
        assertThat(submit(scope, "stable", original)).isSameAs(call);
    }

    @Test
    void lateResponseCannotWinBeforeDelayedTimerRunsButOriginalSuccessSurvivesDeadline() throws Exception {
        var now = new AtomicReference<>(Instant.parse("2026-10-27T00:00:00Z"));
        Clock clock = new Clock() {
            public ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(ZoneId zone) { return this; }
            public Instant instant() { return now.get(); }
        };
        var scope = new RunModelCallScope(RunId.of("deadline-run"), RunLimits.defaults(), now.get().plusSeconds(30), clock,
                new BoundaryInvoker(Runnable::run), () -> false);
        var pending = new CompletableFuture<ModelResponse>();
        var early = submit(scope, "early", model(context -> CompletableFuture.completedFuture(answer("early", 1, 1))));
        early.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        var late = submit(scope, "late", model(context -> pending));
        now.set(now.get().plusSeconds(31));
        pending.complete(answer("late", 7, 4));
        assertThatThrownBy(() -> late.result().toCompletableFuture().get(5, TimeUnit.SECONDS)).cause()
            .isInstanceOfSatisfying(RunStop.class, failure -> assertThat(failure.reasonCode()).isEqualTo("budget.duration"));
        assertThat(scope.snapshot().usage().inputTokens()).isEqualTo(8);
        assertThatCode(early::requireAdoption).doesNotThrowAnyException();
    }

    @Test
    void strictProfileIgnoresOrdinaryPendingForBudgetDecisionsButReportsIncompleteSnapshot() throws Exception {
        var scope = scope(RunLimits.builder().usageEvidencePolicy(UsageEvidencePolicy.REQUIRE_COMPLETE).build(), Runnable::run);
        var pending = new CompletableFuture<ModelResponse>();
        var side = submit(scope, "side", model(context -> pending));
        var main = submit(scope, "main", model(context -> CompletableFuture.completedFuture(answer("main", 2, 1))));
        main.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertThat(scope.snapshot().usage().complete()).isFalse();
        pending.complete(answer("side", 3, 2));
        side.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertThat(scope.snapshot().usage()).isEqualTo(new ModelUsage(5, 3, new BigDecimal("0.2")));
    }

    @Test
    void cancellingOneQueuedSideCallDoesNotRevokeTheMainCall() throws Exception {
        var queue = new ArrayList<Runnable>();
        var sideEntries = new AtomicInteger();
        var mainEntries = new AtomicInteger();
        var scope = scope(RunLimits.defaults(), queue::add);
        var side = submit(scope, "side", model(context -> { sideEntries.incrementAndGet(); return CompletableFuture.completedFuture(answer("side", 1, 1)); }));
        var main = submit(scope, "main", model(context -> { mainEntries.incrementAndGet(); return CompletableFuture.completedFuture(answer("main", 2, 1)); }));
        assertThat(side.cancel("x".repeat(512))).isTrue();
        assertThat(side.cancel("operation-cancelled")).isFalse();
        assertThat(side.context().cancellationToken().isCancellationRequested()).isTrue();
        assertThat(main.context().cancellationToken().isCancellationRequested()).isFalse();
        queue.forEach(Runnable::run);
        main.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertThat(sideEntries).hasValue(0);
        assertThat(mainEntries).hasValue(1);
        assertThat(scope.snapshot().revoked()).isFalse();
        assertThat(scope.snapshot().usage().inputTokens()).isEqualTo(2);
    }

    @Test
    void settledCallsReleaseTheirOriginalRunBeforeTheLongDeadline() throws Exception {
        for (String outcome : List.of("success", "failure", "cancel")) {
            var collected = new java.lang.ref.ReferenceQueue<RunModelCallScope>();
            var original = settledScopeReference(outcome, collected);
            for (int attempt = 0; attempt < 40 && !original.refersTo(null); attempt++) {
                System.gc();
                collected.remove(25);
            }
            assertThat(original.refersTo(null))
                    .as("A settled %s call must not retain its original Run until the deadline", outcome).isTrue();
        }
    }

    private static java.lang.ref.WeakReference<RunModelCallScope> settledScopeReference(String outcome,
            java.lang.ref.ReferenceQueue<RunModelCallScope> collected) {
        var limits = RunLimits.builder().maxDuration(Duration.ofHours(1)).build();
        var scope = new RunModelCallScope(RunId.of("retention-" + outcome), limits,
                Instant.now().plusSeconds(3600), Clock.systemUTC(), new BoundaryInvoker(Runnable::run), () -> false);
        var pending = new CompletableFuture<ModelResponse>();
        var original = submit(scope, "retained-call", model(context -> pending));
        assertThat(original.result().toCompletableFuture().isDone()).isFalse();
        switch (outcome) {
            case "success" -> pending.complete(answer("complete", 1, 1));
            case "failure" -> pending.completeExceptionally(new ModelExecutionException(
                    ModelFailureKind.KNOWN_FAILURE, "KNOWN_TEST_FAILURE", "known failure", null, Optional.empty()));
            case "cancel" -> original.cancel("owner-cancelled");
            default -> throw new AssertionError(outcome);
        }
        original.result().toCompletableFuture().handle((value, failure) -> null).join();
        return new java.lang.ref.WeakReference<>(scope, collected);
    }

    @Test
    void pendingUnawaitedCallStillSelectsItsOriginalDeadlineOutcome() throws Exception {
        var now = new AtomicReference<>(Instant.parse("2026-11-18T00:00:00Z"));
        Clock clock = new Clock() {
            public ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(ZoneId zone) { return this; }
            public Instant instant() { return now.get(); }
        };
        Instant deadline = now.get().plusMillis(50);
        var scope = new RunModelCallScope(RunId.of("unawaited-deadline"), RunLimits.defaults(), deadline, clock,
                new BoundaryInvoker(Runnable::run), () -> false);
        var pending = new CompletableFuture<ModelResponse>();
        var original = submit(scope, "pending", model(context -> pending));
        assertThat(original.possiblyStarted()).isTrue();
        now.set(deadline);
        try {
            assertThatThrownBy(() -> original.result().toCompletableFuture().get(5, TimeUnit.SECONDS)).cause()
                    .isInstanceOfSatisfying(RunStop.class, failure -> {
                        assertThat(failure.termination()).isEqualTo(RunTermination.MODEL_OUTCOME_UNKNOWN);
                        assertThat(failure.reasonCode()).isEqualTo("model.timeout-outcome-unknown");
                    });
            assertThat(scope.snapshot().admittedCalls()).isEqualTo(1);
        } finally {
            scope.revoke("test-finished");
        }
    }

    private static RunModelCallScope scope(RunLimits limits, Executor executor) {
        return new RunModelCallScope(RunId.of("original-run"), limits, Instant.now().plusSeconds(30), Clock.systemUTC(),
                new BoundaryInvoker(executor), () -> false);
    }
    private static RunModelCallScope.Call submit(RunModelCallScope scope, String id, AgentModel model) {
        return scope.submit(TurnId.of(id), model, new ModelRequest(List.of(AgentMessage.user(MessageId.of("input"), id)),
                List.of(), Map.of()), Optional.empty(), RunStepAuthority.UNRESTRICTED, ignored -> {});
    }
    private static ModelResponse answer(String text, long input, long output) {
        return new ModelResponse(AgentMessage.assistant(MessageId.of("answer"), text, List.of()), Optional.empty(),
                ModelResponseStatus.COMPLETE, "stop", new ModelUsage(input, output, new BigDecimal("0.1")), Map.of());
    }
    private static AgentModel model(Function<ModelCallContext, CompletionStage<ModelResponse>> operation) {
        return new AgentModel() {
            public String id() { return "scope-model"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink) {
                return operation.apply(context);
            }
        };
    }
}
