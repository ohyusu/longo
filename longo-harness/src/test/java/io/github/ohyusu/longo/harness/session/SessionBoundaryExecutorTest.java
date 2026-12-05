package io.github.ohyusu.longo.harness.session;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class SessionBoundaryExecutorTest {
    @Test
    void handsOffOneSequentialBoundaryBeforeTheCompletedWorkerReturns() throws Exception {
        CountDownLatch completionEntered = new CountDownLatch(1);
        CountDownLatch releaseCompletion = new CountDownLatch(1);
        ExecutorService executor = SessionAgentRunner.boundaryExecutor(1, Thread::new);
        SessionBoundaryInvoker boundaries = new SessionBoundaryInvoker(executor);
        try {
            HoldingCompletionFuture<String> completed =
                    new HoldingCompletionFuture<>(completionEntered, releaseCompletion);
            completed.complete("head");
            SessionBoundaryInvoker.Invocation<String> first = boundaries.invoke(() -> completed);

            assertThat(first.stage().toCompletableFuture()).succeedsWithin(Duration.ofSeconds(5)).isEqualTo("head");
            assertThat(completionEntered.await(5, TimeUnit.SECONDS)).isTrue();

            SessionBoundaryInvoker.Invocation<String> second =
                    boundaries.invoke(() -> CompletableFuture.completedFuture("page"));
            releaseCompletion.countDown();

            assertThat(second.stage().toCompletableFuture()).succeedsWithin(Duration.ofSeconds(5)).isEqualTo("page");
        } finally {
            releaseCompletion.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static final class HoldingCompletionFuture<T> extends CompletableFuture<T> {
        private final CountDownLatch entered;
        private final CountDownLatch release;

        private HoldingCompletionFuture(CountDownLatch entered, CountDownLatch release) {
            this.entered = entered;
            this.release = release;
        }

        @Override
        public CompletableFuture<T> whenComplete(BiConsumer<? super T, ? super Throwable> action) {
            CompletableFuture<T> stage = super.whenComplete(action);
            entered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Test did not release the completed Session boundary");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while holding the completed Session boundary", interrupted);
            }
            return stage;
        }
    }
}
