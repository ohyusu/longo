package com.alibaba.compileflow.agent.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Flow;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Ordered publisher that replays the complete bounded-by-run-budget history to
 * late subscribers while honoring per-subscriber demand.
 */
final class ReplayEventPublisher<T> implements Flow.Publisher<T> {

    private static final int DEFAULT_MAX_SUBSCRIBERS = 64;

    private final Executor deliveryExecutor;
    private final int maxSubscribers;
    private final Object lock = new Object();
    private final List<T> history = new ArrayList<>();
    private final List<ReplaySubscription<T>> subscriptions = new ArrayList<>();
    private boolean completed;
    private Throwable failure;

    ReplayEventPublisher(Executor deliveryExecutor) {
        this(deliveryExecutor, DEFAULT_MAX_SUBSCRIBERS);
    }

    ReplayEventPublisher(Executor deliveryExecutor, int maxSubscribers) {
        this.deliveryExecutor = Objects.requireNonNull(
                deliveryExecutor, "deliveryExecutor");
        if (maxSubscribers < 1) {
            throw new IllegalArgumentException(
                    "maxSubscribers must be positive");
        }
        this.maxSubscribers = maxSubscribers;
    }

    @Override
    public void subscribe(Flow.Subscriber<? super T> subscriber) {
        Objects.requireNonNull(subscriber, "subscriber");
        ReplaySubscription<T> subscription =
                new ReplaySubscription<>(this, subscriber);
        boolean accepted;
        synchronized (lock) {
            accepted = subscriptions.size() < maxSubscribers;
            if (accepted) {
                subscriptions.add(subscription);
            }
        }
        if (!accepted) {
            subscription.reject();
        }
        try {
            subscriber.onSubscribe(subscription);
        } catch (RuntimeException rejectedSubscription) {
            subscription.cancel();
            return;
        }
        if (!accepted) {
            subscription.signalError(new IllegalStateException(
                    "Maximum event subscribers were reached"));
            return;
        }
        subscription.scheduleDrain();
    }

    void submit(T item) {
        Objects.requireNonNull(item, "item");
        List<ReplaySubscription<T>> snapshot;
        synchronized (lock) {
            if (completed) {
                throw new IllegalStateException("Publisher is already complete");
            }
            history.add(item);
            snapshot = List.copyOf(subscriptions);
        }
        snapshot.forEach(ReplaySubscription::scheduleDrain);
    }

    void complete() {
        terminate(null);
    }

    void fail(Throwable error) {
        terminate(Objects.requireNonNull(error, "error"));
    }

    private void terminate(Throwable error) {
        List<ReplaySubscription<T>> snapshot;
        synchronized (lock) {
            if (completed) {
                return;
            }
            completed = true;
            failure = error;
            snapshot = List.copyOf(subscriptions);
        }
        snapshot.forEach(ReplaySubscription::scheduleDrain);
    }

    private Item<T> itemAt(int index) {
        synchronized (lock) {
            if (index < history.size()) {
                return Item.value(history.get(index));
            }
            if (completed) {
                return failure == null
                        ? Item.complete()
                        : Item.failure(failure);
            }
            return Item.pending();
        }
    }

    private void remove(ReplaySubscription<T> subscription) {
        synchronized (lock) {
            subscriptions.remove(subscription);
        }
    }

    private void executeDelivery(Runnable delivery) {
        try {
            deliveryExecutor.execute(delivery);
        } catch (RejectedExecutionException shuttingDown) {
            delivery.run();
        }
    }

    private static final class ReplaySubscription<T>
            implements Flow.Subscription {

        private final ReplayEventPublisher<T> owner;
        private final Flow.Subscriber<? super T> subscriber;
        private final AtomicLong demand = new AtomicLong();
        private final AtomicInteger work = new AtomicInteger();
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private int index;

        private ReplaySubscription(
                ReplayEventPublisher<T> owner,
                Flow.Subscriber<? super T> subscriber) {
            this.owner = owner;
            this.subscriber = subscriber;
        }

        @Override
        public void request(long count) {
            if (cancelled.get()) {
                return;
            }
            if (count <= 0) {
                if (cancelled.compareAndSet(false, true)) {
                    owner.remove(this);
                    signalError(new IllegalArgumentException(
                            "Reactive Streams demand must be positive"));
                }
                return;
            }
            demand.getAndUpdate(current -> addCap(current, count));
            scheduleDrain();
        }

        @Override
        public void cancel() {
            if (cancelled.compareAndSet(false, true)) {
                owner.remove(this);
            }
        }

        private void reject() {
            cancelled.set(true);
        }

        private void scheduleDrain() {
            if (work.getAndIncrement() != 0) {
                return;
            }
            owner.executeDelivery(this::drainLoop);
        }

        private void drainLoop() {
            int missed = 1;
            do {
                while (!cancelled.get() && demand.get() > 0) {
                    Item<T> item = owner.itemAt(index);
                    if (item.state == ItemState.PENDING) {
                        break;
                    }
                    if (item.state == ItemState.COMPLETE) {
                        if (cancelled.compareAndSet(false, true)) {
                            owner.remove(this);
                            signalComplete();
                        }
                        break;
                    }
                    if (item.state == ItemState.FAILURE) {
                        if (cancelled.compareAndSet(false, true)) {
                            owner.remove(this);
                            signalError(item.failure);
                        }
                        break;
                    }
                    try {
                        subscriber.onNext(item.value);
                    } catch (RuntimeException subscriberFailure) {
                        cancel();
                        break;
                    }
                    index++;
                    demand.decrementAndGet();
                }
                if (!cancelled.get()) {
                    Item<T> terminal = owner.itemAt(index);
                    if (terminal.state == ItemState.COMPLETE) {
                        if (cancelled.compareAndSet(false, true)) {
                            owner.remove(this);
                            signalComplete();
                        }
                    } else if (terminal.state == ItemState.FAILURE) {
                        if (cancelled.compareAndSet(false, true)) {
                            owner.remove(this);
                            signalError(terminal.failure);
                        }
                    }
                }
                missed = work.addAndGet(-missed);
            } while (missed != 0);
        }

        private static long addCap(long current, long increment) {
            long sum = current + increment;
            return sum < 0 ? Long.MAX_VALUE : sum;
        }

        private void signalComplete() {
            try {
                subscriber.onComplete();
            } catch (RuntimeException ignored) {
                // A broken observer must not damage the runtime or other observers.
            }
        }

        private void signalError(Throwable failure) {
            try {
                subscriber.onError(failure);
            } catch (RuntimeException ignored) {
                // A broken observer must not damage the runtime or other observers.
            }
        }
    }

    private enum ItemState {
        VALUE,
        PENDING,
        COMPLETE,
        FAILURE
    }

    private static final class Item<T> {

        private final ItemState state;
        private final T value;
        private final Throwable failure;

        private Item(ItemState state, T value, Throwable failure) {
            this.state = state;
            this.value = value;
            this.failure = failure;
        }

        private static <T> Item<T> value(T value) {
            return new Item<>(ItemState.VALUE, value, null);
        }

        private static <T> Item<T> pending() {
            return new Item<>(ItemState.PENDING, null, null);
        }

        private static <T> Item<T> complete() {
            return new Item<>(ItemState.COMPLETE, null, null);
        }

        private static <T> Item<T> failure(Throwable error) {
            return new Item<>(ItemState.FAILURE, null, error);
        }
    }
}
