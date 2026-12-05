package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.protocol.ProtocolJson;
import io.github.ohyusu.longo.appserver.protocol.ProtocolTransport;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Bounds transport requests without owning Session commands or their cancellation.
 * Calls may perform I/O before returning a stage, so controls have a separate invocation worker.
 * Workers never wait for stages; admission lasts until the Writer accepts the response.
 */
final class AppRequestDispatcher implements AutoCloseable {
    static final int MAX_PENDING_REQUESTS = 32;
    static final int MAX_PENDING_CONTROLS = 8;
    private static final long CLOSE_WAIT_NANOS = TimeUnit.SECONDS.toNanos(5);
    static final String LIST_PROJECTS = "project/list";
    static final String LIST_SESSIONS = "session/list";
    static final String OPEN_SESSION = "session/open";
    private static final Set<String> WORKSPACE_REFRESH_METHODS = Set.of(LIST_PROJECTS, LIST_SESSIONS, OPEN_SESSION);
    private static final Set<String> CONTROL_METHODS = Set.of(
            "turn/cancel", "turn/pause", "turn/resume", "interaction/respond", "run/cancel", "approval/respond", "question/answer");
    private final Function<ProtocolJson.Request, CompletionStage<AppServerRuntime.Dispatch>> action;
    private final ProtocolTransport.Writer output;
    private final BiFunction<ProtocolJson.Request, Throwable, byte[]> error;
    private final Consumer<IOException> disconnect;
    private final ThreadPoolExecutor requests = executor("requests", MAX_PENDING_REQUESTS);
    private final ThreadPoolExecutor controls = executor("controls", MAX_PENDING_CONTROLS);
    // The Writer releases this exact correlation token when it accepts the frame, before output is visible.
    // Business command identity remains with the original authority.
    private final Map<String, Pending> pending = new LinkedHashMap<>();
    private int requestCount;
    private int controlCount;
    private boolean closed;
    // A fast command admitted and published during a refresh wait must still refuse that shutdown.
    private long otherAdmissions;

    AppRequestDispatcher(Function<ProtocolJson.Request, CompletionStage<AppServerRuntime.Dispatch>> action,
            ProtocolTransport.Writer output, BiFunction<ProtocolJson.Request, Throwable, byte[]> error,
            Consumer<IOException> disconnect) {
        this.action = action;
        this.output = output;
        this.error = error;
        this.disconnect = disconnect;
    }

    void submit(ProtocolJson.Request request) {
        boolean control = CONTROL_METHODS.contains(request.method());
        Pending current = new Pending(request, control);
        synchronized (pending) {
            if (closed) {
                throw new IllegalStateException("App request transport is closed");
            }
            Pending existing = pending.get(request.id());
            if (existing != null) {
                // An equivalent in-flight envelope shares its one invocation and response.
                if (existing.fingerprint.equals(current.fingerprint)) return;
                throw new ProtocolJson.ProtocolFailure(-32600, AppProtocol.AppErrorReason.REQUEST_ID_REUSED,
                        "Request identity is already in flight for different content on this connection", request.id());
            }
            if (control ? controlCount >= MAX_PENDING_CONTROLS : requestCount >= MAX_PENDING_REQUESTS) {
                throw new ProtocolJson.ProtocolFailure(-32004, AppProtocol.AppErrorReason.REQUEST_CAPACITY,
                        "App request capacity is exhausted; no authority call was made", request.id());
            }
            pending.put(request.id(), current);
            if (!WORKSPACE_REFRESH_METHODS.contains(request.method())) {
                otherAdmissions++;
                pending.notifyAll();
            }
            if (control) controlCount++;
            else requestCount++;
            try {
                (control ? controls : requests).execute(() -> invoke(current));
            } catch (RuntimeException failure) {
                release(current);
                throw failure;
            }
        }
    }

    boolean hasPending() {
        synchronized (pending) {
            return !pending.isEmpty();
        }
    }

    /** Let the current Workspace projection finish publishing, without holding the shutdown admission lock. */
    boolean awaitWorkspaceRefresh(long timeoutNanos) {
        synchronized (pending) {
            if (closed || pending.values().stream()
                    .anyMatch(call -> !WORKSPACE_REFRESH_METHODS.contains(call.request.method()))) return false;
            long observedAdmissions = otherAdmissions;
            long deadline = System.nanoTime() + timeoutNanos;
            try {
                while (!closed && !pending.isEmpty() && otherAdmissions == observedAdmissions) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) return false;
                    TimeUnit.NANOSECONDS.timedWait(pending, remaining);
                }
                return !closed && pending.isEmpty() && otherAdmissions == observedAdmissions;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    boolean hasPending(String requestId) {
        synchronized (pending) {
            return pending.containsKey(requestId);
        }
    }

    /** Gives a client's input half-close a bounded opportunity to receive already admitted responses. */
    void finishInput() {
        long deadline = System.nanoTime() + CLOSE_WAIT_NANOS;
        synchronized (pending) {
            try {
                long remaining;
                while (!closed && !pending.isEmpty() && (remaining = deadline - System.nanoTime()) > 0L) {
                    TimeUnit.NANOSECONDS.timedWait(pending, remaining);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void invoke(Pending current) {
        synchronized (pending) {
            if (closed) return;
            // This claims invocation; close cannot revoke a call already claimed here.
        }
        try {
            // Runtime returns a private response stage, never the authority's original future.
            CompletableFuture<AppServerRuntime.Dispatch> response = action.apply(current.request).toCompletableFuture();
            synchronized (pending) {
                if (closed) {
                    response.cancel(false);
                    return;
                }
                current.response = response;
            }
            response.whenComplete((value, failure) -> queueCompletion(current, value, failure));
        } catch (Throwable failure) {
            queueCompletion(current, null, failure);
        }
    }

    private void queueCompletion(Pending current, AppServerRuntime.Dispatch response, Throwable failure) {
        RejectedExecutionException rejected = null;
        synchronized (pending) {
            if (closed || pending.get(current.request.id()) != current) return;
            try {
                // A stage can complete on an authority thread. Only an owned lane may publish,
                // so close also accounts for callbacks waiting on Writer backpressure.
                (current.control ? controls : requests).execute(() -> complete(current, response, failure));
            } catch (RejectedExecutionException overloaded) {
                release(current);
                rejected = overloaded;
            }
        }
        if (rejected != null) {
            disconnect.accept(new IOException("App response capacity was exhausted", rejected));
        }
    }

    private void complete(Pending current, AppServerRuntime.Dispatch response, Throwable failure) {
        synchronized (pending) {
            if (closed || pending.get(current.request.id()) != current) return;
            // Publication belongs to an invocation lane that close observes.
        }
        try {
            while (failure instanceof CompletionException && failure.getCause() != null) failure = failure.getCause();
            if (failure instanceof Error fatal) {
                disconnect.accept(new IOException("App request dispatch failed", fatal));
            } else {
                Runnable afterWrite = failure == null ? response.afterWrite() : () -> {};
                // No pending lock is held while entering Writer. Its short acceptance callback only
                // releases the original token; it never invokes authority or post-write business work.
                output.send(failure == null ? response.response() : error.apply(current.request, failure), afterWrite,
                        () -> { synchronized (pending) { release(current); } });
            }
        } catch (RuntimeException transportFailure) {
            disconnect.accept(new IOException("App response could not be written", transportFailure));
        } finally {
            // Failure or close may bypass acceptance; removing by token cannot release a reused successor id.
            synchronized (pending) { release(current); }
        }
    }

    private void release(Pending current) {
        if (pending.remove(current.request.id(), current)) {
            if (current.control) controlCount--;
            else requestCount--;
            pending.notifyAll();
        }
    }

    /**
     * Retires transport admission and observers without waiting for entered authority calls.
     * Safe on the Writer failure path: it never joins invocation workers or cancels original stages.
     */
    void retire() {
        List<CompletableFuture<AppServerRuntime.Dispatch>> responses = new ArrayList<>();
        synchronized (pending) {
            if (closed) return;
            closed = true;
            for (Pending current : pending.values()) {
                if (current.response != null) responses.add(current.response);
            }
            pending.clear();
            pending.notifyAll();
            requestCount = 0;
            controlCount = 0;
            requests.getQueue().clear();
            controls.getQueue().clear();
            // Interrupting an entered call can poison its original file-lock owner.
            // shutdown only interrupts idle workers; transport does not own running calls.
            requests.shutdown();
            controls.shutdown();
        }
        responses.forEach(response -> response.cancel(false));
    }

    /**
     * Stops transport work and bounds the wait for owned invocation lanes.
     * Already entered authority calls retain their original keys and are never interrupted.
     */
    @Override
    public void close() {
        retire();
        long deadline = System.nanoTime() + CLOSE_WAIT_NANOS;
        try {
            requests.awaitTermination(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            controls.awaitTermination(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static ThreadPoolExecutor executor(String lane, int capacity) {
        return new ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(capacity), task -> {
            Thread thread = new Thread(task, "longo-app-protocol-" + lane);
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
    }

    private static final class Pending {
        private final ProtocolJson.Request request;
        private final String fingerprint;
        private final boolean control;
        private CompletableFuture<AppServerRuntime.Dispatch> response;

        private Pending(ProtocolJson.Request request, boolean control) {
            this.request = request;
            this.fingerprint = ProtocolJson.fingerprint(request);
            this.control = control;
        }
    }
}
