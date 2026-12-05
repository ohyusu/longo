package io.github.ohyusu.longo.core.interpreter;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class ReplayEventPublisherSerializationTest {
    @Test
    void invalidDemandInsideOnSubscribeWaitsForItsReturn() {
        ReplayEventPublisher<String> publisher = new ReplayEventPublisher<>(Runnable::run);
        Probe probe = new Probe();
        probe.onSubscription = () -> probe.subscription.get().request(0);

        publisher.subscribe(probe);
        publisher.submit("unused");
        publisher.complete();
        probe.subscription.get().request(-1);

        assertThat(probe.overlap).isFalse();
        assertThat(probe.failure.get()).isInstanceOf(IllegalArgumentException.class);
        assertThat(probe.errors).hasValue(1);
        assertThat(probe.completions).hasValue(0);
        assertThat(probe.values).isEmpty();
    }

    @Test
    void invalidDemandInsideOnNextWaitsForItsReturn() {
        ReplayEventPublisher<String> publisher = new ReplayEventPublisher<>(Runnable::run);
        Probe probe = new Probe();
        probe.onItem = () -> probe.subscription.get().request(0);
        publisher.subscribe(probe);
        probe.subscription.get().request(Long.MAX_VALUE);

        publisher.submit("one");
        publisher.submit("unused");
        publisher.complete();

        assertThat(probe.overlap).isFalse();
        assertThat(probe.failure.get()).isInstanceOf(IllegalArgumentException.class);
        assertThat(probe.errors).hasValue(1);
        assertThat(probe.completions).hasValue(0);
        assertThat(probe.values).containsExactly("one");
    }

    @Test
    void invalidDemandFromAnotherThreadCannotOverlapOnNext() throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Probe probe = new Probe();
        probe.onItem = () -> {
            entered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("onNext was not released");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
        };
        try {
            ReplayEventPublisher<String> publisher = new ReplayEventPublisher<>(executor);
            publisher.subscribe(probe);
            probe.subscription.get().request(Long.MAX_VALUE);
            publisher.submit("one");
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            publisher.submit("unused");

            probe.subscription.get().request(0);
            release.countDown();
            assertThat(probe.terminal.await(2, TimeUnit.SECONDS)).isTrue();
            probe.subscription.get().request(-1);
            publisher.complete();

            assertThat(probe.overlap).isFalse();
            assertThat(probe.failure.get()).isInstanceOf(IllegalArgumentException.class);
            assertThat(probe.errors).hasValue(1);
            assertThat(probe.completions).hasValue(0);
            assertThat(probe.values).containsExactly("one");
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void idleInvalidDemandStillSignalsWhenDeliveryExecutorRejects() {
        AtomicBoolean reject = new AtomicBoolean();
        ReplayEventPublisher<String> publisher = new ReplayEventPublisher<>(command -> {
            if (reject.get()) {
                throw new RejectedExecutionException("closed");
            }
            command.run();
        });
        Probe probe = new Probe();
        publisher.subscribe(probe);
        reject.set(true);

        probe.subscription.get().request(0);
        probe.subscription.get().request(-1);

        assertThat(probe.overlap).isFalse();
        assertThat(probe.failure.get()).isInstanceOf(IllegalArgumentException.class);
        assertThat(probe.errors).hasValue(1);
        assertThat(probe.completions).hasValue(0);
    }

    private static final class Probe implements Flow.Subscriber<String> {
        final AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
        final List<String> values = new CopyOnWriteArrayList<>();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final AtomicInteger errors = new AtomicInteger();
        final AtomicInteger completions = new AtomicInteger();
        final AtomicInteger activeCallbacks = new AtomicInteger();
        final AtomicBoolean overlap = new AtomicBoolean();
        final CountDownLatch terminal = new CountDownLatch(1);
        Runnable onSubscription = () -> {};
        Runnable onItem = () -> {};

        @Override
        public void onSubscribe(Flow.Subscription value) {
            callback(() -> {
                subscription.set(value);
                onSubscription.run();
            });
        }

        @Override
        public void onNext(String value) {
            callback(() -> {
                values.add(value);
                onItem.run();
            });
        }

        @Override
        public void onError(Throwable error) {
            callback(() -> {
                failure.set(error);
                errors.incrementAndGet();
            });
            terminal.countDown();
        }

        @Override
        public void onComplete() {
            callback(completions::incrementAndGet);
            terminal.countDown();
        }

        private void callback(Runnable action) {
            if (activeCallbacks.getAndIncrement() != 0) {
                overlap.set(true);
            }
            try {
                action.run();
            } finally {
                activeCallbacks.decrementAndGet();
            }
        }
    }
}
