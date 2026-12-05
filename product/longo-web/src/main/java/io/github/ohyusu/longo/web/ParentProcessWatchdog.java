package io.github.ohyusu.longo.web;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Ends a Desktop-owned Product Host when its exact Electron owner exits.
 *
 * <p>This mirrors the process-id lifetime contract used by language servers:
 * graceful Desktop shutdown still uses the normal close path, while a crash
 * cannot leave a loopback Host or workspace lease orphaned.</p>
 */
final class ParentProcessWatchdog implements AutoCloseable {
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Thread watcher;

    private ParentProcessWatchdog(OwnerProcess owner, Runnable ownerExited) {
        watcher = new Thread(() -> awaitExit(owner, ownerExited), "compileflow-desktop-owner-watchdog");
        watcher.setDaemon(true);
        watcher.start();
    }

    static ParentProcessWatchdog start(long ownerPid, Runnable ownerExited) {
        return start(ownerPid, ownerExited, ParentProcessWatchdog::systemOwner);
    }

    static ParentProcessWatchdog start(long ownerPid, Runnable ownerExited, OwnerLookup lookup) {
        if (ownerPid < 1 || ownerPid == ProcessHandle.current().pid()) {
            throw new IllegalArgumentException("parent pid must identify another live process");
        }
        Objects.requireNonNull(ownerExited, "ownerExited");
        OwnerProcess owner = Objects
            .requireNonNull(lookup, "lookup")
            .find(ownerPid)
            .filter(OwnerProcess::alive)
            .orElseThrow(() -> new IllegalArgumentException("parent pid must identify another live process"));
        return new ParentProcessWatchdog(owner, ownerExited);
    }

    private static Optional<OwnerProcess> systemOwner(long pid) {
        return ProcessHandle
            .of(pid)
            .map(handle -> new OwnerProcess() {
                @Override
                public boolean alive() {
                    return handle.isAlive();
                }

                @Override
                public CompletableFuture<?> exit() {
                    return handle.onExit();
                }
            });
    }

    private void awaitExit(OwnerProcess owner, Runnable ownerExited) {
        try {
            owner.exit().get();
            if (closed.compareAndSet(false, true)) {
                ownerExited.run();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException ignored) {
            // ProcessHandle completion failures are treated like owner loss.
            if (closed.compareAndSet(false, true)) {
                ownerExited.run();
            }
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            watcher.interrupt();
        }
    }

    @FunctionalInterface
    interface OwnerLookup {
        Optional<OwnerProcess> find(long pid);
    }

    interface OwnerProcess {
        boolean alive();

        CompletableFuture<?> exit();
    }
}
