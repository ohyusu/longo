package io.github.ohyusu.longo.core.interpreter;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Runner admission and retained-call ownership; execution and result publication stay in the interpreter. */
final class AgentLoopLifecycle {
    private final Object lock = new Object();
    private final Set<AgentLoopRunHandle> activeRuns = ConcurrentHashMap.newKeySet();
    private final Map<AgentLoopRunHandle, RunModelCallScope> modelScopes = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    Object lock() {
        return lock;
    }

    boolean closed() {
        return closed.get();
    }

    // Called inside the runner's existing admission transaction under lock().
    void admitted(AgentLoopRunHandle handle) {
        activeRuns.add(handle);
    }

    void retainModelCalls(AgentLoopRunHandle handle, RunModelCallScope modelCalls) {
        synchronized (lock) {
            // The admitted handle retains its original cancellation fact,
            // including when close ran before this worker began execution.
            modelScopes.put(handle, modelCalls);
        }
        modelCalls.settlement().whenComplete((ignored, failure) -> modelScopes.remove(handle, modelCalls));
    }

    // The caller publishes the original Run result before revoking this scope.
    RunModelCallScope removeActive(AgentLoopRunHandle handle) {
        synchronized (lock) {
            activeRuns.remove(handle);
            return closed.get() ? modelScopes.get(handle) : null;
        }
    }

    void close(Runnable shutdownOwnedExecutors) {
        List<AgentLoopRunHandle> runs;
        List<RunModelCallScope> scopes;
        synchronized (lock) {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            runs = List.copyOf(activeRuns);
            scopes = modelScopes.entrySet().stream()
                    .filter(entry -> !activeRuns.contains(entry.getKey()))
                    .map(Map.Entry::getValue).toList();
        }
        // Every captured run retains deferred owner cleanup even if a cancellation
        // acknowledgement fails synchronously.
        AtomicInteger remaining = new AtomicInteger(runs.size());
        runs.forEach(handle -> handle.result().whenComplete((ignored, failure) -> {
            if (remaining.decrementAndGet() == 0) {
                shutdownOwnedExecutors.run();
            }
        }));
        Throwable closeFailure = null;
        for (AgentLoopRunHandle handle : runs) {
            try {
                handle.cancel("Agent runner was closed");
            } catch (RuntimeException | Error failure) {
                closeFailure = closeFailure == null ? failure : retainFailure(closeFailure, failure);
            }
        }
        // A successful Run releases its permit and leaves activeRuns while
        // admitted side calls retain their original scope. Owner close must
        // revoke those calls even when no ordinary Run is active, including a
        // late-bound raw stage.
        for (RunModelCallScope scope : scopes) {
            try {
                scope.revoke("Agent runner was closed");
            } catch (RuntimeException | Error failure) {
                closeFailure = closeFailure == null ? failure : retainFailure(closeFailure, failure);
            }
        }
        if (runs.isEmpty()) shutdownOwnedExecutors.run();
        if (closeFailure instanceof Error error) {
            throw error;
        }
        if (closeFailure instanceof RuntimeException failure) {
            throw failure;
        }
    }

    static Throwable retainFailure(Throwable original, Throwable subsequent) {
        if (original == subsequent) return original;
        if (subsequent instanceof Error && !(original instanceof Error)) {
            subsequent.addSuppressed(original);
            return subsequent;
        }
        original.addSuppressed(subsequent);
        return original;
    }
}
