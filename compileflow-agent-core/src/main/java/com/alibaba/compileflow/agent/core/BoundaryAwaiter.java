package com.alibaba.compileflow.agent.core;

import com.alibaba.compileflow.agent.api.runtime.AgentCancellationException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Deadline-aware bridge used only by the local runner's worker thread. */
final class BoundaryAwaiter {

    private BoundaryAwaiter() {
    }

    static <T> T await(
            CompletionStage<T> stage,
            Instant deadline,
            Clock clock) throws TimeoutException {
        return await(stage, deadline, clock, null);
    }

    static <T> T await(
            CompletionStage<T> stage,
            Instant deadline,
            Clock clock,
            CompletionStage<?> cancellationSignal) throws TimeoutException {
        Objects.requireNonNull(stage, "stage");
        Objects.requireNonNull(deadline, "deadline");
        Objects.requireNonNull(clock, "clock");
        Duration remaining = Duration.between(clock.instant(), deadline);
        if (remaining.isZero() || remaining.isNegative()) {
            throw new TimeoutException("Run deadline elapsed");
        }
        long waitNanos;
        try {
            waitNanos = Math.max(1L, remaining.toNanos());
        } catch (ArithmeticException tooLarge) {
            waitNanos = Long.MAX_VALUE;
        }
        CompletableFuture<T> boundary = stage.toCompletableFuture();
        CompletableFuture<?> cancellation = cancellationSignal == null
                ? null
                : cancellationSignal.toCompletableFuture();
        if (cancellation != null && cancellation.isDone()
                && !boundary.isDone()) {
            boundary.cancel(true);
            throw new AgentCancellationException("Agent run was cancelled");
        }
        CompletableFuture<?> awaited = cancellation == null
                ? boundary
                : CompletableFuture.anyOf(boundary, cancellation);
        try {
            awaited.get(waitNanos, TimeUnit.NANOSECONDS);
            if (!boundary.isDone()) {
                boundary.cancel(true);
                throw new AgentCancellationException("Agent run was cancelled");
            }
            return boundary.join();
        } catch (TimeoutException timeout) {
            boundary.cancel(true);
            throw timeout;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            boundary.cancel(true);
            if (cancellation != null && cancellation.isDone()) {
                throw new AgentCancellationException("Agent run was cancelled");
            }
            throw new CompletionException(interrupted);
        } catch (ExecutionException executionFailure) {
            Throwable cause = executionFailure.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new CompletionException(cause);
        } catch (CompletionException completionFailure) {
            Throwable cause = completionFailure.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw completionFailure;
        }
    }
}
