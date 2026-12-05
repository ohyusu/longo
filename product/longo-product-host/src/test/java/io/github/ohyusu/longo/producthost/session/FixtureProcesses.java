package io.github.ohyusu.longo.producthost.session;

import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Supervises only the direct child owned by a test fixture.
 * The monotonic budget bounds waits and capture checks; it cannot preempt synchronous
 * ProcessBuilder.start() or filesystem operations. Output-file polling is not a hard disk quota.
 */
final class FixtureProcesses {
    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(25);
    private static final long KILL_WAIT_NANOS = TimeUnit.SECONDS.toNanos(2);

    private FixtureProcesses() {}

    record Result(int exitCode, String output) {}

    static Result run(ProcessBuilder builder, Duration timeout, int maxOutputBytes)
            throws IOException, InterruptedException, TimeoutException {
        long budget = timeout.toNanos();
        if (budget <= 0 || maxOutputBytes <= 0 || maxOutputBytes == Integer.MAX_VALUE) {
            throw new IllegalArgumentException("positive timeout and bounded capture size required");
        }
        long started = System.nanoTime();
        Path output = Files.createTempFile("longo-product-fixture-", ".out");
        Process process = null;
        Throwable primary = null;
        try {
            process = builder.redirectErrorStream(true).redirectOutput(output.toFile()).start();
            process.getOutputStream().close();
            while (process.isAlive()) {
                checkSize(output, maxOutputBytes);
                process.waitFor(Math.min(remaining(started, budget), POLL_NANOS), TimeUnit.NANOSECONDS);
            }
            remaining(started, budget);
            checkSize(output, maxOutputBytes);
            byte[] bytes;
            try (var input = Files.newInputStream(output)) {
                bytes = input.readNBytes(maxOutputBytes + 1);
            }
            if (bytes.length > maxOutputBytes) {
                throw outputLimit(maxOutputBytes);
            }
            remaining(started, budget);
            return new Result(process.exitValue(), new String(bytes, StandardCharsets.UTF_8));
        } catch (IOException | InterruptedException | TimeoutException | RuntimeException | Error failure) {
            primary = failure;
            if (failure instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw failure;
        } finally {
            cleanup(process, Duration.ZERO, primary, output);
        }
    }

    private static long remaining(long started, long budget) throws TimeoutException {
        long remaining = budget - (System.nanoTime() - started);
        if (remaining <= 0) {
            throw new TimeoutException("fixture child exceeded its execution deadline");
        }
        return remaining;
    }

    private static void checkSize(Path output, int maximum) throws IOException {
        // Polling limits observed growth; the child can overshoot between polls.
        if (Files.size(output) > maximum) {
            throw outputLimit(maximum);
        }
    }

    private static IOException outputLimit(int maximum) {
        return new IOException("fixture child output exceeds capture limit of " + maximum + " bytes");
    }

    /** Release stdin, confirm exit, close streams and delete only caller-owned paths. */
    static void cleanup(Process process, Duration gracefulWait, Throwable primary, Path... ownedPaths)
            throws IOException, InterruptedException {
        var cleanup = new Cleanup();
        try {
            if (process != null) {
                cleanup.close(process.getOutputStream());
                if (process.isAlive() && !gracefulWait.isZero()) {
                    cleanup.await(process, gracefulWait.toNanos());
                }
                if (process.isAlive()) {
                    try {
                        process.destroyForcibly();
                    } catch (RuntimeException | Error failure) {
                        cleanup.record(failure);
                    }
                    if (!cleanup.await(process, KILL_WAIT_NANOS)) {
                        cleanup.record(new IOException("fixture child did not exit after forced termination"));
                    }
                }
                cleanup.close(process.getInputStream());
                cleanup.close(process.getErrorStream());
            }
            for (Path path : ownedPaths) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException | RuntimeException | Error failure) {
                    cleanup.record(failure);
                }
            }
        } finally {
            if (cleanup.interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        if (cleanup.failure == null) {
            return;
        }
        if (primary != null) {
            primary.addSuppressed(cleanup.failure);
        } else if (cleanup.failure instanceof IOException failure) {
            throw failure;
        } else if (cleanup.failure instanceof InterruptedException failure) {
            throw failure;
        } else if (cleanup.failure instanceof RuntimeException failure) {
            throw failure;
        } else if (cleanup.failure instanceof Error failure) {
            throw failure;
        }
    }

    private static final class Cleanup {
        private boolean interrupted = Thread.interrupted();
        private Throwable failure;

        private void record(Throwable next) {
            if (failure == null) {
                failure = next;
            } else {
                failure.addSuppressed(next);
            }
        }

        private void close(Closeable stream) {
            try {
                stream.close();
            } catch (IOException | RuntimeException | Error failure) {
                record(failure);
            }
        }

        private boolean await(Process process, long budget) {
            long started = System.nanoTime();
            while (process.isAlive()) {
                long remaining = budget - (System.nanoTime() - started);
                if (remaining <= 0) {
                    return false;
                }
                try {
                    if (process.waitFor(remaining, TimeUnit.NANOSECONDS)) {
                        return true;
                    }
                } catch (InterruptedException failure) {
                    interrupted = true;
                    record(failure);
                }
            }
            return true;
        }
    }
}
