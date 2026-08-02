package com.alibaba.compileflow.agent.core;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class ReplayEventPublisherTest {

    @Test
    void signalsExactlyOneTerminalEventPerSubscription() {
        ReplayEventPublisher<String> publisher =
                new ReplayEventPublisher<>(Runnable::run);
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
        ReplayEventPublisher<String> publisher =
                new ReplayEventPublisher<>(Runnable::run);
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
        ReplayEventPublisher<String> publisher =
                new ReplayEventPublisher<>(Runnable::run, 1);
        Probe accepted = new Probe();
        Probe rejected = new Probe();

        publisher.subscribe(accepted);
        publisher.subscribe(rejected);

        assertThat(accepted.errors).hasValue(0);
        assertThat(rejected.subscription.get()).isNotNull();
        rejected.subscription.get().request(Long.MAX_VALUE);
        assertThat(rejected.errors).hasValue(1);
    }

    private static final class Probe implements Flow.Subscriber<String> {
        private final AtomicReference<Flow.Subscription> subscription =
                new AtomicReference<>();
        private final List<String> values = new ArrayList<>();
        private final AtomicInteger completions = new AtomicInteger();
        private final AtomicInteger errors = new AtomicInteger();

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
            errors.incrementAndGet();
        }

        @Override
        public void onComplete() {
            completions.incrementAndGet();
        }
    }
}
