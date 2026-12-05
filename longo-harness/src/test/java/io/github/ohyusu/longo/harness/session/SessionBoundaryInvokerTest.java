package io.github.ohyusu.longo.harness.session;

import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SessionBoundaryInvokerTest {
    @Test
    void cancellationWinsAdmissionBeforeQueuedWorkAndPreventsAnyOperation() {
        AtomicReference<Runnable> queued =
                new AtomicReference<>();
        AtomicBoolean called = new AtomicBoolean();
        SessionBoundaryInvoker invoker = new SessionBoundaryInvoker(queued::set);
        var invocation = invoker.invoke(() -> {
            called.set(true);
            return CompletableFuture.completedFuture("unexpected");
        });
        invocation.stage().toCompletableFuture().cancel(true);
        queued.get().run();
        assertThat(invocation.possiblyStarted()).isFalse();
        assertThat(called).isFalse();
    }

    @Test
    void isolatesTheSynchronousPrefixAndFlattensItsStage() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            SessionBoundaryInvoker invoker = new SessionBoundaryInvoker(executor);
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);

            SessionBoundaryInvoker.Invocation<String> invocation = invoker.invoke(() -> {
                entered.countDown();
                await(release);
                return CompletableFuture.completedFuture("done");
            });

            assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(invocation.stage().toCompletableFuture()).isNotDone();
            assertThat(invocation.possiblyStarted()).isTrue();
            release.countDown();
            assertThat(invocation.stage().toCompletableFuture().get(1, TimeUnit.SECONDS)).isEqualTo("done");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void cancellationInterruptsTheSynchronousPrefix() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            SessionBoundaryInvoker invoker = new SessionBoundaryInvoker(executor);
            CountDownLatch entered = new CountDownLatch(1);
            AtomicBoolean interrupted = new AtomicBoolean();
            SessionBoundaryInvoker.Invocation<Void> invocation = invoker.invoke(() -> {
                entered.countDown();
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException failure) {
                    interrupted.set(true);
                    Thread.currentThread().interrupt();
                }
                return CompletableFuture.completedFuture(null);
            });

            assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue();
            invocation.stage().toCompletableFuture().cancel(true);
            assertThat(invocation.stage().toCompletableFuture()).isCancelled();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            while (!interrupted.get() && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertThat(interrupted).isTrue();
            assertThat(invocation.possiblyStarted()).isTrue();
            assertThat(invocation.possiblyStarted()).isTrue();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void rejectionProvesThatTheBoundaryDidNotStart() {
        SessionBoundaryInvoker invoker = new SessionBoundaryInvoker(command -> {
            throw new RejectedExecutionException("full");
        });

        assertThatThrownBy(() -> invoker.invoke(() -> CompletableFuture.completedFuture("unused")))
            .isInstanceOf(RejectedExecutionException.class)
            .hasMessage("full");
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", failure);
        }
    }
}
