package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/**
 * Deadline-aware bridge used only by an Agent loop worker thread.
 */
final class BoundaryAwaiter {
    private BoundaryAwaiter() {
    }

    static <T> T await(CompletionStage<T> stage, Instant deadline, Clock clock) throws TimeoutException {
        return await(stage, deadline, clock, null);
    }

    static <T> T await(CompletionStage<T> stage, Instant deadline, Clock clock, CompletionStage<?> cancellationSignal)
            throws TimeoutException {
        CompletableFuture<T> boundary = Objects.requireNonNull(stage, "stage").toCompletableFuture();
        return await(boundary, deadline, clock, cancellationSignal, () -> boundary.cancel(true));
    }

    static <T> T await(BoundaryInvoker.Invocation<T> invocation, Instant deadline, Clock clock,
            CompletionStage<?> cancellationSignal) throws TimeoutException {
        Objects.requireNonNull(invocation, "invocation");
        try {
            return await(invocation.stage().toCompletableFuture(), deadline, clock, cancellationSignal,
                    invocation::cancel);
        } catch (RuntimeException | Error | TimeoutException failure) {
            // Close actual dispatch admission even if another thread cancelled the result
            // but has not yet run its completion callback. Classification follows this call.
            invocation.cancel();
            throw failure;
        }
    }

    private static <T> T await(CompletableFuture<T> boundary, Instant deadline, Clock clock,
            CompletionStage<?> cancellationSignal, BooleanSupplier stop) throws TimeoutException {
        Objects.requireNonNull(deadline, "deadline");
        Objects.requireNonNull(clock, "clock");
        // Completion is already an authoritative fact; a later clock observation cannot rewrite it.
        if (boundary.isDone()) {
            return completed(boundary);
        }
        Duration remaining = Duration.between(clock.instant(), deadline);
        if (remaining.isZero() || remaining.isNegative()) {
            if (!stop.getAsBoolean() && boundary.isDone()) {
                return completed(boundary);
            }
            throw new TimeoutException("Run deadline elapsed");
        }
        long waitNanos;
        try {
            waitNanos = Math.max(1L, remaining.toNanos());
        } catch (ArithmeticException tooLarge) {
            waitNanos = Long.MAX_VALUE;
        }
        CompletableFuture<?> cancellation = cancellationSignal == null ? null : cancellationSignal.toCompletableFuture();
        if (cancellation != null && cancellation.isDone() && !boundary.isDone()) {
            if (!stop.getAsBoolean() && boundary.isDone()) {
                return completed(boundary);
            }
            throw new AgentCancellationException("Agent run was cancelled");
        }
        CompletableFuture<?> awaited = cancellation == null ? boundary : CompletableFuture.anyOf(boundary, cancellation);
        try {
            awaited.get(waitNanos, TimeUnit.NANOSECONDS);
            if (!boundary.isDone()) {
                if (!stop.getAsBoolean() && boundary.isDone()) {
                    return completed(boundary);
                }
                throw new AgentCancellationException("Agent run was cancelled");
            }
            return completed(boundary);
        } catch (TimeoutException timeout) {
            if (!stop.getAsBoolean() && boundary.isDone()) {
                return completed(boundary);
            }
            throw timeout;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            if (!stop.getAsBoolean() && boundary.isDone()) {
                return completed(boundary);
            }
            if (cancellation != null && cancellation.isDone()) {
                throw new AgentCancellationException("Agent run was cancelled");
            }
            throw new RunStop(RunTermination.INTERNAL_FAILURE, "runtime.boundary-interrupted",
                    "Host interrupted an active runtime boundary without an accepted cancellation");
        } catch (ExecutionException failed) {
            throw propagate(failed.getCause());
        }
    }

    private static <T> T completed(CompletableFuture<T> boundary) {
        try {
            return boundary.join();
        } catch (CompletionException failed) {
            throw propagate(failed.getCause());
        }
    }

    private static RuntimeException propagate(Throwable cause) {
        if (cause instanceof RuntimeException runtime) {
            return runtime;
        }
        if (cause instanceof Error error) {
            throw error;
        }
        return new CompletionException(cause);
    }
}
