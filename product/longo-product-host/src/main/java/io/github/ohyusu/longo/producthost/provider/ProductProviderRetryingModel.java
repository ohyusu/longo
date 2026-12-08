package io.github.ohyusu.longo.producthost.provider;

import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCallOccurrence;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import java.time.DateTimeException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Bounded Product Provider retry orchestration. It retries only adapter-proven
 * transient non-successes and publishes every backoff/attempt transition as
 * content-free Provider evidence.
 */
public final class ProductProviderRetryingModel implements AgentModel {
    public static final String EVENT_CODE = "product.provider-retry-v1";
    private final AgentModel delegate;
    private final ProductProviderRetryPolicy policy;
    private final ProductProviderTelemetry telemetry;
    private final DelayScheduler scheduler;
    private final Clock clock;

    public ProductProviderRetryingModel(AgentModel delegate, ProductProviderRetryPolicy policy,
            ProductProviderTelemetry telemetry) {
        this(delegate, policy, telemetry,
                (delay, task) -> CompletableFuture.runAsync(task,
                        CompletableFuture.delayedExecutor(delay.toMillis(), TimeUnit.MILLISECONDS)), Clock.systemUTC());
    }

    ProductProviderRetryingModel(AgentModel delegate, ProductProviderRetryPolicy policy,
            ProductProviderTelemetry telemetry, DelayScheduler scheduler) {
        this(delegate, policy, telemetry, scheduler, Clock.systemUTC());
    }

    ProductProviderRetryingModel(AgentModel delegate, ProductProviderRetryPolicy policy,
            ProductProviderTelemetry telemetry, DelayScheduler scheduler, Clock clock) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.telemetry = Objects.requireNonNull(telemetry, "telemetry");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.clock = Objects.requireNonNull(clock, "clock");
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
    public ModelCapabilities capabilities() {
        return delegate.capabilities();
    }

    @Override
    public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
            Consumer<ModelStreamEvent> eventSink) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(eventSink, "eventSink");
        if (context.singlePhysicalAttempt()) {
            // The accounting owner has already reserved this exact attempt.
            // Returning the raw failure lets it make an explicit, separately reserved retry.
            return delegate.generate(request, context, eventSink);
        }
        context.occurrence().reportNotDispatched();
        RetryResult result = new RetryResult(context.occurrence());
        attempt(request, context, eventSink, result, 1, "");
        return result;
    }

    private void attempt(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> eventSink,
            RetryResult result, int attempt, String retryFailureCode) {
        ModelCallOccurrence.Attempt occurrence;
        try {
            if (!mayDispatch(context, result)) {
                return;
            }
            if (attempt > 1) {
                emit(eventSink, retryFailureCode, "ATTEMPT", attempt - 1, attempt, policy.maxAttempts(), Duration.ZERO);
            }
            // Observation may block or request cancellation. It cannot authorize a later dispatch.
            if (!mayDispatch(context, result)) {
                return;
            }
            synchronized (result.terminal) {
                if (result.isSettled()) {
                    context.occurrence().finishBetweenAttempts();
                    return;
                }
                if (attempt > 1) {
                    telemetry.recordProviderRetryAttempt();
                }
                occurrence = context.occurrence().beginAttempt();
            }
        } catch (RuntimeException | Error beforeDispatch) {
            context.occurrence().finishBetweenAttempts();
            result.completeExceptionally(beforeDispatch);
            throw beforeDispatch;
        }
        CompletableFuture<ModelResponse> stage;
        try {
            stage = Objects
                .requireNonNull(delegate.generate(request, context, eventSink),
                        "Provider model returned no completion stage")
                .toCompletableFuture();
            result.attach(stage);
        } catch (RuntimeException | Error failure) {
            settleFailure(request, context, eventSink, result, attempt, occurrence, failure);
            return;
        }
        stage.whenComplete((response, failure) -> {
            result.detach(stage);
            if (failure == null) {
                context.occurrence().settleKnown(occurrence, false);
                result.complete(response);
                return;
            }
            settleFailure(request, context, eventSink, result, attempt, occurrence, failure);
        });
    }

    private void settleFailure(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> eventSink,
            RetryResult result, int failedAttempt, ModelCallOccurrence.Attempt occurrence, Throwable failure) {
        if (result.isSettled()) {
            return;
        }
        Throwable exact = unwrap(failure);
        if (!(exact instanceof ModelExecutionException modelFailure)) {
            context.occurrence().settleUnknown(occurrence);
            result.completeExceptionally(exact);
            return;
        }
        if (modelFailure.kind() != ModelFailureKind.KNOWN_FAILURE) {
            context.occurrence().settleUnknown(occurrence);
            result.completeExceptionally(exact);
            return;
        }
        try {
            if (context.cancellationToken().isCancellationRequested()) {
                context.occurrence().settleKnown(occurrence, false);
                result.completeExceptionally(exact);
                return;
            }
            Duration delay = policy.delayAfter(modelFailure, failedAttempt).orElse(null);
            int nextAttempt = failedAttempt + 1;
            if (delay == null || !fitsDeadline(context.deadline(), delay)) {
                context.occurrence().settleKnown(occurrence, false);
                result.completeExceptionally(exact);
                return;
            }
            synchronized (result.terminal) {
                // Cancellation and the between-attempts transition must agree on
                // whether another dispatch can still be planned.
                if (result.isSettled()) {
                    context.occurrence().settleKnown(occurrence, false);
                    return;
                }
                context.occurrence().settleKnown(occurrence, true);
            }
            telemetry.recordProviderRetry(modelFailure.errorCode(), failedAttempt, nextAttempt, policy.maxAttempts(), delay);
            emit(eventSink, modelFailure.errorCode(), "BACKOFF", failedAttempt, nextAttempt, policy.maxAttempts(), delay);
            result.schedule(scheduler, delay, () -> attempt(request, context, eventSink, result, nextAttempt,
                    modelFailure.errorCode()));
        } catch (RuntimeException | Error unavailable) {
            // The failed Provider attempt is known even if local retry bookkeeping fails.
            context.occurrence().settleKnown(occurrence, false);
            context.occurrence().finishBetweenAttempts();
            if (unavailable instanceof Error error) {
                result.completeExceptionally(error);
                throw error;
            }
            if (exact != unavailable) {
                exact.addSuppressed(unavailable);
            }
            result.completeExceptionally(exact);
        }
    }

    private boolean mayDispatch(ModelCallContext context, RetryResult result) {
        if (result.isSettled()) {
            context.occurrence().finishBetweenAttempts();
            return false;
        }
        if (context.cancellationToken().isCancellationRequested()) {
            context.occurrence().finishBetweenAttempts();
            result.completeExceptionally(new AgentCancellationException("Provider retry was cancelled"));
            return false;
        }
        if (!clock.instant().isBefore(context.deadline())) {
            context.occurrence().finishBetweenAttempts();
            result.completeExceptionally(new AgentCancellationException("Provider retry exceeded the Runtime deadline"));
            return false;
        }
        return true;
    }

    private boolean fitsDeadline(Instant deadline, Duration delay) {
        try {
            return clock.instant().plus(delay).isBefore(deadline);
        } catch (DateTimeException | ArithmeticException overflow) {
            return false;
        }
    }

    private static void emit(Consumer<ModelStreamEvent> eventSink, String failureCode, String phase, int failedAttempt,
            int nextAttempt, int maxAttempts, Duration delay) {
        try {
            eventSink.accept(
                    new ModelStreamEvent.ProviderEvent(EVENT_CODE,
                            Map.of("phase", phase, "failureCode", failureCode, "failedAttempt",
                                    Integer.toString(failedAttempt), "nextAttempt", Integer.toString(nextAttempt),
                                    "maxAttempts", Integer.toString(maxAttempts), "delayMillis",
                                    Long.toString(delay.toMillis()))));
        } catch (RuntimeException ignoredObservationFailure) {
            // Retry progress is observational and cannot change Provider causality.
        }
    }

    private static Throwable unwrap(Throwable failure) {
        Throwable current = Objects.requireNonNull(failure, "failure");
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    @FunctionalInterface
    interface DelayScheduler {
        void schedule(Duration delay, Runnable task);
    }

    /** Retains at most one dispatch action, independently of the scheduler lifetime. */
    private static final class PendingRetry implements Runnable {
        private final AtomicReference<Runnable> action;

        private PendingRetry(Runnable action) {
            this.action = new AtomicReference<>(action);
        }

        @Override
        public void run() {
            Runnable admitted = action.getAndSet(null);
            if (admitted != null) {
                admitted.run();
            }
        }

        private void discard() {
            action.set(null);
        }
    }

    /**
     * Owns cancellation of the current physical call, never of a different logical call.
     */
    private static final class RetryResult extends CompletableFuture<ModelResponse> {
        private final CompletableFuture<ModelResponse> terminal = new CompletableFuture<>();
        private final AtomicReference<CompletableFuture<ModelResponse>> active = new AtomicReference<>();
        private final ModelCallOccurrence occurrence;
        private volatile boolean interrupt;

        private RetryResult(ModelCallOccurrence occurrence) {
            this.occurrence = occurrence;
        }

        private void schedule(DelayScheduler scheduler, Duration delay, Runnable action) {
            // Schedulers may retain a delayed Runnable until its original deadline.
            // Only this detachable token may be retained after terminal settlement.
            var pending = new PendingRetry(action);
            terminal.whenComplete((ignored, failure) -> pending.discard());
            if (!isSettled()) {
                scheduler.schedule(delay, pending);
            }
        }

        private boolean isSettled() {
            return terminal.isDone();
        }

        @Override
        public boolean complete(ModelResponse response) {
            synchronized (terminal) {
                if (!terminal.complete(response)) {
                    return false;
                }
            }
            return super.complete(response);
        }

        @Override
        public boolean completeExceptionally(Throwable failure) {
            synchronized (terminal) {
                if (!terminal.completeExceptionally(failure)) {
                    return false;
                }
            }
            return super.completeExceptionally(failure);
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            synchronized (terminal) {
                if (terminal.isDone()) {
                    return isCancelled();
                }
                interrupt = mayInterruptIfRunning;
                if (!terminal.completeExceptionally(new CancellationException())) {
                    return isCancelled();
                }
                // A known failure in backoff needs no timer callback to retire it.
                // An in-flight attempt remains unconfirmed until authoritative evidence arrives.
                occurrence.finishBetweenAttempts();
            }
            try {
                cancelActive();
            } finally {
                // Consumer callbacks run only after cancellation has reached the active provider.
                super.cancel(mayInterruptIfRunning);
            }
            return true;
        }

        private void attach(CompletableFuture<ModelResponse> stage) {
            active.set(stage);
            // A delegate can return its stage after cancellation raced with dispatch.
            if (terminal.isCancelled()) {
                cancelActive();
            }
        }

        private void detach(CompletableFuture<ModelResponse> stage) {
            active.compareAndSet(stage, null);
        }

        private void cancelActive() {
            CompletableFuture<ModelResponse> stage = active.getAndSet(null);
            if (stage != null) {
                // This releases local I/O; it does not prove remote outcome or zero cost.
                stage.cancel(interrupt);
            }
        }
    }
}
