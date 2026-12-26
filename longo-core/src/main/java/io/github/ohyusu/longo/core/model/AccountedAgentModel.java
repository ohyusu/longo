package io.github.ohyusu.longo.core.model;

import io.github.ohyusu.longo.api.message.AgentMessage;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelAttemptCost;
import io.github.ohyusu.longo.api.model.ModelAttemptPolicy;
import io.github.ohyusu.longo.api.model.ModelAttemptStore;
import io.github.ohyusu.longo.api.model.ModelAttemptStore.Attempt;
import io.github.ohyusu.longo.api.model.ModelAttemptStore.Identity;
import io.github.ohyusu.longo.api.model.ModelAttemptStore.Outcome;
import io.github.ohyusu.longo.api.model.ModelAttemptStore.Reservation;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelUsage;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.function.Predicate;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Explicit accounting profile usable by both Local and Durable model bindings.
 * Reservation is committed before each call. Only an attested generation-only
 * contract can retry after its response acceptance window closes. This adapter
 * does not own a recovery worker and never reconstructs unknown business results.
 */
public final class AccountedAgentModel implements AgentModel, ModelAttemptEvidence {
    private final AgentModel delegate;
    private final ModelAttemptStore store;
    private final ModelAttemptPolicy policy;
    private final Function<ModelRequest, ModelAttemptCost> cost;
    private final Clock clock;

    /**
     * Creates an accounting wrapper around the supplied Provider model.
     *
     * @param delegate Provider model invoked for each admitted physical attempt
     * @param store store retaining pre-dispatch reservations and response-window decisions
     * @param policy accounting and retry policy for this binding
     * @param cost function computing the reserved cost for the exact request
     * @param clock clock used for attempt deadlines and retry timing
     */
    public AccountedAgentModel(AgentModel delegate, ModelAttemptStore store, ModelAttemptPolicy policy,
            Function<ModelRequest, ModelAttemptCost> cost, Clock clock) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.store = Objects.requireNonNull(store, "store");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.cost = Objects.requireNonNull(cost, "cost");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public ModelAttemptPolicy policy() {
        return policy;
    }

    /**
     * Keeps accounting outermost while Host instrumentation wraps each physical Provider call.
     *
     * @param decorator instrumentation that returns a non-null Provider with the same model identity
     * @return new accounting wrapper sharing the store, policy, cost function and clock
     */
    public AccountedAgentModel decorateProvider(UnaryOperator<AgentModel> decorator) {
        AgentModel decorated = Objects.requireNonNull(decorator.apply(delegate), "decorated Provider");
        if (!decorated.id().equals(delegate.id())
                || !decorated.executionScope().equals(delegate.executionScope())) {
            throw new IllegalArgumentException("Provider instrumentation changed identity");
        }
        return new AccountedAgentModel(decorated, store, policy, cost, clock);
    }

    @Override
    public String id() {
        return delegate.id();
    }

    @Override
    public Optional<String> executionScope() {
        return delegate.executionScope();
    }

    @Override
    public Optional<String> modelExecutionScope() {
        return executionScope();
    }

    @Override
    public String modelId() {
        return id();
    }

    @Override
    public ModelCapabilities capabilities() {
        return delegate.capabilities();
    }

    /**
     * Reads committed response or terminal failure evidence without reserving or dispatching.
     */
    public Optional<AcceptedOutcome> acceptedOutcome(ModelRequest request, ModelCallContext context) {
        String binding = ModelRequestIdentity.digest(id(), executionScope(), policy.identity(), request);
        for (int n = 1; n <= policy.maxAttempts(); n++) {
            Optional<Attempt> saved = store.find(new Identity(context.runId().value(), context.turnId().value(), n));
            if (saved.isEmpty()) {
                return Optional.empty();
            }
            Attempt attempt = saved.orElseThrow();
            if (!attempt.reservation().bindingDigest().equals(binding) || !attempt
                .reservation()
                .policy()
                .equals(policy) || attempt.reservation().runCostLimit().compareTo(context.runLimits().maxCost()) != 0) {
                throw new IllegalStateException("Accepted outcome binding conflict");
            }
            if (attempt.outcome() == Outcome.KNOWN_RESPONSE) {
                try {
                    return Optional.of(
                            new AcceptedOutcome(Optional.of(response(attempt)), Optional.empty(),
                                    attempt.acceptedAt().orElseThrow()));
                } catch (ModelExecutionException rejected) {
                    return Optional.of(
                            new AcceptedOutcome(Optional.empty(), Optional.of(rejected.errorCode()),
                                    attempt.acceptedAt().orElseThrow(), rejected.providerResponseId(), rejected.usage()));
                }
            }
            if (attempt.outcome() == Outcome.KNOWN_FAILURE && !canRetryBefore(attempt, context.deadline())) {
                var failure = attempt.failure().orElseThrow();
                return Optional.of(
                        new AcceptedOutcome(Optional.empty(), Optional.of(attempt.accountedFailureCode()), failure.observedAt(),
                                failure.providerResponseId(), failureUsage(attempt)));
            }
            if (attempt.outcome() != Outcome.NO_USABLE_RESPONSE && attempt.outcome() != Outcome.KNOWN_FAILURE) {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    @Override
    public List<ModelAttemptStore.AttemptEvidence> physicalAttempts(ModelRequest request,
            ModelCallContext context) {
        String binding = physicalAttemptBinding(request, context);
        return validatePhysicalAttempts(binding, context, store.observeCall(context.runId().value(), context.turnId().value()));
    }

    /**
     * Validates already-read original facts without reading storage, authorizing access or binding a Run budget.
     * The storage participant remains responsible for those checks, including an empty observation.
     *
     * @param request exact request of the original logical model call
     * @param context original logical-call identity and run cost limit
     * @param observations already-read physical-attempt evidence in original attempt order
     * @return immutable observations after validating their identity, request, policy and cost-limit bindings
     */
    public List<ModelAttemptStore.AttemptEvidence> validatePhysicalAttempts(ModelRequest request,
            ModelCallContext context, List<ModelAttemptStore.AttemptEvidence> observations) {
        return validatePhysicalAttempts(physicalAttemptBinding(request, context), context, observations);
    }

    private String physicalAttemptBinding(ModelRequest request, ModelCallContext context) {
        Objects.requireNonNull(context, "context");
        if (context.singlePhysicalAttempt()) throw new IllegalArgumentException("Original logical-call context is required");
        return ModelRequestIdentity.digest(id(), executionScope(), policy.identity(), Objects.requireNonNull(request, "request"));
    }

    private List<ModelAttemptStore.AttemptEvidence> validatePhysicalAttempts(String binding,
            ModelCallContext context, List<ModelAttemptStore.AttemptEvidence> original) {
        var observations = List.copyOf(original);
        if (observations.size() > policy.maxAttempts()) throw new IllegalStateException("Attempt evidence exceeds original policy");
        int number = 1;
        for (var observation : observations) {
            var reservation = observation.attempt().reservation();
            Identity expected = new Identity(context.runId().value(), context.turnId().value(), number++);
            if (!reservation.identity().equals(expected) || !reservation.bindingDigest().equals(binding)
                    || !reservation.policy().equals(policy)
                    || reservation.runCostLimit().compareTo(context.runLimits().maxCost()) != 0) {
                throw new IllegalStateException("Original physical-attempt evidence binding conflict");
            }
        }
        return observations;
    }

    @Override
    public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
            Consumer<ModelStreamEvent> eventSink) {
        if (context.singlePhysicalAttempt()) {
            throw new IllegalStateException("Nested attempt accounting is unsupported");
        }
        try {
            Optional<AcceptedOutcome> accepted = acceptedOutcome(request, context);
            if (accepted.isPresent()) {
                var outcome = accepted.orElseThrow();
                return outcome.failureCode().isPresent()
                        ? CompletableFuture.failedFuture(
                                new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE,
                                        outcome.failureCode().orElseThrow(), outcome.failureCode().orElseThrow(), null,
                                        outcome.providerResponseId(), Optional.empty(), outcome.usage()))
                        : CompletableFuture.completedFuture(outcome.response().orElseThrow());
            }
        } catch (RuntimeException conflict) {
            return CompletableFuture.failedFuture(conflict);
        }
        CompletableFuture<ModelResponse> result = new CompletableFuture<>();
        String binding = ModelRequestIdentity.digest(id(), executionScope(), policy.identity(), request);
        ModelAttemptCost estimate = Objects.requireNonNull(cost.apply(request), "Provider cost contract");
        if (policy.costMode() == ModelAttemptPolicy.CostMode.STRICT && !estimate.trustedUpperBound()) {
            result.completeExceptionally(failure(false, "MODEL_COST_BOUND_UNAVAILABLE"));
            return result;
        }
        start(request, context, eventSink, binding, estimate, 1, result);
        // A caller can complete or time out its observation without changing the original attempt.
        return result.copy();
    }

    private void start(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink, String binding,
            ModelAttemptCost estimate, int number, CompletableFuture<ModelResponse> result) {
        if (result.isDone()) {
            return;
        }
        try {
            if (number > policy.maxAttempts()) {
                throw failure(false, "MODEL_RESPONSE_WINDOW_EXHAUSTED");
            }
            if (context.cancellationToken().isCancellationRequested() || !clock.instant().isBefore(context.deadline())) {
                throw failure(false, "MODEL_ATTEMPT_CANCELLED");
            }
            Identity id = new Identity(context.runId().value(), context.turnId().value(), number);
            Optional<Attempt> existing = store.find(id);
            Instant deadline = existing
                .map(a -> a.reservation().responseDeadline())
                .orElseGet(() -> minimum(clock.instant().plus(policy.responseWindow()), context.deadline()));
            Reservation reservation =
                    new Reservation(id, binding, policy, estimate, context.runLimits().maxCost(), deadline);
            if (!store.reserve(reservation)) {
                Attempt prior = store.find(id).orElseThrow();
                if (prior.outcome() == Outcome.OPEN && policy.generationOnly() && !clock.instant().isBefore(deadline)) {
                    prior = store.closeWindow(id);
                }
                adoptDecision(request, context, sink, binding, estimate, number, result, prior);
                return;
            }
            Consumer<ModelStreamEvent> attemptSink = sink;
            try {
                if (sink instanceof ModelAttemptProgress progress) {
                    attemptSink = Objects.requireNonNull(progress.forAttempt(number));
                }
                attemptSink.accept(
                        new ModelStreamEvent.ProviderEvent("model.attempt-reserved",
                                Map.of("attempt", Integer.toString(number), "binding", binding, "costMode",
                                        policy.costMode().name())));
            } catch (RuntimeException ignoredObservationFailure) {
                // A failed boundary must never route a retry into the previous preview.
                if (sink instanceof ModelAttemptProgress) attemptSink = ignored -> {};
            }
            // Reservation and observation can both block. Recheck before entering the Provider.
            Optional<Attempt> stopped = stopBeforeDispatch(context, result, id, deadline);
            if (stopped.isEmpty() && policy.generationOnly()) {
                // Only the Store clock can retire this response window. A resumed
                // worker's clock may lag the Store, or recovery may already have
                // closed it. Do not knowingly dispatch a retired reservation.
                Attempt original = store.closeWindow(id);
                if (original.outcome() != Outcome.OPEN) {
                    if (original.outcome() == Outcome.NO_USABLE_RESPONSE) {
                        // The original reservation owner has not entered the Provider.
                        store.recordUsage(id, "response", ModelUsage.zero());
                    }
                    stopped = Optional.of(original);
                } else {
                    // The Store transaction itself may consume the remaining time
                    // or overlap cancellation. Its result is not a dispatch lease.
                    stopped = stopBeforeDispatch(context, result, id, deadline);
                }
            }
            if (stopped.isPresent()) {
                adoptDecision(request, context, sink, binding, estimate, number, result, stopped.orElseThrow());
                return;
            }
            if (policy.generationOnly()) {
                scheduleWindow(request, context, sink, binding, estimate, number, result, id, deadline);
            }
            ModelCallContext physical = context.physicalAttempt(number, deadline);
            physical.occurrence().beginAttempt();
            AttemptStreamEvents events = new AttemptStreamEvents(result::isDone, () ->
                    store.find(id).orElseThrow().outcome() == Outcome.OPEN, attemptSink);
            CompletionStage<ModelResponse> call;
            try {
                call = Objects.requireNonNull(delegate.generate(request, physical, events),
                        "Provider returned no completion stage");
            } catch (RuntimeException failure) {
                failed(request, context, sink, binding, estimate, number, result, id, failure, events);
                return;
            }
            call.whenComplete((value, failure) -> {
                try {
                    if (failure != null) {
                        failed(request, context, sink, binding, estimate, number, result, id, failure, events);
                        return;
                    }
                    ModelResponse original = Objects.requireNonNull(value, "Provider response");
                    Attempt accepted = events.settle(() -> store.respond(id, original),
                            retained -> retained.response().filter(original::equals).isPresent());
                    if (accepted.outcome() == Outcome.KNOWN_RESPONSE) {
                        result.complete(response(accepted));
                    }
                } catch (RuntimeException | Error unavailable) {
                    result.completeExceptionally(unavailable);
                }
            });
        } catch (RuntimeException rejected) {
            result.completeExceptionally(rejected);
        }
    }

    private Optional<Attempt> stopBeforeDispatch(ModelCallContext context, CompletableFuture<ModelResponse> result,
            Identity id, Instant deadline) {
        Instant now = clock.instant();
        if (result.isDone() || context.cancellationToken().isCancellationRequested() || !now.isBefore(context.deadline())
                || !policy.generationOnly() && !now.isBefore(deadline)) {
            return Optional.of(store.cancelBeforeDispatch(id));
        }
        if (!now.isBefore(deadline)) {
            // Only this reservation owner can prove zero usage before Provider entry.
            // An already committed window decision still retains its original budget.
            store.recordUsage(id, "response", ModelUsage.zero());
            return Optional.of(store.closeWindow(id));
        }
        return Optional.empty();
    }

    /** The first preview is immediate; later fragments share one original-attempt check per bounded batch. */
    static final class AttemptStreamEvents implements Consumer<ModelStreamEvent> {
        private static final int MAX_EVENTS = 32;
        private static final Executor TIMER = CompletableFuture.delayedExecutor(25, TimeUnit.MILLISECONDS);
        private final BooleanSupplier resultDone;
        private final BooleanSupplier open;
        private final Consumer<ModelStreamEvent> sink;
        private final Executor timer;
        private final ArrayDeque<ModelStreamEvent> pending = new ArrayDeque<>();
        private boolean first = true;
        private boolean scheduled;
        private boolean finished;
        private volatile boolean terminalObserved;

        AttemptStreamEvents(BooleanSupplier resultDone, BooleanSupplier open, Consumer<ModelStreamEvent> sink) {
            this(resultDone, open, sink, TIMER);
        }

        AttemptStreamEvents(BooleanSupplier resultDone, BooleanSupplier open, Consumer<ModelStreamEvent> sink,
                Executor timer) {
            this.resultDone = resultDone;
            this.open = open;
            this.sink = sink;
            this.timer = timer;
        }

        @Override
        public synchronized void accept(ModelStreamEvent event) {
            if (finished || terminalObserved || resultDone.getAsBoolean()) return;
            pending.addLast(event);
            if (first || pending.size() == MAX_EVENTS) {
                first = false;
                flush(open);
            } else if (!scheduled) {
                scheduled = true;
                timer.execute(this::flushScheduled);
            }
        }

        private synchronized void flushScheduled() {
            scheduled = false;
            if (!terminalObserved) flush(open);
        }

        void finish() {
            terminalObserved = true;
            finish(open);
        }

        private synchronized void finish(BooleanSupplier eligible) {
            finished = true;
            try {
                flush(eligible);
            } finally {
                pending.clear();
            }
        }

        Attempt settle(Supplier<Attempt> commit, Predicate<Attempt> eligible) {
            // Preview callbacks may block or perform arbitrary host I/O. Close new
            // preview admission and write the original fact without their monitor.
            // Only public preview delivery waits for any already admitted callback.
            terminalObserved = true;
            Attempt accepted;
            try {
                accepted = commit.get();
            } catch (RuntimeException | Error unavailable) {
                finish(() -> false);
                throw unavailable;
            }
            finish(() -> eligible.test(accepted));
            return accepted;
        }

        void retainUnknown(Runnable retainUsage) {
            terminalObserved = true;
            try {
                retainUsage.run();
            } catch (RuntimeException | Error unavailable) {
                finish(() -> false);
                throw unavailable;
            }
            finish();
        }

        private void flush(BooleanSupplier eligible) {
            if (pending.isEmpty()) return;
            List<ModelStreamEvent> batch = List.copyOf(pending);
            pending.clear();
            try {
                if (!resultDone.getAsBoolean() && eligible.getAsBoolean()) {
                    for (var event : batch) {
                        if (resultDone.getAsBoolean()) break;
                        sink.accept(event);
                    }
                }
            } catch (RuntimeException | Error unavailable) {
                // A broken preview cannot settle the logical result or authorize any more previews.
                finished = true;
                if (unavailable instanceof VirtualMachineError fatal) throw fatal;
                if (unavailable instanceof ThreadDeath fatal) throw fatal;
            }
        }
    }

    private void scheduleWindow(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink,
            String binding, ModelAttemptCost estimate, int number, CompletableFuture<ModelResponse> result, Identity id,
            Instant deadline) {
        long delay = Math.max(10, Duration.between(clock.instant(), deadline).toMillis() + 1);
        scheduleWhilePending(result, delay, () ->
                adoptDecision(request, context, sink, binding, estimate, number, result, store.closeWindow(id)));
    }

    private static void scheduleWhilePending(CompletableFuture<ModelResponse> result, long delay, Runnable action) {
        // A settled call must release its original request and Run context even when the
        // response window or a previously scheduled retry is still hours away.
        var timer = new CompletableFuture<Void>();
        CompletableFuture.anyOf(result, timer).whenComplete((value, failure) -> {
            timer.complete(null);
            if (!result.isDone()) {
                // Store access and provider dispatch must stay off the shared JDK timer thread.
                CompletableFuture.runAsync(() -> {
                    try {
                        if (!result.isDone()) action.run();
                    } catch (RuntimeException | Error unavailable) {
                        result.completeExceptionally(unavailable);
                    }
                });
            }
        });
        timer.completeOnTimeout(null, delay, TimeUnit.MILLISECONDS);
    }

    private void adoptDecision(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink,
            String binding, ModelAttemptCost estimate, int number, CompletableFuture<ModelResponse> result, Attempt attempt) {
        switch (attempt.outcome()) {
            case KNOWN_RESPONSE -> result.complete(response(attempt));
            case KNOWN_FAILURE -> retryFailure(request, context, sink, binding, estimate, number, result, attempt);
            case NO_USABLE_RESPONSE -> start(request, context, sink, binding, estimate, number + 1, result);
            case UNKNOWN -> result.completeExceptionally(failure(true, "MODEL_ATTEMPT_ALREADY_DISPATCHED"));
            case OPEN -> {
                if (policy.generationOnly()) {
                    var reservation = attempt.reservation();
                    scheduleWindow(request, context, sink, binding, estimate, number, result,
                            reservation.identity(), reservation.responseDeadline());
                } else {
                    result.completeExceptionally(failure(true, "MODEL_ATTEMPT_ALREADY_DISPATCHED"));
                }
            }
        }
    }

    private void failed(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink, String binding,
            ModelAttemptCost estimate, int number, CompletableFuture<ModelResponse> result, Identity id,
            Throwable problem, AttemptStreamEvents events) {
        Throwable failure = problem;
        while (failure instanceof CompletionException && failure.getCause() != null) {
            failure = failure.getCause();
        }
        ModelExecutionException model = failure instanceof ModelExecutionException reported ? reported : null;
        boolean known = model != null && model.kind() == ModelFailureKind.KNOWN_FAILURE;
        if (!known && policy.generationOnly()) {
            events.retainUnknown(() -> {
                if (model != null
                        && (model.providerResponseId().isPresent() || !model.usage().equals(ModelUsage.unreported()))) {
                    store.recordUsage(id, model.providerResponseId().orElse("response"), model.usage());
                }
            });
            // Unknown transport completion is not proof of non-execution or zero cost.
            // The separately scheduled durable acceptance window decides whether retry is legal.
            return;
        }
        Attempt settled = events.settle(() -> store.fail(id,
                known ? Optional.of(model.errorCode()) : Optional.empty(),
                known ? model.retryAfter().orElse(Duration.ZERO) : Duration.ZERO,
                model == null ? Optional.empty() : model.providerResponseId(),
                model == null ? ModelUsage.unreported() : model.usage()),
                retained -> retained.outcome() == Outcome.KNOWN_FAILURE || retained.outcome() == Outcome.UNKNOWN);
        if (settled.outcome() == Outcome.KNOWN_RESPONSE) {
            result.complete(response(settled));
            return;
        }
        if (settled.outcome() == Outcome.NO_USABLE_RESPONSE) {
            return;
        }
        if (settled.outcome() == Outcome.KNOWN_FAILURE) {
            retryFailure(request, context, sink, binding, estimate, number, result, settled);
        } else {
            result.completeExceptionally(failure);
        }
    }

    private void retryFailure(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink,
            String binding, ModelAttemptCost estimate, int number, CompletableFuture<ModelResponse> result,
            Attempt settled) {
        var decision = settled.failure().orElseThrow();
        if (!canRetryBefore(settled, context.deadline())) {
            String code = settled.accountedFailureCode();
            result.completeExceptionally(
                    new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, code,
                            code, null, decision.providerResponseId(), Optional.empty(),
                            failureUsage(settled)));
            return;
        }
        long wait =
                Math.max(0, Duration.between(clock.instant(), decision.retryNotBefore().orElseThrow()).toMillis() + 1);
        if (wait == 0) {
            start(request, context, sink, binding, estimate, number + 1, result);
        } else {
            scheduleWhilePending(result, wait, () -> start(request, context, sink, binding, estimate, number + 1, result));
        }
    }

    private ModelUsage failureUsage(Attempt accepted) {
        ModelUsage usage = accepted.failure().orElseThrow().usage();
        for (int n = 1; n < accepted.reservation().identity().number(); n++) {
            Identity id = accepted.reservation().identity();
            Attempt previous = store.find(new Identity(id.runId(), id.callId(), n)).orElseThrow();
            usage = usage.plus(previous
                .failure()
                .map(ModelAttemptStore.FailureDecision::usage)
                .orElseGet(ModelUsage::unreported));
        }
        return usage;
    }

    private static boolean canRetryBefore(Attempt attempt, Instant deadline) {
        var failure = attempt.failure().orElseThrow();
        if (attempt.reservation().exceedsStrictCostBound(failure.usage())) {
            return false;
        }
        return failure.retryNotBefore()
            .filter(time -> time.isBefore(deadline))
            .isPresent();
    }

    private ModelResponse response(Attempt accepted) {
        ModelResponse response = accepted.response().orElseThrow();
        boolean unknown = false;
        ModelUsage earlierUsage = ModelUsage.zero();
        for (int n = 1; n < accepted.reservation().identity().number(); n++) {
            Identity id = accepted.reservation().identity();
            Attempt previous = store.find(new Identity(id.runId(), id.callId(), n)).orElseThrow();
            ModelUsage observed =
                    previous
                .failure()
                .map(ModelAttemptStore.FailureDecision::usage)
                .orElseGet(ModelUsage::unreported);
            earlierUsage = earlierUsage.plus(observed);
            unknown |= !observed.costReported();
        }
        ModelUsage usage = response.usage().plus(earlierUsage);
        if (accepted.reservation().exceedsStrictCostBound(response.usage())) {
            throw new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "MODEL_COST_BOUND_VIOLATED",
                    "MODEL_COST_BOUND_VIOLATED", null, response.providerResponseId(), Optional.empty(), usage);
        }
        var metadata = new LinkedHashMap<>(response.metadata());
        metadata.put("accounting.attempt", Integer.toString(accepted.reservation().identity().number()));
        metadata.put("accounting.costMode", policy.costMode().name());
        metadata.put("accounting.reservedCost", accepted.reservation().cost().amount().toPlainString());
        metadata.put("accounting.overEstimate",
                Boolean.toString(
                        response.usage().costReported() && response
                            .usage()
                            .cost()
                            .compareTo(accepted.reservation().cost().amount()) > 0));
        metadata.put("accounting.unknownCost", Boolean.toString(unknown || !response.usage().costReported()));
        var original = response.message();
        var messageMetadata = new LinkedHashMap<>(original.metadata());
        messageMetadata.put("runtime.accounting.callId", accepted.reservation().identity().callId());
        messageMetadata.put("runtime.accounting.acceptedAttempt",
                Integer.toString(accepted.reservation().identity().number()));
        messageMetadata.put("runtime.accounting.unknownCost",
                Boolean.toString(unknown || !response.usage().costReported()));
        messageMetadata.put("runtime.accounting.policy", policy.identity());
        var message = AgentMessage
            .builder(original.id(), original.role())
            .content(original.content())
            .toolCalls(original.toolCalls())
            .metadata(messageMetadata);
        original.inResponseTo().ifPresent(message::inResponseTo);
        original.providerContinuation().ifPresent(message::providerContinuation);
        original.toolResultPayload().ifPresent(message::toolResultPayload);
        original.toolResult().ifPresent(message::toolResult);
        try {
            return new ModelResponse(message.build(), response.providerResponseId(), response.status(),
                    response.finishReason(), usage, metadata);
        } catch (IllegalArgumentException boundedEvidence) {
            throw failure(false, "MODEL_ACCOUNTING_EVIDENCE_LIMIT");
        }
    }

    private static Instant minimum(Instant left, Instant right) {
        return left.isBefore(right) ? left : right;
    }

    private static ModelExecutionException failure(boolean unknown, String code) {
        return new ModelExecutionException(unknown ? ModelFailureKind.UNKNOWN : ModelFailureKind.KNOWN_FAILURE, code,
                code, null, Optional.empty());
    }
}
