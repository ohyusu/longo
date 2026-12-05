package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BoundaryAwaiterTest {
    private static final Instant NOW = Instant.parse("2026-08-03T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void returnsACompletedBoundaryWithoutACancellationSignal() throws Exception {
        assertThat(BoundaryAwaiter.await(CompletableFuture.completedFuture("done"), Instant.MAX, CLOCK)).isEqualTo(
                "done");
    }

    @Test
    void rejectsAnElapsedDeadlineBeforeWaiting() {
        CompletableFuture<String> boundary = new CompletableFuture<>();

        assertThatThrownBy(() -> BoundaryAwaiter.await(boundary, NOW, CLOCK))
            .isInstanceOf(TimeoutException.class)
            .hasMessage("Run deadline elapsed");
        assertThat(boundary).isCancelled();
    }

    @Test
    void completedResultAndOriginalFailureSurviveAnElapsedDeadline() throws Exception {
        assertThat(BoundaryAwaiter.await(CompletableFuture.completedFuture("done"), NOW, CLOCK)).isEqualTo("done");
        IllegalStateException failure = new IllegalStateException("original");
        assertThatThrownBy(() -> BoundaryAwaiter.await(CompletableFuture.failedFuture(failure), NOW, CLOCK)).isSameAs(
                failure);
        assertThat(BoundaryAwaiter.await(CompletableFuture.completedFuture("done"), NOW, CLOCK,
                CompletableFuture.completedFuture(null)))
            .isEqualTo("done");
    }

    @Test
    void completionWinningTheStopRaceIsNotRewrittenAsTimeout() throws Exception {
        CompletableFuture<String> boundary = new CompletableFuture<>() {
            @Override
            public boolean cancel(boolean interrupt) {
                complete("completed-before-stop");
                return super.cancel(interrupt);
            }
        };
        assertThat(BoundaryAwaiter.await(boundary, NOW, CLOCK)).isEqualTo("completed-before-stop");
        assertThat(boundary).isNotCancelled();
    }

    @Test
    void timeoutCancelsTheOutstandingBoundary() {
        CompletableFuture<String> boundary = new CompletableFuture<>();

        assertThatThrownBy(() -> BoundaryAwaiter.await(boundary, NOW.plusMillis(1), CLOCK))
            .isInstanceOf(TimeoutException.class);
        assertThat(boundary).isCancelled();
    }

    @Test
    void anAlreadyCompletedCancellationWinsAndCancelsTheBoundary() {
        CompletableFuture<String> boundary = new CompletableFuture<>();

        assertThatThrownBy(() -> BoundaryAwaiter.await(boundary, NOW.plusSeconds(5), CLOCK,
                CompletableFuture.completedFuture(null)))
            .isInstanceOf(AgentCancellationException.class)
            .hasMessage("Agent run was cancelled");
        assertThat(boundary).isCancelled();
    }

    @Test
    void cancellationWakesAnActiveWaitAndCancelsTheBoundary() throws Exception {
        CompletableFuture<String> boundary = new CompletableFuture<>();
        CompletableFuture<Void> cancellation = new CompletableFuture<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread waiter = new Thread(() -> {
            try {
                BoundaryAwaiter.await(boundary, NOW.plusSeconds(5), CLOCK, cancellation);
            } catch (Throwable thrown) {
                failure.set(thrown);
            }
        });

        waiter.start();
        awaitWaiting(waiter);
        cancellation.complete(null);
        waiter.join(2_000);

        assertThat(waiter.isAlive()).isFalse();
        assertThat(failure.get()).isInstanceOf(AgentCancellationException.class).hasMessage("Agent run was cancelled");
        assertThat(boundary).isCancelled();
    }

    @Test
    void preservesRuntimeAndErrorFailuresFromTheBoundary() {
        IllegalStateException runtime = new IllegalStateException("runtime");
        AssertionError error = new AssertionError("error");

        assertThatThrownBy(() -> BoundaryAwaiter.await(CompletableFuture.failedFuture(runtime), NOW.plusSeconds(1),
                CLOCK))
            .isSameAs(runtime);
        assertThatThrownBy(() -> BoundaryAwaiter.await(CompletableFuture.failedFuture(error), NOW.plusSeconds(1), CLOCK))
            .isSameAs(error);
    }

    @Test
    void wrapsCheckedBoundaryFailures() {
        Exception checked = new Exception("checked");

        assertThatThrownBy(() -> BoundaryAwaiter.await(CompletableFuture.failedFuture(checked), NOW.plusSeconds(1),
                CLOCK))
            .isInstanceOf(CompletionException.class)
            .hasCause(checked);
    }

    @Test
    void interruptionCancelsTheBoundaryAndRestoresInterruptStatus() throws Exception {
        CompletableFuture<String> boundary = new CompletableFuture<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicBoolean interrupted = new AtomicBoolean();
        Thread waiter = new Thread(() -> {
            try {
                BoundaryAwaiter.await(boundary, NOW.plusSeconds(5), CLOCK);
            } catch (Throwable thrown) {
                failure.set(thrown);
                interrupted.set(Thread.currentThread().isInterrupted());
            }
        });

        waiter.start();
        awaitWaiting(waiter);
        waiter.interrupt();
        waiter.join(2_000);

        assertThat(waiter.isAlive()).isFalse();
        assertThat(failure.get()).isInstanceOfSatisfying(RunStop.class, stopped -> {
            assertThat(stopped.termination()).isEqualTo(
                    RunTermination.INTERNAL_FAILURE);
            assertThat(stopped.reasonCode()).isEqualTo("runtime.boundary-interrupted");
        });
        assertThat(interrupted).isTrue();
        assertThat(boundary).isCancelled();
    }

    @Test
    void interruptionPreservesACompletionThatWinsTheStopRace() throws Exception {
        CompletableFuture<String> boundary = new CompletableFuture<>() {
            @Override
            public boolean cancel(boolean interrupt) {
                complete("completed-before-stop");
                return super.cancel(interrupt);
            }
        };
        Thread.currentThread().interrupt();
        try {
            assertThat(BoundaryAwaiter.await(boundary, NOW.plusSeconds(5), CLOCK)).isEqualTo("completed-before-stop");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(boundary).isNotCancelled();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void interruptionPreservesAnOriginalFailureThatWinsTheStopRace() {
        IllegalStateException original = new IllegalStateException("terminal failure");
        CompletableFuture<String> boundary = new CompletableFuture<>() {
            @Override
            public boolean cancel(boolean interrupt) {
                completeExceptionally(original);
                return super.cancel(interrupt);
            }
        };
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> BoundaryAwaiter.await(boundary, NOW.plusSeconds(5), CLOCK)).isSameAs(original);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(boundary).isNotCancelled();
        } finally {
            Thread.interrupted();
        }
    }

    private static void awaitWaiting(Thread thread) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        while (thread.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(thread.getState()).isEqualTo(Thread.State.TIMED_WAITING);
    }
}
