package io.github.ohyusu.longo.core.model;

import static org.assertj.core.api.Assertions.*;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.*;
import org.junit.jupiter.api.Test;

class ModelAttemptObservationTest {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void asynchronousPreviewFailurePreservesOriginalResponseAndItsAcceptedCharge(boolean failLookup) throws Exception {
        var armed = new AtomicBoolean();
        var fault = new CountDownLatch(1);
        var store = new DelegatingStore() {
            @Override public Optional<Attempt> find(Identity id) {
                if (failLookup && armed.compareAndSet(true, false)) {
                    fault.countDown();
                    throw new IllegalStateException("progress lookup unavailable");
                }
                return super.find(id);
            }
        };
        var producer = new CompletableFuture<Consumer<ModelStreamEvent>>();
        var physical = new CompletableFuture<ModelResponse>();
        var provider = new AgentModel() {
            public String id() { return "preview-fault"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                producer.complete(sink);
                return physical;
            }
        };
        var logical = accounted(provider, store, policy(true, 1)).generate(request("observe"), context("fault", "1"), event -> {
            if (!failLookup && armed.compareAndSet(true, false)) {
                fault.countDown();
                throw new AssertionError("broken observer");
            }
        }).toCompletableFuture();
        var stream = producer.get(5, TimeUnit.SECONDS);
        stream.accept(new ModelStreamEvent.OutputTextDelta("first"));
        armed.set(true);
        stream.accept(new ModelStreamEvent.OutputTextDelta("buffered"));
        assertThat(fault.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(logical).isNotDone();
        ModelResponse answer = answer("accepted", "0.2");
        physical.complete(answer);
        ModelResponse returned = logical.get(5, TimeUnit.SECONDS);
        assertThat(returned.message().requireTextOnly()).isEqualTo("accepted");
        assertThat(returned.providerResponseId()).isEqualTo(answer.providerResponseId());
        var retained = store.find(new ModelAttemptStore.Identity("original-run", "fault", 1)).orElseThrow();
        assertThat(retained.outcome()).isEqualTo(ModelAttemptStore.Outcome.KNOWN_RESPONSE);
        assertThat(retained.response()).contains(answer);
        assertThat(store.usage("original-run").observedCost()).isEqualByComparingTo("0.2");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void observedTerminalFactWinsBeforeAnAlreadyAdmittedPreviewReturns(boolean fails) throws Exception {
        var clock = new ModelAttemptAccountingTest.MutableClock();
        var committed = new CountDownLatch(1);
        var store = new DelegatingStore(clock) {
            @Override public Attempt respond(Identity id, ModelResponse response) {
                var settled = super.respond(id, response);
                committed.countDown();
                return settled;
            }
            @Override public Attempt fail(Identity id, Optional<String> code, Duration delay,
                    Optional<String> response, ModelUsage usage) {
                var settled = super.fail(id, code, delay, response, usage);
                committed.countDown();
                return settled;
            }
        };
        var previewEntered = new CountDownLatch(1);
        var releasePreview = new CountDownLatch(1);
        var stream = new AtomicReference<Consumer<ModelStreamEvent>>();
        var physical = new CompletableFuture<ModelResponse>();
        var provider = new AgentModel() {
            public String id() { return "blocked-preview"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                stream.set(sink);
                return physical;
            }
        };
        var policy = new ModelAttemptPolicy("preview-isolation", ModelAttemptPolicy.CostMode.STRICT,
                true, Duration.ofSeconds(30), 1, Set.of());
        var model = new AccountedAgentModel(provider, store, policy,
                ignored -> new ModelAttemptCost(new BigDecimal("0.4"), true), clock);
        var context = new ModelCallContext(RunId.of("preview-run"), TurnId.of("turn"),
                clock.instant().plusSeconds(60), () -> false, Optional.empty(),
                RunLimits.builder().maxCost(BigDecimal.ONE).build());
        var response = answer("terminal", "0.2");
        var logical = model.generate(request("work"), context, event -> {
            if (event instanceof ModelStreamEvent.OutputTextDelta) {
                previewEntered.countDown();
                try {
                    assertThat(releasePreview.await(5, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            }
        }).toCompletableFuture();
        var id = new ModelAttemptStore.Identity("preview-run", "turn", 1);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var preview = workers.submit(() -> stream.get().accept(new ModelStreamEvent.OutputTextDelta("preview")));
            assertThat(previewEntered.await(3, TimeUnit.SECONDS)).isTrue();
            var completion = workers.submit(() -> fails
                    ? physical.completeExceptionally(new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE,
                            "provider-rejected", "original failure", null, response.providerResponseId(),
                            Optional.empty(), response.usage()))
                    : physical.complete(response));
            boolean persisted = committed.await(1, TimeUnit.SECONDS);
            clock.current.set(store.find(id).orElseThrow().reservation().responseDeadline());
            var winner = store.closeWindow(id);
            assertThat(winner.outcome()).as("a blocked preview cannot hand the response window to recovery")
                    .isEqualTo(fails ? ModelAttemptStore.Outcome.KNOWN_FAILURE : ModelAttemptStore.Outcome.KNOWN_RESPONSE);
            assertThat(persisted).isTrue();
            assertThat(logical).as("public completion still follows the admitted preview").isNotDone();
            releasePreview.countDown();
            preview.get(3, TimeUnit.SECONDS);
            assertThat(completion.get(3, TimeUnit.SECONDS)).isTrue();
            if (fails) {
                assertThatThrownBy(() -> logical.get(3, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(ModelExecutionException.class)
                        .satisfies(problem -> assertThat(((ModelExecutionException) problem.getCause()).errorCode())
                                .isEqualTo("provider-rejected"));
            } else {
                assertThat(logical.get(3, TimeUnit.SECONDS).message().requireTextOnly()).isEqualTo("terminal");
            }
            assertThat(store.usage("preview-run").observedCost()).isEqualByComparingTo("0.2");
        } finally {
            releasePreview.countDown();
            workers.shutdownNow();
            assertThat(workers.awaitTermination(3, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void storeWindowAdmissionCanConsumeTheRemainingLocalAuthority() {
        var clock = new ModelAttemptAccountingTest.MutableClock();
        var cancelled = new AtomicBoolean();
        var entries = new AtomicInteger();
        var store = new DelegatingStore(clock) {
            @Override public Attempt closeWindow(Identity id) {
                Attempt open = super.closeWindow(id);
                cancelled.set(true);
                return open;
            }
        };
        var policy = new ModelAttemptPolicy("store-clock-cancel", ModelAttemptPolicy.CostMode.STRICT,
                true, Duration.ofSeconds(30), 2, Set.of("MODEL_ATTEMPT_CANCELLED"));
        var model = new AccountedAgentModel(model(context -> {
            entries.incrementAndGet();
            return CompletableFuture.completedFuture(answer("unexpected", "0.2"));
        }), store, policy, ignored -> new ModelAttemptCost(new BigDecimal("0.4"), true), clock);
        var context = new ModelCallContext(RunId.of("store-cancel-run"), TurnId.of("turn"),
                clock.instant().plusSeconds(60), cancelled::get, Optional.empty(),
                RunLimits.builder().maxCost(BigDecimal.ONE).build());
        assertThatThrownBy(() -> model.generate(request("work"), context, ignored -> {}).toCompletableFuture().join())
                .hasCauseInstanceOf(ModelExecutionException.class)
                .satisfies(failure -> {
                    var cause = (ModelExecutionException) failure.getCause();
                    assertThat(cause.errorCode()).isEqualTo("MODEL_ATTEMPT_CANCELLED");
                    assertThat(cause.usage()).isEqualTo(ModelUsage.zero());
                });
        assertThat(entries).hasValue(0);
        assertThat(store.usage("store-cancel-run").decisionCost()).isEqualByComparingTo("0");
    }

    @Test
    void currentReadDoesNotReserveDispatchOrCloseAnOpenWindow() throws Exception {
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var entries = new AtomicInteger();
        var pending = new CompletableFuture<ModelResponse>();
        var model = accounted(model(context -> { entries.incrementAndGet(); return pending; }), store, policy(false, 1));
        var request = request("read"); var context = context("read-call", "1");
        assertThat(model.physicalAttempts(request, context)).isEmpty();
        assertThat(entries).hasValue(0);
        var result = model.generate(request, context, ignored -> {});
        var open = model.physicalAttempts(request, context);
        assertThat(open).hasSize(1);
        assertThat(open.get(0).attempt().outcome()).isEqualTo(ModelAttemptStore.Outcome.OPEN);
        assertThat(open.get(0).usageObservations()).isEmpty();
        assertThat(store.find(open.get(0).attempt().reservation().identity())).contains(open.get(0).attempt());
        assertThat(entries).hasValue(1);
        pending.complete(answer("accepted", "0.2"));
        result.toCompletableFuture().get(5, TimeUnit.SECONDS);
        var accepted = model.physicalAttempts(request, context);
        assertThat(accepted.get(0).attempt().outcome()).isEqualTo(ModelAttemptStore.Outcome.KNOWN_RESPONSE);
        assertThat(accepted.get(0).attempt().response().orElseThrow().message().requireTextOnly()).isEqualTo("accepted");
        assertThat(accepted.get(0).usageObservations()).containsExactly(
            new ModelAttemptStore.UsageObservation("accepted", new ModelUsage(2, 1, new BigDecimal("0.2"))));
        assertThat(open.get(0).attempt().outcome()).isEqualTo(ModelAttemptStore.Outcome.OPEN);
        assertThat(open.get(0).usageObservations()).isEmpty();
        assertThatThrownBy(() -> accepted.clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> accepted.get(0).usageObservations().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThat(entries).hasValue(1);
    }

    @Test
    void concurrentCurrentReadSeesAnAtomicDecisionAndUsageSet() throws Exception {
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var pending = new CompletableFuture<ModelResponse>();
        var model = accounted(model(context -> pending), store, policy(false, 1));
        var request = request("atomic"); var context = context("atomic-call", "1");
        var completion = model.generate(request, context, ignored -> {});
        var gate = new CyclicBarrier(3);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var writer = pool.submit(() -> { gate.await(5, TimeUnit.SECONDS); return pending.complete(answer("atomic-response", "0.2")); });
            var reader = pool.submit(() -> { gate.await(5, TimeUnit.SECONDS); return model.physicalAttempts(request, context); });
            gate.await(5, TimeUnit.SECONDS);
            var observed = reader.get(5, TimeUnit.SECONDS).get(0);
            assertThat(observed.attempt().outcome()).isIn(ModelAttemptStore.Outcome.OPEN, ModelAttemptStore.Outcome.KNOWN_RESPONSE);
            if (observed.attempt().outcome() == ModelAttemptStore.Outcome.OPEN) {
                assertThat(observed.attempt().response()).isEmpty();
                assertThat(observed.usageObservations()).isEmpty();
            } else {
                assertThat(observed.attempt().response()).isPresent();
                assertThat(observed.usageObservations()).containsExactly(new ModelAttemptStore.UsageObservation(
                    "atomic-response", new ModelUsage(2, 1, new BigDecimal("0.2"))));
            }
            assertThat(writer.get(5, TimeUnit.SECONDS)).isTrue();
            completion.toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(model.physicalAttempts(request, context).get(0).attempt().outcome()).isEqualTo(ModelAttemptStore.Outcome.KNOWN_RESPONSE);
        } finally { pool.shutdownNow(); assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue(); }
    }

    @Test
    void realRetriesExposeLateAndConflictingUsageWithoutChangingOriginalWinner() throws Exception {
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var first = new CompletableFuture<ModelResponse>();
        var entries = new AtomicInteger();
        var policy = new ModelAttemptPolicy("window", ModelAttemptPolicy.CostMode.STRICT, true, Duration.ofMillis(40), 2, Set.of());
        var model = accounted(model(context -> entries.incrementAndGet() == 1 ? first
            : CompletableFuture.completedFuture(answer("winner", "0.2"))), store, policy);
        var request = request("retry"); var context = context("retry-call", "1");
        var result = model.generate(request, context, ignored -> {}).toCompletableFuture().get(5, TimeUnit.SECONDS);
        var original = model.physicalAttempts(request, context);
        assertThat(entries).hasValue(2);
        assertThat(original).hasSize(2);
        assertThat(original.get(0).attempt().outcome()).isEqualTo(ModelAttemptStore.Outcome.NO_USABLE_RESPONSE);
        assertThat(original.get(0).attempt().response()).isEmpty();
        assertThat(original.get(0).usageObservations()).isEmpty();
        assertThat(original.get(1).attempt().response().orElseThrow().message().requireTextOnly()).isEqualTo("winner");
        first.complete(answer("late", "0.3"));
        var id = original.get(0).attempt().reservation().identity();
        store.recordUsage(id, "late", new ModelUsage(2, 1, new BigDecimal("0.3")));
        store.recordUsage(id, "late", new ModelUsage(2, 1, new BigDecimal("0.5")));
        var current = model.physicalAttempts(request, context);
        assertThat(current.get(0).usageObservations()).containsExactly(
            new ModelAttemptStore.UsageObservation("late", new ModelUsage(2, 1, new BigDecimal("0.3"))),
            new ModelAttemptStore.UsageObservation("late", new ModelUsage(2, 1, new BigDecimal("0.5"))));
        assertThat(current.get(0).attempt().response()).isEmpty();
        assertThat(current.get(0).attempt().outcome()).isEqualTo(ModelAttemptStore.Outcome.NO_USABLE_RESPONSE);
        assertThat(current.get(1).attempt()).isEqualTo(original.get(1).attempt());
        assertThat(original.get(0).usageObservations()).isEmpty();
        assertThat(store.usage(context.runId().value()).conflictingCharges()).isTrue();
        assertThat(model.generate(request, context, ignored -> {}).toCompletableFuture().join()).isEqualTo(result);
        assertThat(entries).hasValue(2);
    }

    @Test
    void wrongRequestPolicyBudgetOrPhysicalContextCannotReadAsOriginalCall() throws Exception {
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var entries = new AtomicInteger();
        var raw = model(context -> { entries.incrementAndGet(); return CompletableFuture.completedFuture(answer("ok", "0.2")); });
        var policy = policy(false, 1); var model = accounted(raw, store, policy);
        var request = request("exact"); var context = context("bound-call", "1");
        model.generate(request, context, ignored -> {}).toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertThatThrownBy(() -> model.physicalAttempts(request("changed"), context)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> model.physicalAttempts(request, context("bound-call", "2"))).isInstanceOf(IllegalStateException.class);
        var changedPolicy = new ModelAttemptPolicy(policy.identity(), policy.costMode(), policy.generationOnly(),
            policy.responseWindow(), 2, policy.retryableFailureCodes());
        assertThatThrownBy(() -> accounted(raw, store, changedPolicy).physicalAttempts(request, context)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> model.physicalAttempts(request, context.physicalAttempt(1, context.deadline())))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(model.physicalAttempts(request, context)).hasSize(1);
        assertThat(entries).hasValue(1);
    }

    @Test
    void originalKnownFailureAndUnknownReservationRemainDistinct() {
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var entries = new AtomicInteger();
        var model = accounted(model(context -> {
            entries.incrementAndGet();
            return CompletableFuture.failedFuture(new ModelExecutionException(ModelFailureKind.UNKNOWN, "unknown", "unknown"));
        }), store, policy(false, 1));
        var request = request("failure"); var unknownContext = context("unknown-call", "1");
        assertThatThrownBy(() -> model.generate(request, unknownContext, ignored -> {}).toCompletableFuture().join()).hasCauseInstanceOf(ModelExecutionException.class);
        var unknown = model.physicalAttempts(request, unknownContext).get(0);
        assertThat(unknown.attempt().outcome()).isEqualTo(ModelAttemptStore.Outcome.UNKNOWN);
        assertThat(unknown.attempt().response()).isEmpty();
        assertThat(unknown.usageObservations()).isEmpty();
        var knownModel = accounted(model(context -> {
            entries.incrementAndGet();
            return CompletableFuture.failedFuture(new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "failed", "failed",
                null, Optional.of("failure-response"), Optional.empty(), new ModelUsage(3, 2, new BigDecimal("0.2"))));
        }), store, policy(false, 1));
        var knownContext = context("known-call", "1");
        assertThatThrownBy(() -> knownModel.generate(request, knownContext, ignored -> {}).toCompletableFuture().join()).hasCauseInstanceOf(ModelExecutionException.class);
        var known = knownModel.physicalAttempts(request, knownContext).get(0);
        assertThat(known.attempt().outcome()).isEqualTo(ModelAttemptStore.Outcome.KNOWN_FAILURE);
        assertThat(known.attempt().failure().orElseThrow().providerResponseId()).contains("failure-response");
        assertThat(known.usageObservations()).containsExactly(new ModelAttemptStore.UsageObservation("failure-response", new ModelUsage(3, 2, new BigDecimal("0.2"))));
        assertThat(model.physicalAttempts(request, unknownContext).get(0)).isEqualTo(unknown);
        assertThat(entries).hasValue(2);
    }

    @Test
    void capacityReturnsEveryRetainedVersionAndRejectsOverflowWithoutTruncation() {
        var store = new InMemoryModelAttemptStore(Clock.systemUTC());
        var id = new ModelAttemptStore.Identity("capacity-run", "capacity-call", 1);
        var reservation = new ModelAttemptStore.Reservation(id, "a".repeat(64), policy(false, 1),
            new ModelAttemptCost(BigDecimal.ONE, true), BigDecimal.TEN, Instant.now().plusSeconds(30));
        store.reserve(reservation);
        for (int charge = 0; charge < 256; charge++) {
            for (int version = 0; version < 16; version++) store.recordUsage(id, "charge-" + charge, ModelUsage.tokens(version, version));
        }
        var complete = store.observeCall(id.runId(), id.callId());
        assertThat(complete.get(0).usageObservations()).hasSize(4096);
        assertThatThrownBy(() -> store.recordUsage(id, "charge-overflow", ModelUsage.zero())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.recordUsage(id, "charge-0", ModelUsage.tokens(16, 16))).isInstanceOf(IllegalStateException.class);
        assertThat(store.observeCall(id.runId(), id.callId())).isEqualTo(complete);
        var tooMany = new ArrayList<>(complete.get(0).usageObservations());
        tooMany.add(new ModelAttemptStore.UsageObservation("extra", ModelUsage.zero()));
        assertThatThrownBy(() -> new ModelAttemptStore.AttemptEvidence(complete.get(0).attempt(), tooMany)).isInstanceOf(IllegalArgumentException.class);
        var tooManyCharges = new ArrayList<ModelAttemptStore.UsageObservation>();
        for (int charge = 0; charge < 257; charge++) tooManyCharges.add(new ModelAttemptStore.UsageObservation("c" + charge, ModelUsage.zero()));
        assertThatThrownBy(() -> new ModelAttemptStore.AttemptEvidence(complete.get(0).attempt(), tooManyCharges)).isInstanceOf(IllegalArgumentException.class);
        var tooManyVersions = new ArrayList<ModelAttemptStore.UsageObservation>();
        for (int version = 0; version < 17; version++) tooManyVersions.add(new ModelAttemptStore.UsageObservation("same", ModelUsage.tokens(version, version)));
        assertThatThrownBy(() -> new ModelAttemptStore.AttemptEvidence(complete.get(0).attempt(), tooManyVersions)).isInstanceOf(IllegalArgumentException.class);
        var mutable = new ArrayList<ModelAttemptStore.UsageObservation>();
        var copied = new ModelAttemptStore.AttemptEvidence(complete.get(0).attempt(), mutable);
        mutable.add(new ModelAttemptStore.UsageObservation("later", ModelUsage.zero()));
        assertThat(copied.usageObservations()).isEmpty();
    }

    @Test
    void capabilityDefaultsUnsupportedAndMalformedStoreIdentityOrSequenceFailsClosed() {
        var request = request("exact"); var context = context("original-call", "1");
        AgentModel raw = model(ignored -> { throw new AssertionError("read dispatched"); });
        var unsupported = new DelegatingStore();
        assertThatThrownBy(() -> accounted(raw, unsupported, policy(false, 2)).physicalAttempts(request, context))
            .isInstanceOf(UnsupportedOperationException.class);
        String binding = ModelRequestIdentity.digest(raw.id(), policy(false, 2).identity(), request);
        for (var id : List.of(new ModelAttemptStore.Identity("other-run", "original-call", 1),
                new ModelAttemptStore.Identity(context.runId().value(), "original-call", 2))) {
            var reservation = new ModelAttemptStore.Reservation(id, binding, policy(false, 2),
                new ModelAttemptCost(new BigDecimal("0.4"), true), BigDecimal.ONE, context.deadline());
            var attempt = new ModelAttemptStore.Attempt(reservation, ModelAttemptStore.Outcome.OPEN, Optional.empty(),
                new BigDecimal("0.4"), Optional.empty(), Optional.empty());
            var malformed = new DelegatingStore() {
                @Override public List<AttemptEvidence> observeCall(String run, String call) { return List.of(new AttemptEvidence(attempt, List.of())); }
            };
            assertThatThrownBy(() -> accounted(raw, malformed, policy(false, 2)).physicalAttempts(request, context))
                .isInstanceOf(IllegalStateException.class);
        }
    }

    private static AccountedAgentModel accounted(AgentModel model, ModelAttemptStore store, ModelAttemptPolicy policy) {
        return new AccountedAgentModel(model, store, policy, ignored -> new ModelAttemptCost(new BigDecimal("0.4"), true), Clock.systemUTC());
    }
    private static ModelAttemptPolicy policy(boolean generation, int attempts) {
        return new ModelAttemptPolicy("observation-policy", ModelAttemptPolicy.CostMode.STRICT, generation, Duration.ofSeconds(5), attempts, Set.of());
    }
    private static ModelCallContext context(String call, String cost) {
        return new ModelCallContext(RunId.of("original-run"), TurnId.of(call), Instant.now().plusSeconds(30), () -> false,
            Optional.empty(), RunLimits.builder().maxCost(new BigDecimal(cost)).build());
    }
    private static ModelRequest request(String text) {
        return new ModelRequest(List.of(AgentMessage.user(MessageId.of("request"), text)), List.of(), Map.of());
    }
    private static ModelResponse answer(String text, String cost) {
        return new ModelResponse(AgentMessage.assistant(MessageId.of(text), text, List.of()), Optional.of(text),
            ModelResponseStatus.COMPLETE, "stop", new ModelUsage(2, 1, new BigDecimal(cost)), Map.of());
    }
    private static AgentModel model(Function<ModelCallContext, CompletionStage<ModelResponse>> generate) {
        return new AgentModel() {
            public String id() { return "observed-model"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink) { return generate.apply(context); }
        };
    }
    @Test
    void anExistingStoreFreezesLocalCancellationEvenWhenTheSameProviderCodeCanRetry() {
        var legacy = new DelegatingStore();
        var id = new ModelAttemptStore.Identity("legacy", "call", 1);
        var policy = new ModelAttemptPolicy("legacy", ModelAttemptPolicy.CostMode.STRICT, false,
                Duration.ofSeconds(30), 2, Set.of("MODEL_ATTEMPT_CANCELLED"));
        legacy.reserve(new ModelAttemptStore.Reservation(id, "a".repeat(64), policy,
                new ModelAttemptCost(new BigDecimal("0.4"), true), BigDecimal.ONE, Instant.now().plusSeconds(10)));
        var stopped = legacy.cancelBeforeDispatch(id);
        assertThat(stopped.failure().orElseThrow().retryNotBefore()).isEmpty();
        assertThat(stopped.failure().orElseThrow().usage()).isEqualTo(ModelUsage.zero());
        assertThat(legacy.usage("legacy").decisionCost()).isEqualByComparingTo("0");
    }

    private static class DelegatingStore implements ModelAttemptStore {
        private final InMemoryModelAttemptStore delegate;
        private DelegatingStore() { this(Clock.systemUTC()); }
        private DelegatingStore(Clock clock) { delegate = new InMemoryModelAttemptStore(clock); }
        public boolean reserve(Reservation value) { return delegate.reserve(value); }
        public Optional<Attempt> find(Identity id) { return delegate.find(id); }
        public Attempt respond(Identity id, ModelResponse response) { return delegate.respond(id, response); }
        public Attempt closeWindow(Identity id) { return delegate.closeWindow(id); }
        public Attempt fail(Identity id, Optional<String> code, Duration delay, Optional<String> response, ModelUsage usage) { return delegate.fail(id, code, delay, response, usage); }
        public void recordUsage(Identity id, String charge, ModelUsage usage) { delegate.recordUsage(id, charge, usage); }
        public UsageView usage(String run) { return delegate.usage(run); }
    }
}
