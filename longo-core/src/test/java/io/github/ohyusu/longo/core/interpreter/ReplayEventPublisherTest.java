package io.github.ohyusu.longo.core.interpreter;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReplayEventPublisherTest {
    @Test
    void neverSignalsBeforeOnSubscribeReturns() throws Exception {
        ExecutorService subscribing = Executors.newSingleThreadExecutor();
        try {
            ReplayEventPublisher<String> publisher = new ReplayEventPublisher<>(command -> {
                throw new RejectedExecutionException("closed");
            });
            BlockingSubscribeProbe probe = new BlockingSubscribeProbe();
            var subscribed = subscribing.submit(() -> publisher.subscribe(probe));

            assertThat(probe.entered.await(1, TimeUnit.SECONDS)).isTrue();
            publisher.submit("one");
            publisher.complete();
            assertThat(probe.terminal.await(100, TimeUnit.MILLISECONDS)).isFalse();

            probe.release.countDown();
            subscribed.get(1, TimeUnit.SECONDS);
            assertThat(probe.terminal.await(1, TimeUnit.SECONDS)).isTrue();

            assertThat(probe.signalledInsideOnSubscribe).isFalse();
            assertThat(probe.values).containsExactly("one");
            assertThat(probe.completions).hasValue(1);
            assertThat(probe.errors).hasValue(0);
        } finally {
            subscribing.shutdownNow();
        }
    }

    @Test
    void terminalHistoryReplaysAfterDeliveryExecutorShutsDown() {
        ReplayEventPublisher<String> publisher = new ReplayEventPublisher<>(command -> {
            throw new RejectedExecutionException("closed");
        });
        publisher.submit("one");
        publisher.complete();
        Probe first = new Probe();
        Probe second = new Probe();

        publisher.subscribe(first);
        first.subscription.get().request(Long.MAX_VALUE);
        publisher.subscribe(second);
        second.subscription.get().request(Long.MAX_VALUE);

        assertThat(first.values).containsExactly("one");
        assertThat(first.completions).hasValue(1);
        assertThat(first.errors).hasValue(0);
        assertThat(second.values).containsExactly("one");
        assertThat(second.completions).hasValue(1);
        assertThat(second.errors).hasValue(0);
    }

    @Test
    void failureHistoryReplaysOnceAndSealsThePublisher() {
        ReplayEventPublisher<String> publisher = new ReplayEventPublisher<>(Runnable::run);
        IllegalStateException failure = new IllegalStateException("failed");
        publisher.submit("one");
        publisher.fail(failure);
        publisher.fail(new IllegalStateException("ignored"));
        Probe probe = new Probe();

        publisher.subscribe(probe);
        probe.subscription.get().request(Long.MAX_VALUE);
        probe.subscription.get().request(Long.MAX_VALUE);

        assertThat(probe.values).containsExactly("one");
        assertThat(probe.failure).hasValue(failure);
        assertThat(probe.errors).hasValue(1);
        assertThat(probe.completions).hasValue(0);
        assertThatThrownBy(() -> publisher.submit("late")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void invalidCapacityAndBrokenSubscriberDoNotEscapeThePublisher() {
        assertThatThrownBy(() -> new ReplayEventPublisher<String>(Runnable::run, 0))
            .isInstanceOf(IllegalArgumentException.class);
        ReplayEventPublisher<String> publisher = new ReplayEventPublisher<>(Runnable::run);
        AtomicInteger signals = new AtomicInteger();
        publisher.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(String item) {
                signals.incrementAndGet();
                throw new IllegalStateException("broken observer");
            }

            @Override
            public void onError(Throwable throwable) {
                throw new IllegalStateException("broken observer");
            }

            @Override
            public void onComplete() {
                throw new IllegalStateException("broken observer");
            }
        });

        publisher.submit("one");
        publisher.complete();

        assertThat(signals).hasValue(1);
    }

    @Test
    void signalsExactlyOneTerminalEventPerSubscription() {
        ReplayEventPublisher<String> publisher = new ReplayEventPublisher<>(Runnable::run);
        Probe probe = new Probe();
        publisher.subscribe(probe);
        probe.subscription.get().request(Long.MAX_VALUE);

        publisher.submit("one");
        publisher.complete();
        probe.subscription.get().request(-1);

        assertThat(probe.values).containsExactly("one");
        assertThat(probe.completions).hasValue(1);
        assertThat(probe.errors).hasValue(0);
    }

    @Test
    void invalidDemandTerminatesOnlyThatSubscriberOnce() {
        ReplayEventPublisher<String> publisher = new ReplayEventPublisher<>(Runnable::run);
        Probe probe = new Probe();
        publisher.subscribe(probe);

        probe.subscription.get().request(0);
        probe.subscription.get().request(-1);
        publisher.complete();

        assertThat(probe.errors).hasValue(1);
        assertThat(probe.completions).hasValue(0);
    }

    @Test
    void subscriberCapacityRejectsWithoutRetainingTheOverflow() {
        ReplayEventPublisher<String> publisher = new ReplayEventPublisher<>(Runnable::run, 1);
        Probe accepted = new Probe();
        Probe rejected = new Probe();

        publisher.subscribe(accepted);
        publisher.subscribe(rejected);

        assertThat(accepted.errors).hasValue(0);
        assertThat(rejected.subscription.get()).isNotNull();
        rejected.subscription.get().request(Long.MAX_VALUE);
        assertThat(rejected.errors).hasValue(1);
    }

    @Test
    void injectedDeliveryRejectionTerminatesExactlyOnce() {
        ReplayEventPublisher<String> publisher = new ReplayEventPublisher<>(command -> {
            throw new RejectedExecutionException("saturated");
        });
        Probe probe = new Probe();

        publisher.subscribe(probe);
        probe.subscription.get().request(Long.MAX_VALUE);
        publisher.submit("must not be delivered inline");
        publisher.complete();

        assertThat(probe.values).isEmpty();
        assertThat(probe.errors).hasValue(1);
        assertThat(probe.failure.get()).isInstanceOf(RejectedExecutionException.class);
        assertThat(probe.completions).hasValue(0);
    }

    private static final class Probe implements Flow.Subscriber<String> {
        private final AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
        private final List<String> values = new ArrayList<>();
        private final AtomicInteger completions = new AtomicInteger();
        private final AtomicInteger errors = new AtomicInteger();
        private final AtomicReference<Throwable> failure = new AtomicReference<>();

        @Override
        public void onSubscribe(Flow.Subscription value) {
            subscription.set(value);
        }

        @Override
        public void onNext(String item) {
            values.add(item);
        }

        @Override
        public void onError(Throwable throwable) {
            failure.set(throwable);
            errors.incrementAndGet();
        }

        @Override
        public void onComplete() {
            completions.incrementAndGet();
        }
    }

    private static final class BlockingSubscribeProbe implements Flow.Subscriber<String> {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final CountDownLatch terminal = new CountDownLatch(1);
        private final AtomicBoolean insideOnSubscribe = new AtomicBoolean();
        private final AtomicBoolean signalledInsideOnSubscribe = new AtomicBoolean();
        private final List<String> values = new ArrayList<>();
        private final AtomicInteger completions = new AtomicInteger();
        private final AtomicInteger errors = new AtomicInteger();

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            insideOnSubscribe.set(true);
            entered.countDown();
            try {
                if (!release.await(1, TimeUnit.SECONDS)) {
                    throw new AssertionError("subscription was not released");
                }
                subscription.request(Long.MAX_VALUE);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            } finally {
                insideOnSubscribe.set(false);
            }
        }

        @Override
        public void onNext(String item) {
            recordSignal();
            values.add(item);
        }

        @Override
        public void onError(Throwable throwable) {
            recordSignal();
            errors.incrementAndGet();
            terminal.countDown();
        }

        @Override
        public void onComplete() {
            recordSignal();
            completions.incrementAndGet();
            terminal.countDown();
        }

        private void recordSignal() {
            if (insideOnSubscribe.get()) {
                signalledInsideOnSubscribe.set(true);
            }
        }
    }
}
