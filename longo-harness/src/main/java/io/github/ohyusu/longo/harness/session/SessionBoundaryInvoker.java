package io.github.ohyusu.longo.harness.session;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Isolates the synchronous prefix of a SessionStore boundary.
 */
final class SessionBoundaryInvoker {
    private final Executor executor;

    SessionBoundaryInvoker(Executor executor) {
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    <T> Invocation<T> invoke(Supplier<? extends CompletionStage<T>> operation) {
        Invocation<T> invocation = new Invocation<>(operation);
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

        private Invocation(Supplier<? extends CompletionStage<T>> operation) {
            Objects.requireNonNull(operation, "operation");
            this.task = new FutureTask<>(() -> {
                // This is the dispatch permission, not an observation of thread progress.
                if (!admission.compareAndSet(Admission.NEW, Admission.STARTED)) {
                    return null;
                }
                CompletionStage<T> stage;
                try {
                    stage = Objects.requireNonNull(operation.get(), "SessionStore returned no completion stage");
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
                        result.complete(value);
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
                admission.compareAndSet(Admission.NEW, Admission.CANCELLED);
                task.cancel(true);
                CompletableFuture<T> future = delegated.get();
                if (future != null) {
                    future.cancel(true);
                }
            });
        }

        CompletionStage<T> stage() {
            return result;
        }

        boolean possiblyStarted() {
            return admission.get() == Admission.STARTED;
        }

        void cancel() {
            result.cancel(true);
        }
    }
}
