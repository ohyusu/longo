package io.github.ohyusu.longo.core.interpreter;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runner-owned observation resources. An admitted subscription reserves room for
 * its one pending drain, including an overload terminal signal. Subscriber code
 * runs only on these workers, never on a model or control thread.
 *
 * <p>Overload signals wait for a worker if every callback is blocked. As with any
 * Flow subscriber, progress requires callbacks to return; no extra thread or
 * unbounded fallback queue is created to preempt a subscriber.</p>
 */
final class EventDeliveryExecutor {
    static final int THREAD_LIMIT = 16;
    static final int SUBSCRIPTIONS_PER_RUN = 64;
    private static final AtomicInteger THREAD_SEQUENCE = new AtomicInteger();
    private final int capacity;
    private final Semaphore subscriptions;
    private final ThreadPoolExecutor executor;
    private boolean closing;

    EventDeliveryExecutor(int maxConcurrentRuns) {
        capacity = Math.multiplyExact(maxConcurrentRuns, SUBSCRIPTIONS_PER_RUN);
        subscriptions = new Semaphore(capacity);
        executor = new ThreadPoolExecutor(THREAD_LIMIT, THREAD_LIMIT, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(capacity), task -> {
                    Thread thread = new Thread(task,
                            "longo-events-" + THREAD_SEQUENCE.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(true);
    }

    synchronized Lease reserve() {
        return !closing && subscriptions.tryAcquire() ? new Lease() : null;
    }

    synchronized void shutdown() {
        closing = true;
        // Existing observers may still request their terminal history. They
        // retain only observation resources, never the Run's execution permit.
        if (subscriptions.availablePermits() == capacity) executor.shutdown();
    }

    private synchronized void release() {
        subscriptions.release();
        if (closing && subscriptions.availablePermits() == capacity) executor.shutdown();
    }

    final class Lease implements AutoCloseable {
        private int deliveries;
        private boolean closed;

        synchronized boolean execute(Runnable delivery, Runnable overloaded) {
            if (closed) return false;
            deliveries++;
            // A task admitted while all workers are occupied gets an explicit
            // terminal signal in its reserved queue slot, not a silent cancel.
            Runnable selected = executor.getActiveCount() >= THREAD_LIMIT ? overloaded : delivery;
            try {
                executor.execute(() -> {
                    try { selected.run(); }
                    finally { delivered(); }
                });
                return true;
            } catch (RejectedExecutionException rejected) {
                delivered();
                // A live lease prevents shutdown and reserves its queue slot.
                // Refusal here is an invariant violation, not ordinary overload.
                throw new IllegalStateException("Reserved event delivery was refused", rejected);
            }
        }

        private synchronized void delivered() {
            deliveries--;
            if (closed && deliveries == 0) release();
        }

        @Override
        public synchronized void close() {
            if (closed) return;
            closed = true;
            // Cancellation cannot release the reservation while a queued or
            // blocked callback still occupies its delivery resources.
            if (deliveries == 0) release();
        }
    }
}
