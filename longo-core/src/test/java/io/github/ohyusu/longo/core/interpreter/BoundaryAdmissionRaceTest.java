package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class BoundaryAdmissionRaceTest {
    private static final Instant NOW = Instant.parse("2026-10-25T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void completedBoundaryAllowsOneQueuedSuccessorWhileItsWorkerReturns() throws Exception {
        var executor = AgentLoopRunner.boundedExecutor(1, Thread::new);
        var completed = new CompletableFuture<String>();
        var release = new CountDownLatch(1);
        try {
            executor.execute(() -> {
                completed.complete("first");
                try {
                    release.await();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
            assertThat(completed.get(2, TimeUnit.SECONDS)).isEqualTo("first");
            var invoker = new BoundaryInvoker(executor);
            var next = invoker.invoke(() -> CompletableFuture.completedFuture("next"));
            assertThat(next.possiblyStarted()).isFalse();
            assertThatThrownBy(() -> invoker.invoke(() -> CompletableFuture.completedFuture("excess")))
                .isInstanceOf(RejectedExecutionException.class);
            release.countDown();
            assertThat(next.stage().toCompletableFuture().get(2, TimeUnit.SECONDS)).isEqualTo("next");
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void elapsedAwaitRevokesARealAcceptedTaskBeforeItsBeforeExecuteGateOpens() throws Exception {
        GatedExecutor executor = new GatedExecutor();
        AtomicInteger entries = new AtomicInteger();
        try {
            var invocation = new BoundaryInvoker(executor).invoke(() -> {
                entries.incrementAndGet();
                return CompletableFuture.completedFuture("late");
            });
            assertThat(executor.entered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> BoundaryAwaiter.await(invocation, NOW, CLOCK, null)).isInstanceOf(
                    TimeoutException.class);
            assertThat(invocation.possiblyStarted()).isFalse();
            executor.release.countDown();
            assertThat(executor.finished.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(entries).hasValue(0);
        } finally {
            executor.release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void timedWaitAndExplicitCancellationAlsoCloseAdmissionBeforeTheTaskRuns() throws Exception {
        for (boolean cancel : new boolean[] {false, true}) {
            GatedExecutor executor = new GatedExecutor();
            AtomicInteger entries = new AtomicInteger();
            try {
                var invocation = new BoundaryInvoker(executor).invoke(() -> {
                    entries.incrementAndGet();
                    return CompletableFuture.completedFuture("late");
                });
                assertThat(executor.entered.await(2, TimeUnit.SECONDS)).isTrue();
                CompletableFuture<Void> signal = cancel ? CompletableFuture.completedFuture(null) : null;
                assertThatThrownBy(() -> BoundaryAwaiter.await(invocation, NOW.plusMillis(10), CLOCK, signal))
                    .isInstanceOf(cancel ? AgentCancellationException.class : TimeoutException.class);
                executor.release.countDown();
                assertThat(executor.finished.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(invocation.possiblyStarted()).isFalse();
                assertThat(entries).hasValue(0);
            } finally {
                executor.release.countDown();
                executor.shutdownNow();
            }
        }
    }

    @Test
    void alreadyCancelledResultWithABlockedCallbackStillHasItsOwnedAdmissionClosed() throws Exception {
        GatedExecutor executor = new GatedExecutor();
        AtomicInteger entries = new AtomicInteger();
        CountDownLatch callbackEntered = new CountDownLatch(1), callbackRelease = new CountDownLatch(1);
        Thread canceller = null;
        try {
            var invocation = new BoundaryInvoker(executor).invoke(() -> {
                entries.incrementAndGet();
                return CompletableFuture.completedFuture("late");
            });
            assertThat(executor.entered.await(2, TimeUnit.SECONDS)).isTrue();
            // CompletableFuture invokes this newer dependent before the invocation's cancellation dependent.
            invocation.stage().whenComplete((value, failure) -> {
                callbackEntered.countDown();
                uninterruptibly(callbackRelease);
            });
            canceller = new Thread(() -> invocation.stage().toCompletableFuture().cancel(true));
            canceller.start();
            assertThat(callbackEntered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> BoundaryAwaiter.await(invocation, NOW, CLOCK, null)).isInstanceOf(
                    CancellationException.class);
            assertThat(invocation.possiblyStarted()).isFalse();
            executor.release.countDown();
            assertThat(executor.finished.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(entries).hasValue(0);
        } finally {
            callbackRelease.countDown();
            executor.release.countDown();
            executor.shutdownNow();
            if (canceller != null) {
                canceller.join(2_000);
            }
        }
    }

    @Test
    void startedAdmissionRemainsPossibleAfterTimeoutOrCancellation() throws Exception {
        for (boolean cancel : new boolean[] {false, true}) {
            ThreadPoolExecutor executor = new ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS, new SynchronousQueue<>());
            CountDownLatch entered = new CountDownLatch(1);
            AtomicInteger entries = new AtomicInteger();
            CompletableFuture<String> pending = new CompletableFuture<>();
            CountDownLatch cancelled = new CountDownLatch(1);
            pending.whenComplete((value, failure) -> {
                if (pending.isCancelled()) {
                    cancelled.countDown();
                }
            });
            try {
                var invocation = new BoundaryInvoker(executor).invoke(() -> {
                    entries.incrementAndGet();
                    entered.countDown();
                    return pending;
                });
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> BoundaryAwaiter.await(invocation, cancel ? NOW.plusSeconds(1) : NOW, CLOCK,
                        cancel ? CompletableFuture.completedFuture(null) : null))
                    .isInstanceOf(cancel ? AgentCancellationException.class : TimeoutException.class);
                assertThat(invocation.possiblyStarted()).isTrue();
                assertThat(entries).hasValue(1);
                assertThat(cancelled.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(pending).isCancelled();
            } finally {
                executor.shutdownNow();
            }
        }
    }

    private static final class GatedExecutor extends ThreadPoolExecutor {
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1), finished =
                new CountDownLatch(1);

        GatedExecutor() {
            super(0, 1, 30, TimeUnit.SECONDS, new SynchronousQueue<>());
        }

        @Override
        protected void beforeExecute(Thread thread, Runnable task) {
            entered.countDown();
            uninterruptibly(release);
        }

        @Override
        protected void afterExecute(Runnable task, Throwable failure) {
            finished.countDown();
        }
    }

    static void uninterruptibly(CountDownLatch latch) {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    latch.await();
                    return;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
