package io.github.ohyusu.longo.code.execution;

import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Cancellation starts termination immediately. Further interrupts must not abandon its bounded
 * proof of completion or output capture. Each wait retains its original deadline; the caller's
 * interrupt status is restored after all settlement exits, including failed checkpoints.
 */
final class CommandSettlementInterruptions implements AutoCloseable {
    private boolean interrupted;

    void recordInterruption() {
        interrupted = true;
    }

    boolean wasInterrupted() {
        return interrupted;
    }

    boolean waitForTree(Process process, Set<ProcessHandle> descendants, long timeout, TimeUnit unit) {
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        if (!waitFor(process, Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
            return false;
        }
        for (ProcessHandle descendant : descendants) {
            if (!descendant.isAlive()) {
                continue;
            }
            try {
                get(descendant.onExit(), Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (ExecutionException | TimeoutException unsettled) {
                return false;
            }
        }
        return !process.isAlive() && descendants.stream().noneMatch(ProcessHandle::isAlive);
    }

    private boolean waitFor(Process process, long timeout, TimeUnit unit) {
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        while (true) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                return !process.isAlive();
            }
            try {
                return process.waitFor(remaining, TimeUnit.NANOSECONDS);
            } catch (InterruptedException interruption) {
                interrupted = true;
            }
        }
    }

    <T> T get(Future<T> future, long timeout, TimeUnit unit)
            throws ExecutionException, TimeoutException {
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        try {
            while (true) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    throw new TimeoutException("Command settlement wait expired");
                }
                try {
                    return future.get(remaining, TimeUnit.NANOSECONDS);
                } catch (InterruptedException interruption) {
                    interrupted = true;
                }
            }
        } finally {
            // A completed Future may return without consuming an existing interrupt.
            interrupted |= Thread.interrupted();
        }
    }

    @Override
    public void close() {
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
