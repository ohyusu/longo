package io.github.ohyusu.longo.core.interpreter;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Isolates the synchronous prefix of an asynchronous host boundary.
 */
final class BoundaryInvoker {
    private final Executor executor;

    BoundaryInvoker(Executor executor) {
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    <T> Invocation<T> invoke(Supplier<? extends CompletionStage<T>> operation) {
        return invoke(operation, () -> true);
    }

    <T> Invocation<T> invoke(Supplier<? extends CompletionStage<T>> operation, BooleanSupplier admitCompletion) {
        Objects.requireNonNull(operation, "operation");
        return invokeCancellable(ignored -> operation.get(), admitCompletion);
    }

    <T> Invocation<T> invokeCancellable(Function<BooleanSupplier, ? extends CompletionStage<T>> operation,
            BooleanSupplier admitCompletion) {
        Invocation<T> invocation = new Invocation<>(operation, admitCompletion);
        try {
            executor.execute(invocation.task);
        } catch (RuntimeException | Error dispatchFailure) {
            invocation.cancel();
            throw dispatchFailure;
        }
        return invocation;
    }

    static final class Invocation<T> {
        private enum Admission {
            NEW,
            STARTED,
            CANCELLED
        }

        private final AtomicReference<Admission> admission = new AtomicReference<>(Admission.NEW);
        private final AtomicReference<CompletableFuture<T>> delegated = new AtomicReference<>();
        private final CompletableFuture<T> result = new CompletableFuture<>();
        private final FutureTask<Void> task;

        private Invocation(Function<BooleanSupplier, ? extends CompletionStage<T>> operation,
                BooleanSupplier admitCompletion) {
            Objects.requireNonNull(operation, "operation");
            this.task = new FutureTask<>(() -> {
                // This is the dispatch permission, not an observation of thread progress.
                if (!admission.compareAndSet(Admission.NEW, Admission.STARTED)) {
                    return null;
                }
                CompletionStage<T> stage;
                try {
                    stage = Objects.requireNonNull(operation.apply(result::isCancelled),
                            "Boundary returned no completion stage");
                } catch (Throwable failure) {
                    result.completeExceptionally(failure);
                    return null;
                }
                CompletableFuture<T> future;
                try {
                    future = stage.toCompletableFuture();
                } catch (Throwable failure) {
                    result.completeExceptionally(failure);
                    return null;
                }
                delegated.set(future);
                if (result.isCancelled()) {
                    future.cancel(true);
                    return null;
                }
                future.whenComplete((value, failure) -> {
                    if (failure == null) {
                        // Check decision time here, not when a waiting worker gets scheduled again.
                        try {
                            if (admitCompletion.getAsBoolean()) {
                                result.complete(value);
                            } else {
                                result.completeExceptionally(new RunStop(
                                        io.github.ohyusu.longo.api.runtime.RunTermination.HOST_FAILURE,
                                        "finalization.timeout", "Finalization gate exceeded the run deadline"));
                            }
                        } catch (Throwable rejected) {
                            result.completeExceptionally(rejected);
                        }
                    } else {
                        result.completeExceptionally(failure);
                    }
                });
                return null;
            });
            result.whenComplete((ignored, failure) -> {
                if (!result.isCancelled()) {
                    return;
                }
                cancelOutstanding();
            });
        }

        CompletionStage<T> stage() {
            return result;
        }

        boolean cancel() {
            // Admission must close before any caller may report that this invocation never started.
            admission.compareAndSet(Admission.NEW, Admission.CANCELLED);
            boolean cancelled = result.cancel(true);
            if (cancelled) {
                // Explicit ownership also covers cancellation by another thread whose completion callback has not run.
                cancelOutstanding();
            }
            return cancelled;
        }

        private void cancelOutstanding() {
            admission.compareAndSet(Admission.NEW, Admission.CANCELLED);
            task.cancel(true);
            CompletableFuture<T> future = delegated.get();
            if (future != null) {
                future.cancel(true);
            }
        }

        boolean possiblyStarted() {
            return admission.get() == Admission.STARTED;
        }
    }
}
