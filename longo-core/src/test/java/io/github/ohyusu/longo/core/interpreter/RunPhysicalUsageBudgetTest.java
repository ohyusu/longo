package io.github.ohyusu.longo.core.interpreter;

import static org.assertj.core.api.Assertions.*;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.UsageEvidencePolicy;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.core.model.*;
import io.github.ohyusu.longo.core.causal.AgentLoopState;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import org.junit.jupiter.api.Test;

class RunPhysicalUsageBudgetTest {
    @Test
    void lateFirstAttemptBeforeWinnerEnforcesAllReportedTokensAndCostOnlyOnce() throws Exception {
        var scope = scope(RunLimits.builder().maxInputTokens(100).maxCost(BigDecimal.TEN).build());
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var first = new CompletableFuture<ModelResponse>();
        var second = new CompletableFuture<ModelResponse>();
        var entered = new CountDownLatch(1); var entries = new AtomicInteger();
        var model = accounted(raw(context -> {
            if (entries.incrementAndGet() == 1) return first;
            entered.countDown(); return second;
        }), store, true, 2);
        var call = submit(scope, "retry", model);
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        var original = model.physicalAttempts(request("retry"), call.context());
        assertThat(original.get(0).attempt().outcome()).isEqualTo(ModelAttemptStore.Outcome.NO_USABLE_RESPONSE);
        first.complete(answer("late", 100, 0, "0.3"));
        second.complete(answer("winner", 1, 1, "0.2"));
        assertThatThrownBy(() -> call.result().toCompletableFuture().get(5, TimeUnit.SECONDS)).cause()
            .isInstanceOfSatisfying(AgentLoopState.Failure.class, failure -> assertThat(failure.reasonCode()).isEqualTo("budget.input-tokens"));
        assertThat(scope.snapshot().usage().inputTokens()).isEqualTo(101);
        assertThat(scope.snapshot().usage().cost()).isEqualByComparingTo("0.5");
        assertThat(store.usage(scope.runId().value()).observedCost()).isEqualByComparingTo("0.5");
        assertThat(model.physicalAttempts(request("retry"), call.context()).get(1).attempt().response().orElseThrow().message().requireTextOnly()).isEqualTo("winner");
        var nextEntries = new AtomicInteger();
        assertThatThrownBy(() -> submit(scope, "next", raw(context -> {
            nextEntries.incrementAndGet(); return CompletableFuture.completedFuture(answer("next", 0, 0, "0"));
        }))).isInstanceOfSatisfying(AgentLoopState.Failure.class, failure -> assertThat(failure.reasonCode()).isEqualTo("budget.input-tokens"));
        assertThat(scope.snapshot().admittedCalls()).isEqualTo(1);
        assertThat(nextEntries).hasValue(0); assertThat(entries).hasValue(2);
    }

    @Test
    void latePhysicalUsageBlocksAdoptionWithoutRewritingAcceptedOrFrozenResult() throws Exception {
        var scope = scope(RunLimits.builder().maxInputTokens(100).maxCost(BigDecimal.TEN).build());
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var first = new CompletableFuture<ModelResponse>(); var entries = new AtomicInteger();
        var model = accounted(raw(context -> entries.incrementAndGet() == 1 ? first
                : CompletableFuture.completedFuture(answer("winner", 1, 1, "0.2"))), store, true, 2);
        var call = submit(scope, "late", model);
        var accepted = call.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertThat(accepted.usage().inputTokens()).isEqualTo(1);
        var frozen = scope.freeze();
        assertThat(frozen.usage().inputTokens()).isEqualTo(1);
        assertThat(frozen.usage().inputTokensReported()).isFalse();
        first.complete(answer("late", 100, 0, "0.3"));
        assertThat(scope.refreshUsage().usage().inputTokens()).isEqualTo(101);
        assertThat(scope.freeze()).isSameAs(frozen);
        assertThat(call.result().toCompletableFuture().join()).isSameAs(accepted);
        assertThatThrownBy(call::requireAdoption).isInstanceOfSatisfying(AgentLoopState.Failure.class,
                failure -> assertThat(failure.reasonCode()).isEqualTo("budget.input-tokens"));
        assertThat(accepted.usage().inputTokens()).isEqualTo(1);
    }

    @Test
    void latePhysicalOutputTokensAreAlsoEnforcedAtNewAdmission() throws Exception {
        var scope = scope(RunLimits.builder().maxOutputTokens(100).maxCost(BigDecimal.TEN).build());
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var first = new CompletableFuture<ModelResponse>(); var entries = new AtomicInteger();
        var model = accounted(raw(context -> entries.incrementAndGet() == 1 ? first
                : CompletableFuture.completedFuture(answer("output-winner", 1, 1, "0.2"))), store, true, 2);
        var call = submit(scope, "output", model);
        var accepted = call.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        first.complete(answer("output-late", 0, 100, "0.3"));
        assertThatThrownBy(() -> submit(scope, "blocked", raw(context -> CompletableFuture.completedFuture(answer("unused", 0, 0, "0")))))
            .isInstanceOfSatisfying(AgentLoopState.Failure.class, failure -> assertThat(failure.reasonCode()).isEqualTo("budget.output-tokens"));
        assertThat(scope.snapshot().usage().outputTokens()).isEqualTo(101);
        assertThat(scope.snapshot().usage().cost()).isEqualByComparingTo("0.5");
        assertThat(call.result().toCompletableFuture().join()).isSameAs(accepted);
        assertThat(scope.snapshot().admittedCalls()).isEqualTo(1);
    }

    @Test
    void onePhysicalResponseAndChargeRefinementsDoNotDoubleCountLogicalUsage() throws Exception {
        var scope = scope(RunLimits.builder().maxInputTokens(11).maxCost(BigDecimal.TEN).build());
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var model = accounted(raw(context -> CompletableFuture.completedFuture(answer("single", 10, 2, "0.2"))), store, false, 1);
        var call = submit(scope, "single", model);
        call.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        var id = model.physicalAttempts(request("single"), call.context()).get(0).attempt().reservation().identity();
        store.recordUsage(id, "single", new ModelUsage(10, 2, new BigDecimal("0.2")));
        assertThat(scope.refreshUsage().usage()).isEqualTo(new ModelUsage(10, 2, new BigDecimal("0.2")));
        store.recordUsage(id, "single", new ModelUsage(12, 2, new BigDecimal("0.2")));
        assertThat(scope.refreshUsage().usage().inputTokens()).isEqualTo(12);
        assertThat(scope.snapshot().usage().inputTokensReported()).isFalse();
        assertThat(scope.snapshot().usage().cost()).isEqualByComparingTo("0.2");
        assertThatThrownBy(() -> submit(scope, "blocked", raw(context -> CompletableFuture.completedFuture(answer("unused", 0, 0, "0")))))
            .isInstanceOfSatisfying(AgentLoopState.Failure.class, failure -> assertThat(failure.reasonCode()).isEqualTo("budget.input-tokens"));
    }

    @Test
    void pendingPhysicalAmountsCountButMissingPendingUsageIsNotASettledStrictFailure() throws Exception {
        var scope = scope(RunLimits.builder().maxInputTokens(100).maxCost(BigDecimal.TEN)
                .usageEvidencePolicy(UsageEvidencePolicy.REQUIRE_TOKEN_COUNTS).build());
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var pending = new CompletableFuture<ModelResponse>();
        var model = accounted(raw(context -> pending), store, false, 1);
        var open = submit(scope, "open", model);
        var next = submit(scope, "ordinary", raw(context -> CompletableFuture.completedFuture(answer("ordinary", 1, 1, "0"))));
        next.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        var id = model.physicalAttempts(request("open"), open.context()).get(0).attempt().reservation().identity();
        store.recordUsage(id, "reported-before-terminal", ModelUsage.tokens(100, 0));
        assertThatThrownBy(() -> submit(scope, "blocked", raw(context -> CompletableFuture.completedFuture(answer("unused", 0, 0, "0")))))
            .isInstanceOfSatisfying(AgentLoopState.Failure.class, failure -> assertThat(failure.reasonCode()).isEqualTo("budget.input-tokens"));
        assertThat(scope.snapshot().usage().inputTokens()).isEqualTo(101);
        assertThat(scope.snapshot().usage().complete()).isFalse();
        open.cancel("test complete");
    }

    @Test
    void strictBudgetRejectsMissingPriorPhysicalAttemptAfterLogicalSettlement() throws Exception {
        var scope = scope(RunLimits.builder().maxCost(BigDecimal.TEN)
                .usageEvidencePolicy(UsageEvidencePolicy.REQUIRE_TOKEN_COUNTS).build());
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var first = new CompletableFuture<ModelResponse>(); var entries = new AtomicInteger();
        var model = accounted(raw(context -> entries.incrementAndGet() == 1 ? first
                : CompletableFuture.completedFuture(answer("winner", 1, 1, "0.2"))), store, true, 2);
        var call = submit(scope, "missing", model);
        assertThatThrownBy(() -> call.result().toCompletableFuture().get(5, TimeUnit.SECONDS)).cause()
            .isInstanceOfSatisfying(AgentLoopState.Failure.class, failure -> {
                assertThat(failure.termination()).isEqualTo(RunTermination.LIMIT_UNVERIFIABLE);
                assertThat(failure.reasonCode()).isEqualTo("budget.tokens-unreported");
            });
        assertThat(scope.snapshot().usage().inputTokens()).isEqualTo(1);
        assertThat(scope.snapshot().usage().inputTokensReported()).isFalse();
    }

    @Test
    void physicalOverflowIsExplicitAndCannotThrowDuringTerminalFreeze() throws Exception {
        var scope = scope(RunLimits.builder().maxInputTokens(Long.MAX_VALUE).maxOutputTokens(Long.MAX_VALUE).maxCost(BigDecimal.TEN).build());
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var model = accounted(raw(context -> CompletableFuture.completedFuture(answer("large", Long.MAX_VALUE, 0, "0.2"))), store, false, 1);
        var call = submit(scope, "overflow", model);
        call.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        var id = model.physicalAttempts(request("overflow"), call.context()).get(0).attempt().reservation().identity();
        store.recordUsage(id, "extra-physical-charge", new ModelUsage(1, 0, BigDecimal.ZERO));
        var current = scope.refreshUsage();
        assertThat(current.overflow()).isTrue();
        assertThat(current.usage().inputTokens()).isEqualTo(Long.MAX_VALUE);
        assertThat(current.usage().complete()).isFalse();
        assertThatThrownBy(call::requireAdoption).isInstanceOfSatisfying(RunStop.class,
                failure -> assertThat(failure.reasonCode()).isEqualTo("budget.usage-overflow"));
        assertThatThrownBy(() -> submit(scope, "blocked", raw(context -> CompletableFuture.completedFuture(answer("unused", 0, 0, "0")))))
            .isInstanceOfSatisfying(RunStop.class, failure -> assertThat(failure.reasonCode()).isEqualTo("budget.usage-overflow"));
        var frozen = scope.freeze();
        assertThat(frozen.overflow()).isTrue(); assertThat(scope.freeze()).isSameAs(frozen);
        assertThat(scope.frozenCallUsage()).singleElement().satisfies(observed -> {
            assertThat(observed.overflow()).isTrue();
            assertThat(observed.usage().inputTokens()).isEqualTo(Long.MAX_VALUE);
            assertThat(observed.usage().complete()).isFalse();
        });
    }

    @Test
    void evidenceReadersRunOutsideScopeMonitorAndSnapshotRemainsAnInMemoryRead() throws Exception {
        var scope = scope(RunLimits.builder().maxCost(BigDecimal.TEN).build());
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var delegate = accounted(raw(context -> CompletableFuture.completedFuture(answer("read", 5, 2, "0.2"))), store, false, 1);
        var reads = new AtomicInteger(); var failReads = new AtomicBoolean();
        var model = new Observed(delegate) {
            @Override public List<ModelAttemptStore.AttemptEvidence> physicalAttempts(ModelRequest request, ModelCallContext context) {
                assertThat(Thread.holdsLock(scope)).isFalse();
                reads.incrementAndGet(); scope.snapshot();
                if (failReads.get()) throw new IllegalStateException("temporarily unavailable");
                return super.physicalAttempts(request, context);
            }
        };
        var call = submit(scope, "observed", model); call.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        int before = reads.get(); scope.snapshot(); call.usage();
        assertThat(reads).hasValue(before);
        failReads.set(true);
        var unavailable = scope.refreshUsage();
        assertThat(unavailable.usage().inputTokens()).isEqualTo(5);
        assertThat(unavailable.usage().complete()).isFalse();
        assertThatThrownBy(() -> submit(scope, "blocked", raw(context -> CompletableFuture.completedFuture(answer("unused", 0, 0, "0")))))
            .isInstanceOfSatisfying(RunStop.class, failure -> assertThat(failure.reasonCode()).isEqualTo("budget.attempt-evidence-unavailable"));
        var frozen = scope.freeze(); assertThat(frozen.usage().complete()).isFalse();
        assertThat(scope.frozenCallUsage()).singleElement().satisfies(observed -> {
            assertThat(observed.usage().inputTokens()).isEqualTo(5);
            assertThat(observed.usage().complete()).isFalse();
        });
        failReads.set(false);
        assertThat(scope.refreshUsage().usage().complete()).isTrue();
        assertThat(scope.freeze()).isSameAs(frozen);
        assertThat(call.result().toCompletableFuture().join().message().requireTextOnly()).isEqualTo("read");
    }

    @Test
    void staleConcurrentReadCannotReplaceNewerPhysicalUsage() throws Exception {
        var scope = scope(RunLimits.builder().maxCost(BigDecimal.TEN).build());
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var delegate = accounted(raw(context -> CompletableFuture.completedFuture(answer("base", 5, 2, "0.2"))), store, false, 1);
        var blockNext = new AtomicBoolean(); var captured = new CountDownLatch(1); var release = new CountDownLatch(1);
        var model = new Observed(delegate) {
            @Override public List<ModelAttemptStore.AttemptEvidence> physicalAttempts(ModelRequest request, ModelCallContext context) {
                var facts = super.physicalAttempts(request, context);
                if (blockNext.compareAndSet(true, false)) {
                    captured.countDown();
                    try { if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("release timed out"); }
                    catch (InterruptedException e) { throw new AssertionError(e); }
                }
                return facts;
            }
        };
        var call = submit(scope, "stale", model); call.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        var id = delegate.physicalAttempts(request("stale"), call.context()).get(0).attempt().reservation().identity();
        var pool = Executors.newSingleThreadExecutor();
        try {
            blockNext.set(true); var old = pool.submit(scope::refreshUsage);
            assertThat(captured.await(5, TimeUnit.SECONDS)).isTrue();
            store.recordUsage(id, "additional", new ModelUsage(7, 0, BigDecimal.ZERO));
            assertThat(scope.refreshUsage().usage().inputTokens()).isEqualTo(12);
            release.countDown();
            assertThat(old.get(5, TimeUnit.SECONDS).usage().inputTokens()).isEqualTo(12);
            assertThat(scope.snapshot().usage().cost()).isEqualByComparingTo("0.2");
        } finally { release.countDown(); pool.shutdownNow(); assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue(); }
    }

    @Test
    void unsupportedOrdinaryEvidenceRetainsLogicalBehavior() throws Exception {
        var scope = scope(RunLimits.defaults());
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var delegate = accounted(raw(context -> CompletableFuture.completedFuture(answer("unsupported", 3, 1, "0.2"))), store, false, 1);
        var model = new Observed(delegate) {
            @Override public List<ModelAttemptStore.AttemptEvidence> physicalAttempts(ModelRequest request, ModelCallContext context) {
                throw new UnsupportedOperationException("legacy store");
            }
        };
        var call = submit(scope, "unsupported", model); call.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertThat(scope.refreshUsage().usage()).isEqualTo(new ModelUsage(3, 1, new BigDecimal("0.2")));
        assertThatCode(call::requireAdoption).doesNotThrowAnyException();
    }

    @Test
    void frozenCallUsageIncludesBothPhysicalAttemptsButOneStartedLogicalCall() throws Exception {
        var scope = scope(RunLimits.builder().maxCost(BigDecimal.TEN).build());
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var first = new CompletableFuture<ModelResponse>();
        var second = new CompletableFuture<ModelResponse>();
        var secondEntered = new CountDownLatch(1);
        var entries = new AtomicInteger();
        var model = accounted(raw(context -> {
            if (entries.incrementAndGet() == 1) return first;
            secondEntered.countDown();
            return second;
        }), store, true, 2);
        var call = submit(scope, "frozen-retry", model);
        assertThat(secondEntered.await(5, TimeUnit.SECONDS)).isTrue();
        first.complete(answer("late-first", 7, 1, "0.02"));
        second.complete(answer("winner", 5, 2, "0.03"));
        call.result().toCompletableFuture().get(5, TimeUnit.SECONDS);

        var frozen = scope.freeze();
        assertThat(frozen.usage()).isEqualTo(new ModelUsage(12, 3, new BigDecimal("0.05")));
        assertThat(scope.frozenCallUsage()).singleElement().satisfies(observed -> {
            assertThat(observed.callId()).isEqualTo(call.callId());
            assertThat(observed.providerStarted()).isTrue();
            assertThat(observed.usage()).isEqualTo(frozen.usage());
        });
        assertThat(entries).hasValue(2);
        assertThat(model.physicalAttempts(request("frozen-retry"), call.context())).hasSize(2);
        assertThat(scope.freeze()).isSameAs(frozen);
        assertThat(submit(scope, "frozen-retry", model)).isSameAs(call);
        assertThat(scope.frozenCallUsage()).hasSize(1);
    }

    @Test
    void frozenPendingCallUsageRemainsUnreportedAfterItsLateSuccess() throws Exception {
        var scope = scope(RunLimits.defaults());
        var pending = new CompletableFuture<ModelResponse>();
        var call = submit(scope, "pending-usage", raw(context -> pending));
        var frozen = scope.freeze();
        var observations = scope.frozenCallUsage();
        assertThat(observations).singleElement().satisfies(observed -> {
            assertThat(observed.providerStarted()).isTrue();
            assertThat(observed.unresolved()).isTrue();
            assertThat(observed.usage().inputTokens()).isZero();
            assertThat(observed.usage().outputTokens()).isZero();
            assertThat(observed.usage().complete()).isFalse();
        });
        pending.complete(answer("late-success", 8, 2, "0.03"));
        call.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertThat(scope.refreshUsage().usage().inputTokens()).isEqualTo(8);
        assertThat(scope.freeze()).isSameAs(frozen);
        assertThat(scope.frozenCallUsage()).isSameAs(observations);
        assertThat(observations.get(0).usage().inputTokens()).isZero();
        assertThat(observations.get(0).usage().complete()).isFalse();
    }

    @Test
    void aCancelledQueuedCallRetainsZeroUsageWithoutBecomingAStartedLogicalCall() {
        var queue = new ArrayList<Runnable>();
        var scope = new RunModelCallScope(RunId.of("never-started"), RunLimits.defaults(),
                Instant.now().plusSeconds(30), Clock.systemUTC(), new BoundaryInvoker(queue::add), () -> false);
        var entries = new AtomicInteger();
        var call = submit(scope, "queued", raw(context -> {
            entries.incrementAndGet();
            return CompletableFuture.completedFuture(answer("unused", 1, 1, "0"));
        }));
        assertThat(call.cancel("cancel before dispatch")).isTrue();
        var frozen = scope.freeze();
        assertThat(frozen.admittedCalls()).isEqualTo(1);
        assertThat(frozen.usage()).isEqualTo(ModelUsage.zero());
        assertThat(scope.frozenCallUsage()).singleElement().satisfies(observed -> {
            assertThat(observed.providerStarted()).isFalse();
            assertThat(observed.usage()).isEqualTo(ModelUsage.zero());
        });
        queue.forEach(Runnable::run);
        assertThat(entries).hasValue(0);
    }

    private static RunModelCallScope scope(RunLimits limits) {
        return new RunModelCallScope(RunId.of("physical-run"), limits, Instant.now().plusSeconds(30), Clock.systemUTC(),
                new BoundaryInvoker(Runnable::run), () -> false);
    }
    private static RunModelCallScope.Call submit(RunModelCallScope scope, String id, AgentModel model) {
        return scope.submit(TurnId.of(id), model, request(id), Optional.empty(), RunStepAuthority.UNRESTRICTED, ignored -> {});
    }
    private static ModelRequest request(String text) {
        return new ModelRequest(List.of(AgentMessage.user(MessageId.of("input"), text)), List.of(), Map.of());
    }
    private static AccountedAgentModel accounted(AgentModel model, ModelAttemptStore store, boolean generation, int attempts) {
        return new AccountedAgentModel(model, store, new ModelAttemptPolicy("physical-budget", ModelAttemptPolicy.CostMode.STRICT,
                generation, generation ? Duration.ofMillis(100) : Duration.ofSeconds(5), attempts, Set.of()),
                ignored -> new ModelAttemptCost(new BigDecimal("0.4"), true), Clock.systemUTC());
    }
    private static ModelResponse answer(String text, long input, long output, String cost) {
        return new ModelResponse(AgentMessage.assistant(MessageId.of(text), text, List.of()), Optional.of(text),
                ModelResponseStatus.COMPLETE, "stop", new ModelUsage(input, output, new BigDecimal(cost)), Map.of());
    }
    private static AgentModel raw(Function<ModelCallContext, CompletionStage<ModelResponse>> generate) {
        return new AgentModel() {
            public String id() { return "physical-model"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink) { return generate.apply(context); }
        };
    }
    private static class Observed implements AgentModel, ModelAttemptEvidence {
        final AccountedAgentModel delegate;
        Observed(AccountedAgentModel delegate) { this.delegate = delegate; }
        public String id() { return delegate.id(); }
        public String modelId() { return id(); }
        public ModelCapabilities capabilities() { return delegate.capabilities(); }
        public ModelAttemptPolicy policy() { return delegate.policy(); }
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink) { return delegate.generate(request, context, sink); }
        public Optional<AcceptedOutcome> acceptedOutcome(ModelRequest request, ModelCallContext context) { return delegate.acceptedOutcome(request, context); }
        public List<ModelAttemptStore.AttemptEvidence> physicalAttempts(ModelRequest request, ModelCallContext context) { return delegate.physicalAttempts(request, context); }
    }
}
