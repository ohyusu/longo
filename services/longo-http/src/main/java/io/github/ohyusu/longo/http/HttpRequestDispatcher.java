package io.github.ohyusu.longo.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Owns bounded exchange delivery after the JDK has parsed the request headers.
 * The original handler retains body decoding, authentication, authority and response ownership.
 */
final class HttpRequestDispatcher {
    enum Kind { ORDINARY, CONTROL, RECOVERY_OBSERVATION }

    static final int CONTROL_WORKERS = 2;
    static final int CONTROL_QUEUE_CAPACITY = 8;
    static final int RECOVERY_OBSERVATION_WORKERS = 2;
    static final int RECOVERY_OBSERVATION_QUEUE_CAPACITY = 8;
    private final ThreadPoolExecutor ordinary;
    private final ThreadPoolExecutor controls = executor("controls", CONTROL_WORKERS, CONTROL_QUEUE_CAPACITY);
    private final ThreadPoolExecutor recoveryObservations = executor("recovery-observations",
            RECOVERY_OBSERVATION_WORKERS, RECOVERY_OBSERVATION_QUEUE_CAPACITY);
    private volatile boolean retired;

    HttpRequestDispatcher(int workers, int queueCapacity) {
        ordinary = executor("requests", workers, queueCapacity);
    }

    void dispatch(HttpExchange exchange, HttpHandler handler, Kind kind) {
        if (retired) {
            exchange.close();
            return;
        }
        try {
            ThreadPoolExecutor selected = switch (kind) {
                case ORDINARY -> ordinary;
                case CONTROL -> controls;
                case RECOVERY_OBSERVATION -> recoveryObservations;
            };
            selected.execute(new Delivery(exchange, handler));
        } catch (RejectedExecutionException exhausted) {
            // Do not write or drain an untrusted body on the ingress worker. No authority call was made.
            // A closed transport supplies no receipt; clients retain their original command key.
            exchange.close();
        }
    }

    void retire() {
        retired = true;
        discard(ordinary.shutdownNow());
        discard(controls.shutdownNow());
        discard(recoveryObservations.shutdownNow());
    }

    boolean awaitTermination(long deadlineNanos) throws InterruptedException {
        boolean requestsStopped = ordinary.awaitTermination(Math.max(0L, deadlineNanos - System.nanoTime()),
                TimeUnit.NANOSECONDS);
        boolean controlsStopped = controls.awaitTermination(Math.max(0L, deadlineNanos - System.nanoTime()),
                TimeUnit.NANOSECONDS);
        boolean observationsStopped = recoveryObservations.awaitTermination(Math.max(0L, deadlineNanos - System.nanoTime()),
                TimeUnit.NANOSECONDS);
        return requestsStopped && controlsStopped && observationsStopped;
    }

    boolean isTerminated() {
        return ordinary.isTerminated() && controls.isTerminated() && recoveryObservations.isTerminated();
    }

    private static ThreadPoolExecutor executor(String lane, int workers, int capacity) {
        return new ThreadPoolExecutor(workers, workers, 0L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(capacity),
                task -> {
                    Thread thread = new Thread(task, "longo-managed-http-" + lane);
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    private static void discard(List<Runnable> queued) {
        queued.forEach(task -> ((Delivery) task).exchange.close());
    }

    private final class Delivery implements Runnable {
        private final HttpExchange exchange;
        private final HttpHandler handler;

        private Delivery(HttpExchange exchange, HttpHandler handler) {
            this.exchange = exchange;
            this.handler = handler;
        }

        @Override public void run() {
            try {
                if (!retired) handler.handle(exchange);
            } catch (IOException disconnected) {
                // Detach this response only. Never repeat, cancel or settle an entered authority call.
            } finally {
                exchange.close();
            }
        }
    }
}
