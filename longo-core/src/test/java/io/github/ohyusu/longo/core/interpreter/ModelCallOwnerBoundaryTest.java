package io.github.ohyusu.longo.core.interpreter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.event.AgentEventCodes;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCallOccurrence;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentRunState;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class ModelCallOwnerBoundaryTest {
    @Test
    void cancellingDetachedObservationDoesNotCancelOriginalCallOrProvider() {
        var pending = new CompletableFuture<ModelResponse>();
        var entries = new AtomicInteger();
        var scope = scope(new MutableClock(), Runnable::run);
        var call = submit(scope, "detached", model(context -> {
            entries.incrementAndGet();
            return pending;
        }));

        var detached = call.result().toCompletableFuture();
        assertThat(detached.cancel(true)).isTrue();
        assertThat(pending).isNotDone();
        assertThat(call.result().toCompletableFuture()).isNotDone();

        var response = answer("original");
        assertThat(pending.complete(response)).isTrue();
        assertThat(call.result().toCompletableFuture().join()).isSameAs(response);
        assertThat(pending).isNotCancelled();
        assertThat(entries).hasValue(1);
        assertThat(scope.snapshot().admittedCalls()).isEqualTo(1);
    }

    @Test
    void rawCancellationCallbackCanReadTheAlreadyPublishedOriginalResult() throws Exception {
        var pending = new CompletableFuture<ModelResponse>();
        var scope = scope(new MutableClock(), Runnable::run);
        var call = submit(scope, "cancel-callback", model(context -> pending));
        var callbackFailure = new AtomicReference<Throwable>();
        pending.whenComplete((response, failure) -> callbackFailure.set(failure(call)));
        // A regressed synchronous cycle must fail this test within a bound and
        // must not leave a non-daemon worker preventing the test process from exiting.
        var executor = Executors.newSingleThreadExecutor(task -> {
            var thread = new Thread(task, "model-owner-cancel-callback");
            thread.setDaemon(true);
            return thread;
        });
        try {
            var cancelled = executor.submit(() -> call.cancel("owner-cancel"));
            assertThat(cancelled.get(5, TimeUnit.SECONDS)).isTrue();
            var selected = assertStop(call, RunTermination.MODEL_OUTCOME_UNKNOWN,
                    "model.cancelled-outcome-unknown");
            assertThat(callbackFailure.get()).isSameAs(selected);
            assertThat(pending).isCancelled();
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void originalCallCancellationReachesRawFutureAndKeepsItsSelectedUnknownResult() {
        var pending = new CompletableFuture<ModelResponse>();
        var scope = scope(new MutableClock(), Runnable::run);
        var call = submit(scope, "cancel", model(context -> pending));

        assertThat(call.cancel("original-owner-cancel")).isTrue();
        var selected = assertStop(call, RunTermination.MODEL_OUTCOME_UNKNOWN, "model.cancelled-outcome-unknown");
        assertThat(pending).isCancelled();
        assertThat(call.result().toCompletableFuture()).isNotCancelled();
        assertThat(call.cancel("later-cancel")).isFalse();
        scope.revoke("later-owner-close");
        assertThat(failure(call)).isSameAs(selected);
        assertThatThrownBy(() -> call.await(CompletableFuture.completedFuture(null))).isSameAs(selected);
    }

    @Test
    void revocationBeforeInvocationBindingStillCancelsRawFutureWithoutRedispatch() {
        var pending = new CompletableFuture<ModelResponse>();
        var entries = new AtomicInteger();
        var owner = new AtomicReference<RunModelCallScope>();
        Executor beforeBinding = task -> {
            task.run();
            owner.get().revoke("closed-before-invoke-return");
        };
        var scope = scope(new MutableClock(), beforeBinding);
        owner.set(scope);
        var model = model(context -> {
            entries.incrementAndGet();
            return pending;
        });

        var call = submit(scope, "late-binding", model);
        var selected = assertStop(call, RunTermination.MODEL_OUTCOME_UNKNOWN, "model.cancelled-outcome-unknown");
        assertThat(call.possiblyStarted()).isTrue();
        assertThat(pending).isCancelled();
        assertThat(submit(scope, "late-binding", model)).isSameAs(call);
        assertThat(failure(call)).isSameAs(selected);
        assertThat(entries).hasValue(1);
    }

    @Test
    void revocationInsideSynchronousProviderPrefixCancelsTheLaterReturnedRawFuture() {
        var pending = new CompletableFuture<ModelResponse>();
        var entries = new AtomicInteger();
        var scope = scope(new MutableClock(), Runnable::run);
        var call = submit(scope, "late-raw-stage", model(context -> {
            entries.incrementAndGet();
            scope.revoke("closed-before-provider-stage-return");
            return pending;
        }));

        assertStop(call, RunTermination.MODEL_OUTCOME_UNKNOWN, "model.cancelled-outcome-unknown");
        assertThat(pending).isCancelled();
        assertThat(entries).hasValue(1);
        assertThat(call.cancel("duplicate")).isFalse();
    }

    @Test
    void responseDuringAnotherCallsRevocationPublicationKeepsCanonicalCancellation() {
        var firstRaw = new CompletableFuture<ModelResponse>();
        var secondRaw = new CompletableFuture<ModelResponse>();
        var scope = scope(new MutableClock(), Runnable::run);
        var first = submit(scope, "revoke-first", model(context -> firstRaw));
        var second = submit(scope, "revoke-second", model(context -> secondRaw));
        var response = answer("observed-during-revoke");
        var completedDuringRevocation = new AtomicBoolean();
        first.result().whenComplete((ignored, failure) ->
                completedDuringRevocation.set(secondRaw.complete(response)));

        scope.revoke("original-owner-close");

        assertThat(completedDuringRevocation).isTrue();
        assertStop(first, RunTermination.MODEL_OUTCOME_UNKNOWN, "model.cancelled-outcome-unknown");
        assertStop(second, RunTermination.MODEL_OUTCOME_UNKNOWN, "model.cancelled-outcome-unknown");
        assertThat(second.usage()).isEqualTo(response.usage());
        assertThat(firstRaw).isCancelled();
    }

    @Test
    void originalCancellationTokenBeforeQueuedDispatchSelectsKnownCancellation() {
        var queue = new ArrayList<Runnable>();
        var cancelled = new AtomicBoolean();
        var entries = new AtomicInteger();
        var clock = new MutableClock();
        var scope = new RunModelCallScope(RunId.of("queued-owner"), RunLimits.defaults(),
                clock.instant().plusSeconds(30), clock, new BoundaryInvoker(queue::add), cancelled::get);
        var call = submit(scope, "queued-cancel", model(context -> {
            entries.incrementAndGet();
            return CompletableFuture.completedFuture(answer("must-not-dispatch"));
        }));

        cancelled.set(true);
        queue.remove(0).run();
        var selected = assertStop(call, RunTermination.CANCELLED, "run.cancelled");
        scope.revoke("matching-original-owner-cancellation");

        assertThat(entries).hasValue(0);
        assertThat(call.possiblyStarted()).isFalse();
        assertThat(call.usage()).isEqualTo(ModelUsage.zero());
        assertThat(failure(call)).isSameAs(selected);
    }

    @Test
    void originalRunnerProjectsKnownCancellationConsistentlyToResultStateAndEvents() throws Exception {
        var entered = new CountDownLatch(1);
        var pending = new CompletableFuture<ModelResponse>();
        var agent = Agent.builder().id("known-cancel-owner").instructions("Answer")
                .model(model(context -> {
                    context.occurrence().reportNotDispatched();
                    entered.countDown();
                    return pending;
                })).build();
        var events = new CopyOnWriteArrayList<AgentEvent>();
        var streamFinished = new CountDownLatch(1);
        var streamFailure = new AtomicReference<Throwable>();
        try (var runner = new AgentLoopRunner(AgentRunnerOptions.defaults())) {
            var handle = runner.start(agent, AgentRequest.text("go"));
            handle.events().subscribe(new Flow.Subscriber<AgentEvent>() {
                @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
                @Override public void onNext(AgentEvent event) { events.add(event); }
                @Override public void onError(Throwable failure) {
                    streamFailure.set(failure);
                    streamFinished.countDown();
                }
                @Override public void onComplete() { streamFinished.countDown(); }
            });
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(handle.cancel("original-owner-cancel").toCompletableFuture().get(5, TimeUnit.SECONDS).accepted())
                    .isTrue();

            var result = handle.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(result.termination()).isEqualTo(RunTermination.CANCELLED);
            assertThat(handle.state()).isEqualTo(AgentRunState.CANCELLED);
            assertThat(streamFinished.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(streamFailure.get()).isNull();
            assertThat(events).extracting(AgentEvent::code)
                    .contains(AgentEventCodes.CANCEL_ACCEPTED, AgentEventCodes.RUN_CANCELLED)
                    .doesNotContain(AgentEventCodes.RUN_FAILED, AgentEventCodes.RUN_COMPLETED,
                            AgentEventCodes.MODEL_OUTCOME_UNKNOWN);
            assertThat(pending).isCancelled();
        }
    }

    @Test
    void cancellationUsesOriginalProofOfNoActivePhysicalAttempt() {
        for (var phase : knownPhases()) {
            var pending = new CompletableFuture<ModelResponse>();
            var scope = scope(new MutableClock(), Runnable::run);
            var call = submit(scope, "known-cancel-" + phase, model(context -> {
                report(context.occurrence(), phase);
                return pending;
            }));

            assertThat(call.possiblyStarted()).isTrue();
            assertThat(call.context().occurrence().snapshot().provesNoActiveAttempt()).isTrue();
            assertThat(call.cancel("owner-cancel")).isTrue();
            assertStop(call, RunTermination.CANCELLED, "run.cancelled");
            assertThat(pending).isCancelled();
        }
    }

    @Test
    void elapsedDeadlineUsesOriginalProofOfNoActivePhysicalAttempt() {
        for (var phase : knownPhases()) {
            var pending = new CompletableFuture<ModelResponse>();
            var clock = new MutableClock();
            var scope = scope(clock, Runnable::run);
            var call = submit(scope, "known-deadline-" + phase, model(context -> {
                report(context.occurrence(), phase);
                return pending;
            }));

            clock.advancePastDeadline();
            assertThatThrownBy(() -> call.await(new CompletableFuture<>()))
                .isInstanceOfSatisfying(RunStop.class, stop -> {
                    assertThat(stop.termination()).isEqualTo(RunTermination.LIMIT_REACHED);
                    assertThat(stop.reasonCode()).isEqualTo("budget.duration");
                });
            var selected = assertStop(call, RunTermination.LIMIT_REACHED, "budget.duration");
            assertThat(pending).isCancelled();
            scope.revoke("late-cancellation");
            assertThat(failure(call)).isSameAs(selected);
        }
    }

    @Test
    void elapsedDeadlineRemainsUnknownWithoutPhysicalNonExecutionProof() {
        var pending = new CompletableFuture<ModelResponse>();
        var clock = new MutableClock();
        var scope = scope(clock, Runnable::run);
        var call = submit(scope, "unknown-deadline", model(context -> pending));

        assertThat(call.context().occurrence().snapshot().phase()).isEqualTo(ModelCallOccurrence.Phase.UNREPORTED);
        clock.advancePastDeadline();
        assertThatThrownBy(() -> call.await(new CompletableFuture<>()))
            .isInstanceOfSatisfying(RunStop.class, stop -> {
                assertThat(stop.termination()).isEqualTo(RunTermination.MODEL_OUTCOME_UNKNOWN);
                assertThat(stop.reasonCode()).isEqualTo("model.timeout-outcome-unknown");
            });
        assertStop(call, RunTermination.MODEL_OUTCOME_UNKNOWN, "model.timeout-outcome-unknown");
        assertThat(pending).isCancelled();
    }

    @Test
    void cancellationWakeupSelectsOriginalOwnerAndCancelsRawFuture() {
        var pending = new CompletableFuture<ModelResponse>();
        var scope = scope(new MutableClock(), Runnable::run);
        var call = submit(scope, "await-cancel", model(context -> pending));

        assertThatThrownBy(() -> call.await(CompletableFuture.completedFuture(null)))
            .isInstanceOfSatisfying(RunStop.class, stop -> {
                assertThat(stop.termination()).isEqualTo(RunTermination.MODEL_OUTCOME_UNKNOWN);
                assertThat(stop.reasonCode()).isEqualTo("model.cancelled-outcome-unknown");
            });
        assertStop(call, RunTermination.MODEL_OUTCOME_UNKNOWN, "model.cancelled-outcome-unknown");
        assertThat(pending).isCancelled();
    }

    @Test
    void selectedResponseSurvivesLateCancellationAndElapsedDeadline() {
        var clock = new MutableClock();
        var scope = scope(clock, Runnable::run);
        var response = answer("winner");
        var completed = CompletableFuture.completedFuture(response);
        var call = submit(scope, "response-winner", model(context -> completed));
        assertThat(call.result().toCompletableFuture().join()).isSameAs(response);

        clock.advancePastDeadline();
        scope.revoke("late-owner-close");
        assertThat(call.cancel("late-cancel")).isFalse();
        assertThat(call.await(CompletableFuture.completedFuture(null))).isSameAs(response);
        assertThat(call.result().toCompletableFuture().join()).isSameAs(response);
        assertThat(completed).isNotCancelled();
        assertThat(call.usage()).isEqualTo(response.usage());
    }

    @Test
    void selectedKnownProviderFailureSurvivesLateCancellationAndElapsedDeadline() {
        var clock = new MutableClock();
        var scope = scope(clock, Runnable::run);
        var usage = new ModelUsage(3, 2, new BigDecimal("0.1"));
        var original = new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "PROVIDER_REJECTED",
                "Original known rejection", null, Optional.of("provider-failure"), Optional.empty(), usage);
        var completed = CompletableFuture.<ModelResponse>failedFuture(original);
        var call = submit(scope, "failure-winner", model(context -> completed));
        assertThat(failure(call)).isSameAs(original);

        clock.advancePastDeadline();
        scope.revoke("late-owner-close");
        assertThat(call.cancel("late-cancel")).isFalse();
        assertThatThrownBy(() -> call.await(CompletableFuture.completedFuture(null))).isSameAs(original);
        assertThat(failure(call)).isSameAs(original);
        assertThat(completed).isNotCancelled();
        assertThat(call.usage()).isEqualTo(usage);
    }

    private static List<ModelCallOccurrence.Phase> knownPhases() {
        return List.of(ModelCallOccurrence.Phase.NOT_DISPATCHED, ModelCallOccurrence.Phase.BETWEEN_ATTEMPTS,
                ModelCallOccurrence.Phase.SETTLED_KNOWN);
    }

    private static void report(ModelCallOccurrence occurrence, ModelCallOccurrence.Phase phase) {
        if (phase == ModelCallOccurrence.Phase.NOT_DISPATCHED) {
            occurrence.reportNotDispatched();
        } else {
            var attempt = occurrence.beginAttempt();
            occurrence.settleKnown(attempt, phase == ModelCallOccurrence.Phase.BETWEEN_ATTEMPTS);
        }
    }

    private static RunStop assertStop(RunModelCallScope.Call call, RunTermination termination, String reason) {
        var failure = failure(call);
        assertThat(failure).isInstanceOfSatisfying(RunStop.class, stop -> {
            assertThat(stop.termination()).isEqualTo(termination);
            assertThat(stop.reasonCode()).isEqualTo(reason);
        });
        return (RunStop) failure;
    }

    private static Throwable failure(RunModelCallScope.Call call) {
        try {
            call.result().toCompletableFuture().join();
            throw new AssertionError("Expected the original call to retain its failure");
        } catch (CompletionException failure) {
            return failure.getCause();
        }
    }

    private static RunModelCallScope scope(Clock clock, Executor executor) {
        return new RunModelCallScope(RunId.of("original-owner"), RunLimits.defaults(),
                clock.instant().plusSeconds(30), clock, new BoundaryInvoker(executor), () -> false);
    }

    private static RunModelCallScope.Call submit(RunModelCallScope scope, String id, AgentModel model) {
        return scope.submit(TurnId.of(id), model,
                new ModelRequest(List.of(AgentMessage.user(MessageId.of("input"), id)), List.of(), Map.of()),
                Optional.empty(), RunStepAuthority.UNRESTRICTED, ignored -> {});
    }

    private static ModelResponse answer(String text) {
        return new ModelResponse(AgentMessage.assistant(MessageId.of("answer"), text, List.of()), Optional.empty(),
                ModelResponseStatus.COMPLETE, "stop", new ModelUsage(3, 2, new BigDecimal("0.1")), Map.of());
    }

    private static AgentModel model(Function<ModelCallContext, CompletionStage<ModelResponse>> generate) {
        return new AgentModel() {
            @Override public String id() { return "owner-boundary-model"; }
            @Override public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                return generate.apply(context);
            }
        };
    }

    private static final class MutableClock extends Clock {
        private volatile Instant now = Instant.parse("2026-10-27T00:00:00Z");
        void advancePastDeadline() { now = now.plusSeconds(31); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
