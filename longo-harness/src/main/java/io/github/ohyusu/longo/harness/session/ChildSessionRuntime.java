package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.session.ChildTargetRef;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/** One bounded I/O adapter owner. No business Run, command or delivery authority lives here. */
final class ChildSessionRuntime implements AutoCloseable {
    static final int CONTROL_CAPACITY = 32;
    private static final int IO_WORKERS = 4;
    private static final int IO_QUEUE_CAPACITY = 32;
    final ChildSessionOptions options;
    private final ThreadPoolExecutor io;
    private final ThreadPoolExecutor control;
    private final ThreadPoolExecutor completions;
    private final ScheduledThreadPoolExecutor controlDeadlines;
    private final Set<CompletableFuture<?>> active = ConcurrentHashMap.newKeySet();
    private final Set<ControlCall<?>> controls = new HashSet<>();
    private volatile boolean closed;

    ChildSessionRuntime(ChildSessionOptions options) {
        this.options = Objects.requireNonNull(options);
        io = executor(IO_WORKERS, IO_QUEUE_CAPACITY, "cfa-child-io-");
        control = executor(2, CONTROL_CAPACITY, "cfa-child-control-");
        // Each admitted control owns at most one publication. A blocked Host detach
        // cannot occupy another control's delivery worker. Close may additionally
        // publish the already bounded I/O observations; it admits no new work.
        completions = executor(CONTROL_CAPACITY,
                CONTROL_CAPACITY + IO_WORKERS + IO_QUEUE_CAPACITY, "cfa-child-completion-");
        controlDeadlines = new ScheduledThreadPoolExecutor(1, runnable -> {
            var thread = new Thread(runnable, "cfa-child-control-deadlines");
            thread.setDaemon(true);
            return thread;
        });
        controlDeadlines.setRemoveOnCancelPolicy(true);
    }

    private static ThreadPoolExecutor executor(int workers, int capacity, String prefix) {
        AtomicInteger number = new AtomicInteger();
        var result = new ThreadPoolExecutor(workers, workers, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(capacity), runnable -> {
                    var thread = new Thread(runnable, prefix + number.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        result.allowCoreThreadTimeOut(true);
        return result;
    }

    ChildSessionTarget target(ChildTargetRef ref) {
        return options.targets().stream().filter(target -> target.ref().equals(ref)).findFirst()
                .orElseThrow(() -> new SessionCommandRejectedException("CHILD_TARGET_UNAVAILABLE"));
    }

    <T> CompletableFuture<T> execute(Supplier<T> action) {
        var result = new CompletableFuture<T>();
        synchronized (this) {
            if (closed) return CompletableFuture.failedFuture(new IllegalStateException("CHILD_OWNER_CLOSED"));
            active.add(result);
            try {
                io.execute(() -> {
                    try { if (!result.isDone()) result.complete(action.get()); }
                    catch (Throwable failure) { result.completeExceptionally(failure); }
                    finally { active.remove(result); }
                });
            } catch (RejectedExecutionException rejected) {
                active.remove(result);
                result.completeExceptionally(new SessionCommandRejectedException("CHILD_IO_CAPACITY"));
            }
        }
        return result;
    }

    /**
     * Reserves capacity until both the original operation and observation callbacks finish.
     * A timed-out or detached observation never cancels the original stage or releases its slot.
     */
    <T> CompletableFuture<T> executeControl(Supplier<? extends CompletionStage<T>> action, Duration timeout) {
        return executeControl(action, timeout, (value, failure) -> {});
    }

    <T> CompletableFuture<T> executeControl(Supplier<? extends CompletionStage<T>> action, Duration timeout,
            BiConsumer<? super T, ? super Throwable> observation) {
        Objects.requireNonNull(action);
        long millis = Math.max(1, Objects.requireNonNull(timeout).toMillis());
        // Bind before admission or dispatch. Attaching after returning a completed
        // future could run borrowed cleanup inline on the admission caller.
        var call = new ControlCall<T>(Objects.requireNonNull(observation));
        Throwable rejection;
        synchronized (this) {
            if (closed) rejection = new IllegalStateException("CHILD_OWNER_CLOSED");
            else if (controls.size() >= CONTROL_CAPACITY)
                rejection = new SessionCommandRejectedException("CHILD_CONTROL_CAPACITY");
            else {
                controls.add(call);
                try {
                    call.deadline = controlDeadlines.schedule(() -> publishControl(call, null,
                            new SessionCommandRejectedException("CHILD_CONTROL_DEADLINE_EXCEEDED")), millis, TimeUnit.MILLISECONDS);
                    control.execute(() -> {
                        boolean skip;
                        synchronized (ChildSessionRuntime.this) {
                            skip = closed || call.publicationClaimed || call.result.isDone();
                        }
                        if (skip) {
                            finishControl(call, null, new IllegalStateException("CHILD_OWNER_CLOSED"));
                            return;
                        }
                        try {
                            // Pending stages release the worker but retain their allowance.
                            Objects.requireNonNull(action.get(), "Child control returned no stage")
                                    .whenComplete((value, failure) -> finishControl(call, value, failure));
                        } catch (Throwable failure) {
                            finishControl(call, null, failure);
                        }
                    });
                } catch (RejectedExecutionException rejected) {
                    finishControl(call, null, new SessionCommandRejectedException("CHILD_CONTROL_CAPACITY"));
                }
                return call.result;
            }
        }
        // No action or borrowed handle exists for a rejected admission. Observe it
        // on this caller, outside the lifecycle monitor, without a background task.
        call.result.completeExceptionally(rejection);
        return call.result;
    }

    private <T> void finishControl(ControlCall<T> call, T value, Throwable failure) {
        synchronized (this) {
            call.operationFinished = true;
            if (call.deadline != null) call.deadline.cancel(false);
            publishControl(call, value, failure);
            releaseControl(call);
        }
    }

    private <T> void publishControl(ControlCall<T> call, T value, Throwable failure) {
        synchronized (this) {
            if (call.publicationClaimed) return;
            call.publicationClaimed = true;
            if (call.deadline != null) call.deadline.cancel(false);
            // Admission reserves this task's capacity. Enqueue and shutdown use the
            // same monitor; no callback runs inline on a timer or lifecycle caller.
            completions.execute(() -> {
                try {
                    if (failure == null) call.result.complete(value);
                    else call.result.completeExceptionally(failure);
                } finally {
                    synchronized (ChildSessionRuntime.this) {
                        call.publicationFinished = true;
                        releaseControl(call);
                    }
                }
            });
        }
    }

    private void releaseControl(ControlCall<?> call) {
        // After close, only local publication remains owned. The borrowed original
        // stage may still disclose late facts; closing this adapter never cancels it.
        if (call.publicationFinished && (call.operationFinished || closed)) controls.remove(call);
    }

    private static final class ControlCall<T> {
        final CompletableFuture<T> result = new CompletableFuture<>();
        ScheduledFuture<?> deadline;
        boolean operationFinished;
        boolean publicationClaimed;
        boolean publicationFinished;
        ControlCall(BiConsumer<? super T, ? super Throwable> observation) { result.whenComplete(observation); }
    }

    boolean closed() { return closed; }

    @Override public void close() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        synchronized (this) {
            if (!closed) {
                closed = true;
                io.shutdownNow();
                control.shutdownNow();
                controlDeadlines.shutdownNow();
                for (var call : new ArrayList<>(controls)) {
                    publishControl(call, null, new IllegalStateException("CHILD_OWNER_CLOSED"));
                    releaseControl(call);
                }
                for (var observation : new ArrayList<>(active)) {
                    completions.execute(() -> {
                        try { observation.completeExceptionally(new IllegalStateException("CHILD_OWNER_CLOSED")); }
                        finally { active.remove(observation); }
                    });
                }
                // Preserve queued detach work. An unresponsive Host yields an
                // unconfirmed exit within the same budget, not false cleanup success.
                completions.shutdown();
            }
        }
        try {
            for (var executor : List.of(io, control, controlDeadlines, completions)) {
                if (!executor.awaitTermination(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS))
                    throw new IllegalStateException("Child adapter I/O exit unconfirmed");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Child adapter I/O exit interrupted", interrupted);
        }
    }
}
