package io.github.ohyusu.longo.core.model;

import java.util.concurrent.CopyOnWriteArrayList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.core.AgentRunners;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class ModelAttemptAccountingTest {
    @Test
    void streamedEventsCheckOriginalAuthorityPerBoundedBatchAndFlushInOrderBeforeCompletion() {
        var checks = new AtomicInteger();
        var timers = new java.util.ArrayDeque<Runnable>();
        var received = new java.util.ArrayList<ModelStreamEvent>();
        var expected = new java.util.ArrayList<ModelStreamEvent>();
        var events = new AccountedAgentModel.AttemptStreamEvents(() -> false,
                () -> checks.incrementAndGet() > 0, received::add, timers::add);
        for (int i = 0; i < 120; i++) {
            var event = new ModelStreamEvent.OutputTextDelta(Integer.toString(i));
            expected.add(event);
            events.accept(event);
            if (i == 0) assertThat(received).containsExactly(event);
        }
        events.finish();
        assertThat(received).containsExactlyElementsOf(expected);
        assertThat(checks).hasValue(5);
        assertThat(timers).hasSize(1);
        timers.remove().run();
        assertThat(checks).hasValue(5);
    }

    @Test
    void queuedPreviewRequiresFreshOpenAttemptAtTimedDeliveryAndAtFinalFlush() {
        var open = new AtomicBoolean(true);
        var timers = new java.util.ArrayDeque<Runnable>();
        var received = new java.util.ArrayList<ModelStreamEvent>();
        var events = new AccountedAgentModel.AttemptStreamEvents(() -> false, open::get,
                received::add, timers::add);
        var early = new ModelStreamEvent.OutputTextDelta("open");
        var late = new ModelStreamEvent.OutputTextDelta("old attempt");
        events.accept(early);
        events.accept(early);
        timers.remove().run();
        events.accept(late);
        open.set(false);
        timers.remove().run();
        events.accept(late);
        events.finish();
        events.accept(late);
        assertThat(received).containsExactly(early, early);
    }

    @Test
    void cancellationDuringReservationObservationSettlesWithoutDispatchOrRetry() {
        assertStoppedBeforeDispatch(false);
    }

    @Test
    void deadlineDuringReservationObservationSettlesWithoutDispatchOrRetry() {
        assertStoppedBeforeDispatch(true);
    }

    private static void assertStoppedBeforeDispatch(boolean expireWindow) {
        for (boolean generationOnly : List.of(false, true)) {
            var clock = new MutableClock();
            var store = new InMemoryModelAttemptStore(clock);
            var cancelled = new AtomicBoolean();
            var calls = new AtomicInteger();
            var raw = model(context -> {
                calls.incrementAndGet();
                return CompletableFuture.completedFuture(answer("unexpected", "0.1"));
            });
            var window = Duration.ofSeconds(5);
            var policy = new ModelAttemptPolicy("stop-before-dispatch", ModelAttemptPolicy.CostMode.STRICT,
                    generationOnly, window, 2, Set.of("MODEL_ATTEMPT_CANCELLED"));
            var model = new AccountedAgentModel(raw, store, policy,
                    ignored -> new ModelAttemptCost(new BigDecimal("0.4"), true), clock);
            var context = new ModelCallContext(RunId.of("run"), TurnId.of("turn"), clock.instant().plusSeconds(30),
                    cancelled::get, Optional.empty(), RunLimits.builder().maxCost(BigDecimal.ONE).build());
            var request = request("stop before dispatch");
            var result = model.generate(request, context, event -> {
                if (event instanceof ModelStreamEvent.ProviderEvent provider
                        && provider.code().equals("model.attempt-reserved")) {
                    if (expireWindow) {
                        clock.current.set(context.deadline());
                    } else {
                        cancelled.set(true);
                    }
                }
            });
            assertThatThrownBy(() -> result.toCompletableFuture().join())
                    .cause().isInstanceOfSatisfying(ModelExecutionException.class, failure -> {
                        assertThat(failure.errorCode()).isEqualTo("MODEL_ATTEMPT_CANCELLED");
                        assertThat(failure.usage()).isEqualTo(ModelUsage.zero());
                    });
            assertThat(store.observeCall("run", "turn")).singleElement().satisfies(evidence -> {
                assertThat(evidence.attempt().outcome()).isEqualTo(ModelAttemptStore.Outcome.KNOWN_FAILURE);
                assertThat(evidence.attempt().failure().orElseThrow().retryNotBefore()).isEmpty();
            });
            assertThat(store.usage("run").decisionCost()).isEqualByComparingTo(BigDecimal.ZERO);
            assertThat(store.usage("run").billingSettled()).isTrue();
            cancelled.set(false);
            assertThat(model.acceptedOutcome(request, context).orElseThrow().failureCode())
                    .contains("MODEL_ATTEMPT_CANCELLED");
            assertThatThrownBy(() -> model.generate(request, context, ignored -> {}).toCompletableFuture().join())
                    .hasCauseInstanceOf(ModelExecutionException.class);
            assertThat(calls).hasValue(0);
        }
    }

    @Test
    void anExpiredGenerationWindowUsesTheSameDecisionWithOrWithoutARecoveryOwner() {
        for (boolean alreadyClosed : List.of(false, true)) {
            assertExpiredGenerationWindow(alreadyClosed);
        }
    }

    private static void assertExpiredGenerationWindow(boolean alreadyClosed) {
        var clock = new MutableClock();
        var store = new InMemoryModelAttemptStore(clock);
        var calls = new AtomicInteger();
        var window = Duration.ofSeconds(5);
        var raw = model(context -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(answer("second attempt", "0.1"));
        });
        var policy = new ModelAttemptPolicy("observed-window", ModelAttemptPolicy.CostMode.STRICT,
                true, window, 2, Set.of());
        var model = new AccountedAgentModel(raw, store, policy,
                ignored -> new ModelAttemptCost(new BigDecimal("0.4"), true), clock);
        var context = new ModelCallContext(RunId.of("run"), TurnId.of("turn"), clock.instant().plusSeconds(30),
                () -> false, Optional.empty(), RunLimits.builder().maxCost(BigDecimal.ONE).build());
        var first = new ModelAttemptStore.Identity("run", "turn", 1);
        var result = model.generate(request("recover"), context, event -> {
            if (event instanceof ModelStreamEvent.ProviderEvent provider
                    && "1".equals(provider.attributes().get("attempt"))) {
                clock.current.updateAndGet(now -> now.plus(window));
                if (alreadyClosed) {
                    assertThat(store.closeWindow(first).outcome()).isEqualTo(ModelAttemptStore.Outcome.NO_USABLE_RESPONSE);
                }
            }
        }).toCompletableFuture().join();
        assertThat(result.metadata()).containsEntry("accounting.attempt", "2");
        assertThat(store.find(first).orElseThrow().outcome()).isEqualTo(ModelAttemptStore.Outcome.NO_USABLE_RESPONSE);
        assertThat(store.usage("run").decisionCost()).isEqualByComparingTo("0.5");
        assertThat(store.usage("run").observedCost()).isEqualByComparingTo("0.1");
        assertThat(calls).hasValue(1);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void storeClockRetiresOldReservationBeforeProviderEntryEvenWhenWorkerClockHasNotExpired(boolean recoveryCloses) throws Exception {
        var workerClock = new MutableClock();
        var storeClock = new MutableClock();
        var store = new InMemoryModelAttemptStore(storeClock);
        var entries = new CopyOnWriteArrayList<TurnId>();
        var window = Duration.ofSeconds(5);
        var raw = model(physical -> {
            entries.add(physical.turnId());
            return CompletableFuture.completedFuture(answer("accepted", "0.1"));
        });
        var policy = new ModelAttemptPolicy("store-clock-entry", ModelAttemptPolicy.CostMode.STRICT,
                true, window, 2, Set.of());
        var accounted = new AccountedAgentModel(raw, store, policy,
                ignored -> new ModelAttemptCost(new BigDecimal("0.4"), true), workerClock);
        var context = new ModelCallContext(RunId.of("run"), TurnId.of("turn"), workerClock.instant().plusSeconds(30),
                () -> false, Optional.empty(), RunLimits.builder().maxCost(BigDecimal.ONE).build());
        var first = new ModelAttemptStore.Identity("run", "turn", 1);
        var result = accounted.generate(request("recover"), context, event -> {
            if (event instanceof ModelStreamEvent.ProviderEvent provider
                    && "1".equals(provider.attributes().get("attempt"))) {
                workerClock.current.updateAndGet(now -> now.plusSeconds(2));
                storeClock.current.updateAndGet(now -> now.plus(window));
                if (recoveryCloses) {
                    assertThat(store.closeWindow(first).outcome()).isEqualTo(ModelAttemptStore.Outcome.NO_USABLE_RESPONSE);
                }
            }
        }).toCompletableFuture();
        var secondTurn = context.physicalAttempt(2, context.deadline()).turnId();
        try {
            assertThat(entries).as("an expired original reservation must never enter Provider")
                    .containsExactly(secondTurn);
            assertThat(result.get(2, TimeUnit.SECONDS).metadata()).containsEntry("accounting.attempt", "2");
            assertThat(store.find(first).orElseThrow().outcome()).isEqualTo(ModelAttemptStore.Outcome.NO_USABLE_RESPONSE);
            assertThat(store.usage("run").decisionCost()).isEqualByComparingTo("0.5");
            assertThat(store.usage("run").observedCost()).isEqualByComparingTo("0.1");
            assertThat(store.usage("run").billingSettled()).isTrue();
        } finally {
            // Retire any pending original window from the deliberately broken implementation.
            workerClock.current.set(context.deadline());
            storeClock.current.set(context.deadline());
        }
    }

    @Test
    void waitersObserveTheOwnerStoppingBeforeDispatch() {
        var clock = new MutableClock();
        var cancelled = new AtomicBoolean();
        var store = new InMemoryModelAttemptStore(clock);
        var calls = new AtomicInteger();
        var policy = new ModelAttemptPolicy("waiters", ModelAttemptPolicy.CostMode.STRICT,
                true, Duration.ofMillis(200), 2, Set.of("MODEL_ATTEMPT_CANCELLED"));
        var raw = model(context -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(answer("unexpected", "0.1"));
        });
        var model = new AccountedAgentModel(raw, store, policy,
                ignored -> new ModelAttemptCost(new BigDecimal("0.3"), true), clock);
        var context = new ModelCallContext(RunId.of("run"), TurnId.of("turn"), clock.instant().plusSeconds(10),
                cancelled::get, Optional.empty(), RunLimits.builder().maxCost(BigDecimal.ONE).build());
        var waiters = new java.util.ArrayList<CompletableFuture<ModelResponse>>();
        var request = request("waiters");
        var owner = model.generate(request, context, event -> {
            for (int i = 0; i < 2; i++) {
                waiters.add(model.generate(request, context, ignored -> {}).toCompletableFuture());
            }
            cancelled.set(true);
        });
        waiters.add(owner.toCompletableFuture());
        assertThat(waiters).hasSize(3);
        for (var observer : waiters) {
            assertThatThrownBy(() -> observer.get(3, TimeUnit.SECONDS)).cause()
                    .isInstanceOfSatisfying(ModelExecutionException.class, failure ->
                            assertThat(failure.errorCode()).isEqualTo("MODEL_ATTEMPT_CANCELLED"));
        }
        assertThat(calls).hasValue(0);
        assertThat(store.usage("run").decisionCost()).isEqualByComparingTo("0");
    }

    @Test
    void aProviderMayUseTheLocalCancellationCodeAndCallerCompletionCannotStopItsRetry() throws Exception {
        for (boolean timeout : List.of(false, true)) {
            var store = new InMemoryModelAttemptStore(Clock.systemUTC());
            var calls = new AtomicInteger();
            var first = new CompletableFuture<ModelResponse>();
            var second = new CompletableFuture<Void>();
            var raw = model(context -> {
                if (calls.incrementAndGet() == 1) return first;
                second.complete(null);
                return CompletableFuture.completedFuture(answer("physical-answer", "0.1"));
            });
            var policy = new ModelAttemptPolicy("provider-retry", ModelAttemptPolicy.CostMode.STRICT, false,
                    Duration.ofSeconds(5), 2, Set.of("MODEL_ATTEMPT_CANCELLED"));
            var model = new AccountedAgentModel(raw, store, policy,
                    ignored -> new ModelAttemptCost(new BigDecimal("0.3"), true), Clock.systemUTC());
            var context = context("run", "turn", "1");
            var request = request("retry");
            var observer = model.generate(request, context, ignored -> {}).toCompletableFuture();
            if (timeout) {
                assertThatThrownBy(() -> observer.orTimeout(1, TimeUnit.MILLISECONDS).join())
                        .hasCauseInstanceOf(java.util.concurrent.TimeoutException.class);
            } else {
                assertThat(observer.complete(answer("caller-answer", "0"))).isTrue();
            }
            first.completeExceptionally(new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE,
                    "MODEL_ATTEMPT_CANCELLED", "Provider chose this code", null, Optional.empty(), Optional.empty(),
                    ModelUsage.zero()));
            second.get(3, TimeUnit.SECONDS);
            var original = store.find(new ModelAttemptStore.Identity("run", "turn", 1)).orElseThrow();
            assertThat(original.failure().orElseThrow().retryNotBefore()).isPresent();
            assertThat(calls).hasValue(2);
        }
    }

    @Test
    void settledGenerationsReleaseTheirRequestBeforeTheOriginalResponseWindow() throws Exception {
        for (boolean succeeds : List.of(true, false)) {
            var collected = new ReferenceQueue<ModelRequest>();
            var original = settledRequest(succeeds, collected);
            for (int attempt = 0; attempt < 40 && !original.refersTo(null); attempt++) {
                System.gc();
                collected.remove(25);
            }
            assertThat(original.refersTo(null))
                    .as("Settled generation should release its original request (success=%s)", succeeds).isTrue();
        }
    }

    private static WeakReference<ModelRequest> settledRequest(boolean succeeds, ReferenceQueue<ModelRequest> collected) {
        var clock = Clock.systemUTC();
        var store = new InMemoryModelAttemptStore(clock);
        var window = Duration.ofHours(1);
        var provider = new CompletableFuture<ModelResponse>();
        var accounted = accounted(model(context -> provider), store, true, "0.3", true, window.toMillis());
        var context = new ModelCallContext(RunId.of("retention"), TurnId.of("generation"), clock.instant().plus(window),
                () -> false, Optional.empty(), RunLimits.builder().maxCost(BigDecimal.ONE).build());
        var original = request("transient input");
        var result = accounted.generate(original, context, ignored -> {}).toCompletableFuture();
        assertThat(result).isNotDone();
        if (succeeds) {
            provider.complete(answer("accepted", "0.1"));
            assertThat(result.join().message().requireTextOnly()).isEqualTo("accepted");
        } else {
            provider.completeExceptionally(new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE,
                    "provider-rejected", "Provider rejected the call"));
            assertThatThrownBy(result::join).hasCauseInstanceOf(ModelExecutionException.class);
        }
        return new WeakReference<>(original, collected);
    }

    @Test
    void aWaitingGenerationObservesAnUnknownStoredDecision() {
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var provider = new CompletableFuture<ModelResponse>();
        var model = accounted(model(context -> provider), store, true, "0.1", true, 200);
        var context = context("run", "turn", "1");
        var request = request("unknown");
        var owner = model.generate(request, context, ignored -> {}).toCompletableFuture();
        var waiter = model.generate(request, context, ignored -> {}).toCompletableFuture();
        store.fail(new ModelAttemptStore.Identity("run", "turn", 1), Optional.empty(), Duration.ZERO);
        for (var observer : List.of(owner, waiter)) {
            assertThatThrownBy(() -> observer.get(3, TimeUnit.SECONDS)).cause()
                    .isInstanceOfSatisfying(ModelExecutionException.class, failure ->
                            assertThat(failure.kind()).isEqualTo(ModelFailureKind.UNKNOWN));
        }
        assertThat(store.observeCall("run", "turn")).hasSize(1);
    }

    @Test
    void terminalFailureUsageSurvivesOrdinaryAndAccountedRunsAndReplay() {
        for (boolean accountedProfile : new boolean[] {false, true}) {
            ModelUsage reported = new ModelUsage(7, 3, new BigDecimal("0.15"));
            var store = new InMemoryModelAttemptStore(Clock.systemUTC());
            var calls = new AtomicInteger();
            AgentModel raw = model(context -> {
                calls.incrementAndGet();
                return CompletableFuture.failedFuture(
                        new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "failed", "provider failed", null,
                                Optional.of("provider-failure"), Optional.empty(), reported));
            });
            AgentModel effective = accountedProfile ? accounted(raw, store, false, "0.2", true, 1_000) : raw;
            Agent agent =
                    Agent
                .builder()
                .id("failure-usage")
                .version("1")
                .instructions("Answer")
                .model(effective)
                .build();
            try (var runner = AgentRunners.create()) {
                var result = runner.start(agent, AgentRequest.text("go")).await();
                assertThat(result.termination()).isEqualTo(RunTermination.MODEL_FAILURE);
                assertThat(result.usage()).isEqualTo(reported);
                if (accountedProfile) {
                    assertThat(store.usage(result.runId().value()).observedCost()).isEqualByComparingTo("0.15");
                    assertThat(store.usage(result.runId().value()).decisionCost()).isEqualByComparingTo("0.15");
                }
            }
            if (accountedProfile) {
                var context = context("replay-run", "replay-turn", "1");
                for (int i = 0; i < 2; i++) {
                    assertThatThrownBy(() -> effective
                        .generate(request("go"), context, ignored -> {})
                        .toCompletableFuture()
                        .join())
                        .hasCauseInstanceOf(ModelExecutionException.class)
                        .satisfies(failure -> {
                            ModelExecutionException exact = (ModelExecutionException) failure.getCause();
                            assertThat(exact.usage()).isEqualTo(reported);
                            assertThat(exact.providerResponseId()).contains("provider-failure");
                        });
                }
                assertThat(calls).hasValue(2);
            }
        }
    }

    @Test
    void failedTokensWithoutReportedCostKeepReservationAcrossReplay() {
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var reservation = new ModelAttemptStore.Reservation(new ModelAttemptStore.Identity("partial", "call", 1),
                "a".repeat(64), policy(false, 1_000), new ModelAttemptCost(new BigDecimal("0.4"), true), BigDecimal.ONE,
                Instant.now().plusSeconds(5));
        store.reserve(reservation);
        var failed = store.fail(reservation.identity(), Optional.of("failed"), Duration.ZERO,
                Optional.of("provider-partial"), ModelUsage.tokens(7, 3));
        assertThat(failed.failure().orElseThrow().usage()).isEqualTo(ModelUsage.tokens(7, 3));
        assertThat(store.usage("partial").decisionCost()).isEqualByComparingTo("0.4");
        assertThat(store.usage("partial").billingSettled()).isFalse();
        assertThat(store.fail(reservation.identity(), Optional.of("other"), Duration.ZERO, Optional.of("late"),
                new ModelUsage(1, 1, new BigDecimal("0.1"))))
            .isEqualTo(failed);
    }

    @Test
    void failedAttemptUsageIsAggregatedPerFieldWhenRetrySucceedsAndReplays() throws Exception {
        for (ModelUsage failedUsage :
                List.of(ModelUsage.tokens(7, 3), new ModelUsage(7, 3, new BigDecimal("0.15")),
                        new ModelUsage(0, 0, new BigDecimal("0.15"), false, false, true))) {
            var store = new InMemoryModelAttemptStore(Clock.systemUTC());
            var calls = new AtomicInteger();
            AgentModel raw = model(context -> calls.incrementAndGet() == 1
                    ? CompletableFuture.failedFuture(
                            new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "retry", "provider failed", null,
                                    Optional.of("failed-response"), Optional.empty(), failedUsage))
                    : CompletableFuture.completedFuture(answer("success", "0.1")));
            var accounted = accounted(raw, store, false, "0.4", true, 1_000);
            var context = context("retry-usage", "turn", "1");
            var expected = failedUsage.plus(new ModelUsage(1, 1, new BigDecimal("0.1")));
            ModelResponse response =
                    accounted
                .generate(request("go"), context, ignored -> {})
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);
            assertThat(response.usage()).isEqualTo(expected);
            assertThat(response.metadata()).containsEntry("accounting.unknownCost",
                    Boolean.toString(!expected.costReported()));
            assertThat(accounted
                .generate(request("go"), context, ignored -> {})
                .toCompletableFuture()
                .join()).isEqualTo(response);
            assertThat(calls).hasValue(2);
        }
    }

    @Test
    void partialChargeAboveBoundStopsBeforeRetryAndSmallerRefinementCannotEraseIt() {
        var clock = Clock.systemUTC();
        var store = new InMemoryModelAttemptStore(clock);
        var calls = new AtomicInteger();
        var policy = new ModelAttemptPolicy("partial", ModelAttemptPolicy.CostMode.STRICT, false,
                Duration.ofSeconds(5), 2, Set.of("retry"));
        var provider = model(context -> {
            calls.incrementAndGet();
            return CompletableFuture.failedFuture(new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE,
                    "retry", "temporary", null, Optional.of("first"), Optional.empty(),
                    new ModelUsage(1, 1, new BigDecimal("12"), true, true, false)));
        });
        var model = new AccountedAgentModel(provider, store, policy,
                ignored -> new ModelAttemptCost(new BigDecimal("4"), true), clock);
        var context = context("run", "turn", "10");
        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> model.generate(request("pay"), context, ignored -> {})
                    .toCompletableFuture().get(5, TimeUnit.SECONDS)).cause()
                    .isInstanceOfSatisfying(ModelExecutionException.class,
                            e -> assertThat(e.errorCode()).isEqualTo("MODEL_COST_BOUND_VIOLATED"));
            assertThat(calls).hasValue(1);
        }
        var view = store.usage("run");
        assertThat(view.observedCost()).isEqualByComparingTo("12");
        assertThat(view.decisionCost()).isEqualByComparingTo("12");
        assertThat(view.billingSettled()).isFalse();
        store.recordUsage(new ModelAttemptStore.Identity("run", "turn", 1), "first",
                new ModelUsage(1, 1, new BigDecimal("3")));
        assertThat(store.usage("run").observedCost()).isEqualByComparingTo("12");
        assertThat(store.usage("run").conflictingCharges()).isTrue();
        assertThat(store.usage("run").billingSettled()).isFalse();
    }

    @Test
    void aKnownProviderFailureAboveItsStrictBoundStopsRetryAndReplaysTheChargedFailure() {
        var clock = Clock.systemUTC();
        var store = new InMemoryModelAttemptStore(clock);
        var calls = new AtomicInteger();
        var ordinaryCharge = new ModelUsage(2, 1, new BigDecimal("0.10"));
        var excessCharge = new ModelUsage(5, 3, new BigDecimal("0.45"));
        var policy = new ModelAttemptPolicy("failed-charge", ModelAttemptPolicy.CostMode.STRICT, false,
                Duration.ofSeconds(5), 3, Set.of("retry"));
        var provider = model(context -> switch (calls.incrementAndGet()) {
            case 1 -> CompletableFuture.failedFuture(new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE,
                    "retry", "Temporary failure", null, Optional.of("first"), Optional.empty(), ordinaryCharge));
            case 2 -> CompletableFuture.failedFuture(new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE,
                    "retry", "Charged above the bound", null, Optional.of("second"), Optional.empty(), excessCharge));
            default -> CompletableFuture.completedFuture(answer("third", "0.01"));
        });
        var model = new AccountedAgentModel(provider, store, policy,
                ignored -> new ModelAttemptCost(new BigDecimal("0.30"), true), clock);
        var context = context("run", "turn", "2");
        var request = request("charge on failure");
        for (int replay = 0; replay < 2; replay++) {
            assertThatThrownBy(() -> model.generate(request, context, ignored -> {}).toCompletableFuture()
                    .get(5, TimeUnit.SECONDS)).cause().isInstanceOfSatisfying(ModelExecutionException.class, failure -> {
                        assertThat(failure.kind()).isEqualTo(ModelFailureKind.KNOWN_FAILURE);
                        assertThat(failure.errorCode()).isEqualTo("MODEL_COST_BOUND_VIOLATED");
                        assertThat(failure.providerResponseId()).contains("second");
                        assertThat(failure.usage()).isEqualTo(ordinaryCharge.plus(excessCharge));
                    });
            assertThat(calls).hasValue(2);
        }
        var second = store.find(new ModelAttemptStore.Identity("run", "turn", 2)).orElseThrow();
        var decision = second.failure().orElseThrow();
        assertThat(decision.errorCode()).isEqualTo("retry");
        assertThat(decision.retryNotBefore()).isEmpty();
        assertThat(decision.usage()).isEqualTo(excessCharge);
        assertThat(model.acceptedOutcome(request, context).orElseThrow().observedAt()).isEqualTo(decision.observedAt());
        assertThat(store.usage("run").decisionCost()).isEqualByComparingTo("0.55");
        assertThat(store.usage("run").observedCost()).isEqualByComparingTo("0.55");
    }

    @Test
    void strictCostBoundFailureRetainsEarlierFailedUsageOnReplay() {
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var calls = new AtomicInteger();
        ModelUsage failedUsage = new ModelUsage(7, 3, new BigDecimal("0.15"));
        AgentModel raw = model(context -> calls.incrementAndGet() == 1
                ? CompletableFuture.failedFuture(
                        new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "retry", "provider failed", null,
                                Optional.of("failed-response"), Optional.empty(), failedUsage))
                : CompletableFuture.completedFuture(answer("over-bound", "0.5")));
        var accounted = accounted(raw, store, false, "0.4", true, 1_000);
        var context = context("retry-bound", "turn", "1");
        for (int replay = 0; replay < 2; replay++) {
            assertThatThrownBy(() -> accounted
                .generate(request("go"), context, ignored -> {})
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS))
                .cause()
                .isInstanceOfSatisfying(ModelExecutionException.class, failure -> {
                    assertThat(failure.errorCode()).isEqualTo("MODEL_COST_BOUND_VIOLATED");
                    assertThat(failure.providerResponseId()).contains("over-bound");
                    assertThat(failure.usage()).isEqualTo(new ModelUsage(8, 4, new BigDecimal("0.65")));
                });
        }
        assertThat(calls).hasValue(2);
        assertThat(store.usage("retry-bound").observedCost()).isEqualByComparingTo("0.65");
    }

    @Test
    void timeoutRetriesWithDistinctOccurrenceAndLateUsageDoesNotChangeCompletionOrDecisionBudget() throws Exception {
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var first = new CompletableFuture<ModelResponse>();
        var calls = new AtomicInteger();
        var identities = new CopyOnWriteArrayList<String>();
        AgentModel raw = model(context -> {
            identities.add(context.turnId().value());
            assertThat(context.singlePhysicalAttempt()).isTrue();
            return calls.incrementAndGet() == 1 ? first : CompletableFuture.completedFuture(answer("current", "0.2"));
        });
        var accounted = accounted(raw, store, true, "0.4", true, 80);
        ModelResponse completion = accounted
            .generate(request("hello"), context("run", "turn", "1"), ignored -> {})
            .toCompletableFuture()
            .get(5, TimeUnit.SECONDS);
        assertThat(calls).hasValue(2);
        assertThat(identities).doesNotHaveDuplicates();
        assertThat(completion.message().requireTextOnly()).isEqualTo("current");
        assertThat(completion.usage().costReported()).isFalse();
        assertThat(store.usage("run").decisionCost()).isEqualByComparingTo("0.6");
        assertThat(store.usage("run").unknownCost()).hasSize(1);
        first.complete(answer("late-must-not-execute", "0.3"));
        assertThat(store.usage("run").decisionCost()).isEqualByComparingTo("0.6");
        assertThat(store.usage("run").observedCost()).isEqualByComparingTo("0.5");
        assertThat(store.usage("run").billingSettled()).isTrue();
        assertThat(completion.usage().costReported()).isFalse();
        assertThat(completion.message().requireTextOnly()).isEqualTo("current");
        assertThat(accounted
            .generate(request("hello"), context("run", "turn", "1"), ignored -> {})
            .toCompletableFuture()
            .get())
            .isEqualTo(completion);
        assertThat(calls).hasValue(2);
    }

    @Test
    void unknownReservationCanRejectRetryBeforeAnySecondDispatch() throws Exception {
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var calls = new AtomicInteger();
        AgentModel raw = model(context -> {
            calls.incrementAndGet();
            return new CompletableFuture<>();
        });
        var result = accounted(raw, store, true, "0.6", true, 40)
            .generate(request("x"), context("run", "turn", "1"), ignored -> {});
        assertThatThrownBy(() -> result.toCompletableFuture().get(5, TimeUnit.SECONDS))
            .hasCauseInstanceOf(ModelAttemptBudgetException.class);
        assertThat(calls).hasValue(1);
        assertThat(store.usage("run").decisionCost()).isEqualByComparingTo("0.6");
    }

    @Test
    void strictProfileWithoutTrustedUpperBoundRejectsBeforeDispatch() {
        var calls = new AtomicInteger();
        var model =
                accounted(model(context -> {
                            calls.incrementAndGet();
                            return CompletableFuture.completedFuture(answer("no", "0"));
                        }), new InMemoryModelAttemptStore(Clock.systemUTC()), true, "0.1", false, 100);
        assertThatThrownBy(() -> model
            .generate(request("x"), context("run", "turn", "1"), ignored -> {})
            .toCompletableFuture()
            .join())
            .hasCauseInstanceOf(ModelExecutionException.class);
        assertThat(calls).hasValue(0);
    }

    @Test
    void businessCapableUnknownOutcomeNeverUsesGenerationException() {
        var calls = new AtomicInteger();
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var model = accounted(model(context -> {
            calls.incrementAndGet();
            return CompletableFuture.failedFuture(
                    new ModelExecutionException(ModelFailureKind.UNKNOWN, "unknown", "unknown", null, Optional.empty()));
        }), store, false, "0.1", true, 10);
        assertThatThrownBy(() -> model
            .generate(request("x"), context("run", "turn", "1"), ignored -> {})
            .toCompletableFuture()
            .join())
            .hasCauseInstanceOf(ModelExecutionException.class);
        assertThat(calls).hasValue(1);
        assertThatThrownBy(() -> store.closeWindow(new ModelAttemptStore.Identity("run", "turn", 1)))
            .hasMessageContaining("GENERATION_ONLY");
    }

    @Test
    void sameLogicalModelOnAnotherRouteCannotAdoptOriginalPhysicalOutcome() throws Exception {
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var calls = new AtomicInteger();
        var first = accounted(scopedModel("a".repeat(64), calls), store, true, "0.2", true, 100);
        var other = accounted(scopedModel("b".repeat(64), calls), store, true, "0.2", true, 100);
        var original = context("route-run", "route-turn", "1");
        var request = request("same input without continuation");
        first.generate(request, original, ignored -> {}).toCompletableFuture().get();
        assertThatThrownBy(() -> other.generate(request, original, ignored -> {}).toCompletableFuture().join())
                .hasCauseInstanceOf(IllegalStateException.class);
        assertThat(calls).hasValue(1);
        assertThatThrownBy(() -> first.decorateProvider(ignored -> scopedModel("b".repeat(64), calls)))
                .isInstanceOf(IllegalArgumentException.class);
        var reconstructed = accounted(scopedModel("a".repeat(64), calls), store, true, "0.2", true, 100);
        assertThat(reconstructed.generate(request, original, ignored -> {}).toCompletableFuture().get()
                .message().requireTextOnly()).isEqualTo("scoped");
        assertThat(calls).hasValue(1);
    }

    private static AgentModel scopedModel(String scope, AtomicInteger calls) {
        return new AgentModel() {
            public String id() { return "same-logical-model"; }
            public Optional<String> executionScope() { return Optional.of(scope); }
            public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                calls.incrementAndGet();
                return CompletableFuture.completedFuture(answer("scoped", "0.1"));
            }
        };
    }

    @Test
    void requestChangeCannotReuseOriginalCallAndMapOrderingDoesNotChangeBinding() throws Exception {
        var calls = new AtomicInteger();
        var accounted =
                accounted(model(context -> {
                            calls.incrementAndGet();
                            return CompletableFuture.completedFuture(answer("ok", "0.1"));
                        }), new InMemoryModelAttemptStore(Clock.systemUTC()), true, "0.2", true, 100);
        accounted
            .generate(request("one"), context("run", "turn", "1"), ignored -> {})
            .toCompletableFuture()
            .get();
        assertThatThrownBy(() -> accounted
            .generate(request("two"), context("run", "turn", "1"), ignored -> {})
            .toCompletableFuture()
            .join())
            .hasCauseInstanceOf(IllegalStateException.class);
        assertThat(calls).hasValue(1);
        var left = new ModelRequest(request("one").messages(), List.of(), Map.of("a", 1, "b", 2));
        var right = new ModelRequest(request("one").messages(), List.of(), Map.of("b", 2, "a", 1));
        assertThat(ModelRequestIdentity.digest("m", "p", left)).isEqualTo(ModelRequestIdentity.digest("m", "p", right));
        accounted
            .generate(request("two"), context("run", "next-turn", "1"), ignored -> {})
            .toCompletableFuture()
            .get();
        assertThat(calls).hasValue(2);
    }

    @Test
    void concurrentMainAndSideCallsShareRunReservationAndReplayOneProviderEntry() throws Exception {
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var providerEntries = new AtomicInteger();
        var providerResponse = new CompletableFuture<ModelResponse>();
        String run = "shared-main-and-side";
        var contexts = List.of(context(run, "main-provider-call", "1"),
                context(run, "summary-provider-call", "1"));
        var requests = List.of(request("main request"), request("summary request"));
        var accounted = accounted(model(physical -> {
            assertThat(physical.runId().value()).isEqualTo(run);
            assertThat(physical.singlePhysicalAttempt()).isTrue();
            providerEntries.incrementAndGet();
            return providerResponse;
        }), store, false, "0.7", true, 5_000);
        var start = new CyclicBarrier(3);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var main = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return accounted.generate(requests.get(0), contexts.get(0), ignored -> {}).toCompletableFuture();
            });
            var side = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return accounted.generate(requests.get(1), contexts.get(1), ignored -> {}).toCompletableFuture();
            });
            start.await(5, TimeUnit.SECONDS);
            var results = List.of(main.get(5, TimeUnit.SECONDS), side.get(5, TimeUnit.SECONDS));
            var identities = contexts.stream()
                .map(context -> new ModelAttemptStore.Identity(run, context.turnId().value(), 1)).toList();
            int winner = store.find(identities.get(0)).isPresent() ? 0 : 1;
            int loser = 1 - winner;
            assertThat(providerEntries).hasValue(1);
            assertThat(store.find(identities.get(winner))).isPresent();
            assertThat(store.find(identities.get(winner)).orElseThrow().outcome())
                .isEqualTo(ModelAttemptStore.Outcome.OPEN);
            assertThat(store.find(identities.get(loser))).isEmpty();
            assertThat(results.get(winner)).isNotDone();
            assertThatThrownBy(() -> results.get(loser).get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(ModelAttemptBudgetException.class);
            assertThat(store.usage(run).decisionCost()).isEqualByComparingTo("0.7");
            assertThat(store.usage(run).unknownCost()).containsExactly(identities.get(winner));

            // Complete only after both original admissions have decided; neither can reuse released balance.
            providerResponse.complete(answer("shared-budget-winner", "0.7"));
            var accepted = results.get(winner).get(5, TimeUnit.SECONDS);
            var replayContext = context(run, contexts.get(winner).turnId().value(), "1");
            assertThat(accounted.generate(requests.get(winner), replayContext, ignored -> {})
                .toCompletableFuture().get(5, TimeUnit.SECONDS)).isEqualTo(accepted);
            assertThat(providerEntries).hasValue(1);
            assertThat(store.find(identities.get(loser))).isEmpty();
            assertThat(store.usage(run).observedCost()).isEqualByComparingTo("0.7");
            assertThat(store.usage(run).decisionCost()).isEqualByComparingTo("0.7");
            assertThat(store.usage(run).billingSettled()).isTrue();
        } finally {
            providerResponse.complete(answer("shared-budget-cleanup", "0.7"));
            pool.shutdownNow();
            assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void responseAndTimeoutHaveOneWinnerAndLateChargeIsNotReturnedToBudget() throws Exception {
        var clock = new MutableClock();
        var store = new InMemoryModelAttemptStore(clock);
        var id = new ModelAttemptStore.Identity("race", "turn", 1);
        var deadline = clock.instant().plusSeconds(1);
        store.reserve(
                new ModelAttemptStore.Reservation(id, "a".repeat(64), policy(true, 100),
                        new ModelAttemptCost(new BigDecimal("0.4"), true), BigDecimal.ONE, deadline));
        clock.current.set(deadline);
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> {
                barrier.await();
                return store.respond(id, answer("winner", "0.2"));
            });
            var b = pool.submit(() -> {
                barrier.await();
                return store.closeWindow(id);
            });
            assertThat(a.get().outcome()).isEqualTo(b.get().outcome());
            var decided = store.find(id).orElseThrow();
            assertThat(decided.outcome())
                .isIn(ModelAttemptStore.Outcome.KNOWN_RESPONSE, ModelAttemptStore.Outcome.NO_USABLE_RESPONSE);
            assertThat(store.closeWindow(id)).isEqualTo(decided);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void duplicateAndRefinedUsageDoNotDoubleChargeAndConflictingChargesStayVisible() {
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var id = new ModelAttemptStore.Identity("usage", "turn", 1);
        store.reserve(
                new ModelAttemptStore.Reservation(id, "a".repeat(64), policy(true, 100),
                        new ModelAttemptCost(BigDecimal.ONE, true), BigDecimal.TEN, Instant.now().plusSeconds(5)));
        store.recordUsage(id, "charge", ModelUsage.unreported());
        store.recordUsage(id, "charge", new ModelUsage(1, 1, new BigDecimal("0.4")));
        store.recordUsage(id, "charge", new ModelUsage(1, 1, new BigDecimal("0.4")));
        assertThat(store.usage("usage").observedCost()).isEqualByComparingTo("0.4");
        assertThat(store.usage("usage").billingSettled()).isTrue();
        store.recordUsage(id, "charge", new ModelUsage(1, 1, new BigDecimal("0.5")));
        assertThat(store.usage("usage").conflictingCharges()).isTrue();
        assertThat(store.usage("usage").billingSettled()).isFalse();
        assertThat(store.usage("usage").decisionCost()).isEqualByComparingTo("1");
    }

    @Test
    void rejectedUsageEvidenceLeavesTheLedgerUnchangedAndExistingChargesRemainWritable() {
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var id = new ModelAttemptStore.Identity("bounded", "turn", 1);
        store.reserve(
                new ModelAttemptStore.Reservation(id, "a".repeat(64), policy(true, 100),
                        new ModelAttemptCost(BigDecimal.ONE, true), BigDecimal.TEN, Instant.now().plusSeconds(5)));
        var empty = store.usage("bounded");
        assertThatThrownBy(() -> store.recordUsage(id, "invalid", null)).isInstanceOf(NullPointerException.class);
        assertThat(store.usage("bounded")).isEqualTo(empty);
        var usage = new ModelUsage(1, 1, new BigDecimal("0.001"));
        for (int i = 0; i < 256; i++) {
            store.recordUsage(id, "charge-" + i, usage);
        }
        var full = store.usage("bounded");
        assertThat(full.billingSettled()).isTrue();
        for (int i = 0; i < 3; i++) {
            String rejected = "overflow-" + i;
            assertThatThrownBy(() -> store.recordUsage(id, rejected, usage)).hasMessageContaining("bound exhausted");
            assertThat(store.usage("bounded")).isEqualTo(full);
        }
        store.recordUsage(id, "charge-0", usage);
        assertThat(store.usage("bounded")).isEqualTo(full);
        store.recordUsage(id, "charge-0", new ModelUsage(2, 1, new BigDecimal("0.001")));
        assertThat(store.usage("bounded")).isEqualTo(full);
    }

    @Test
    void localRunnerUsesInvocationLimitAndCanCompleteWithUnknownCost() {
        var calls = new AtomicInteger();
        var first = new CompletableFuture<ModelResponse>();
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var accounted = accounted(model(context -> calls.incrementAndGet() == 1
                ? first
                : CompletableFuture.completedFuture(answer("done", "0.1"))), store, true, "0.2", true, 40);
        Agent agent = Agent.builder().id("accounted").version("1").instructions("Answer").model(accounted).build();
        try (var runner = AgentRunners.create()) {
            var result = runner
                .start(agent,
                        AgentRequest.text("go").withLimits(RunLimits.builder().maxCost(new BigDecimal("0.5")).build()))
                .await();
            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(result.text()).isEqualTo("done");
            assertThat(result.usage().costReported()).isFalse();
            first.complete(answer("late", "0.15"));
            assertThat(store.usage(result.runId().value()).decisionCost()).isEqualByComparingTo("0.3");
            assertThat(result.usage().costReported()).isFalse();
        }
    }

    @Test
    void localRunnerRejectsUnaffordableFirstAttemptWithoutProviderCall() {
        var calls = new AtomicInteger();
        var accounted =
                accounted(model(context -> {
                            calls.incrementAndGet();
                            return CompletableFuture.completedFuture(answer("no", "0"));
                        }), new InMemoryModelAttemptStore(Clock.systemUTC()), true, "0.2", true, 100);
        Agent agent = Agent.builder().id("budget").version("1").instructions("Answer").model(accounted).build();
        try (var runner = AgentRunners.create()) {
            var result = runner
                .start(agent,
                        AgentRequest.text("go").withLimits(RunLimits.builder().maxCost(new BigDecimal("0.1")).build()))
                .await();
            assertThat(result.termination()).isEqualTo(RunTermination.LIMIT_REACHED);
            assertThat(calls).hasValue(0);
        }
    }

    @Test
    void committedFailureWhoseRetryCannotFitRunDeadlineReplaysOriginalCodeAndTime() {
        for (long retryDelay : new long[] {10, 11}) {
            var clock = new MutableClock();
            var observedAt = clock.instant();
            var store = new InMemoryModelAttemptStore(clock);
            var calls = new AtomicInteger();
            AgentModel raw = model(context -> {
                calls.incrementAndGet();
                return CompletableFuture.failedFuture(
                        new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "retry", "original rejection", null,
                                Optional.empty(), Optional.of(Duration.ofSeconds(retryDelay))));
            });
            var policy = policy(false, 30000);
            var accounted = new AccountedAgentModel(raw, store, policy,
                    ignored -> new ModelAttemptCost(new BigDecimal("0.2"), true), clock);
            var context = new ModelCallContext(RunId.of("run"), TurnId.of("turn"), observedAt.plusSeconds(10),
                    () -> false, Optional.empty(), RunLimits.builder().maxCost(BigDecimal.ONE).build());
            var request = request("go");
            assertThatThrownBy(() -> accounted
                .generate(request, context, ignored -> {})
                .toCompletableFuture()
                .join())
                .cause()
                .isInstanceOfSatisfying(ModelExecutionException.class, failure -> assertThat(failure.errorCode())
                    .isEqualTo("retry"));
            var failure = store.find(new ModelAttemptStore.Identity("run", "turn", 1)).orElseThrow();
            assertThat(failure.failure().orElseThrow().retryNotBefore()).contains(observedAt.plusSeconds(retryDelay));
            for (long recoverAfter : new long[] {1, 20}) {
                clock.current.set(observedAt.plusSeconds(recoverAfter));
                var recovered = new AccountedAgentModel(raw, store, policy,
                        ignored -> new ModelAttemptCost(new BigDecimal("0.2"), true), clock);
                var accepted = recovered.acceptedOutcome(request, context).orElseThrow();
                assertThat(accepted.failureCode()).contains("retry");
                assertThat(accepted.observedAt()).isEqualTo(observedAt);
                assertThatThrownBy(() -> recovered
                    .generate(request, context, ignored -> {})
                    .toCompletableFuture()
                    .join())
                    .cause()
                    .isInstanceOfSatisfying(ModelExecutionException.class, problem -> assertThat(problem.errorCode())
                        .isEqualTo("retry"));
                assertThat(store.find(failure.reservation().identity())).contains(failure);
            }
            assertThat(calls).hasValue(1);
            assertThat(store.usage("run").decisionCost()).isEqualByComparingTo("0.2");
        }
    }

    @Test
    void estimatedProfileReportsOverageAndStrictProfileRejectsBrokenProviderBound() throws Exception {
        var estimatedStore = new InMemoryModelAttemptStore(Clock.systemUTC());
        var estimate = new AccountedAgentModel(model(context -> CompletableFuture.completedFuture(
                        answer("estimated", "1.2"))), estimatedStore,
                new ModelAttemptPolicy("estimated", ModelAttemptPolicy.CostMode.ESTIMATED, true, Duration.ofSeconds(1),
                        1, Set.of()), ignored -> new ModelAttemptCost(new BigDecimal("0.1"), false), Clock.systemUTC());
        var response =
                estimate
            .generate(request("x"), context("run", "turn", "1"), ignored -> {})
            .toCompletableFuture()
            .get();
        assertThat(response.metadata()).containsEntry("accounting.overEstimate", "true");
        assertThat(estimatedStore.usage("run").overage()).isTrue();
        var strictStore = new InMemoryModelAttemptStore(Clock.systemUTC());
        var strict = accounted(model(context -> CompletableFuture.completedFuture(answer("strict", "0.3"))), strictStore,
                true, "0.2", true, 100);
        assertThatThrownBy(() -> strict
            .generate(request("x"), context("run", "turn", "1"), ignored -> {})
            .toCompletableFuture()
            .join())
            .hasCauseInstanceOf(ModelExecutionException.class);
        assertThat(strictStore.usage("run").observedCost()).isEqualByComparingTo("0.3");
    }

    static AccountedAgentModel accounted(AgentModel delegate, ModelAttemptStore store, boolean generation, String amount,
            boolean bound, long millis) {
        return new AccountedAgentModel(delegate, store, policy(generation, millis),
                ignored -> new ModelAttemptCost(new BigDecimal(amount), bound), Clock.systemUTC());
    }

    static ModelAttemptPolicy policy(boolean generation, long millis) {
        return new ModelAttemptPolicy("test-contract", ModelAttemptPolicy.CostMode.STRICT, generation,
                Duration.ofMillis(millis), 2, Set.of("retry"));
    }

    static ModelCallContext context(String run, String turn, String limit) {
        return new ModelCallContext(RunId.of(run), TurnId.of(turn), Instant.now().plusSeconds(10), () -> false,
                Optional.empty(), RunLimits.builder().maxCost(new BigDecimal(limit)).build());
    }

    static ModelRequest request(String text) {
        return new ModelRequest(List.of(AgentMessage.user(MessageId.of("question"), text)), List.of(), Map.of());
    }

    static ModelResponse answer(String text, String cost) {
        return new ModelResponse(AgentMessage.assistant(MessageId.of(text), text, List.of()), Optional.of(text),
                ModelResponseStatus.COMPLETE, "stop", new ModelUsage(1, 1, new BigDecimal(cost)), Map.of());
    }

    static AgentModel model(Function<ModelCallContext, CompletionStage<ModelResponse>> generate) {
        return new AgentModel() {
            public String id() {
                return "model";
            }

            public ModelCapabilities capabilities() {
                return ModelCapabilities.minimal();
            }

            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                return generate.apply(context);
            }
        };
    }

    static final class MutableClock extends Clock {
        final AtomicReference<Instant> current = new AtomicReference<>(Instant.parse("2026-10-21T00:00:00Z"));

        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        public Clock withZone(ZoneId zone) {
            return this;
        }

        public Instant instant() {
            return current.get();
        }
    }
}
