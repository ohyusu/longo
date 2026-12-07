package io.github.ohyusu.longo.producthost.delivery;

import io.github.ohyusu.longo.code.execution.GitProcessBoundary;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Executes Product-owned Git commands with bounded I/O, timeouts and process cleanup. */
final class GitDeliveryProcess {
    private static final Duration GIT_TIMEOUT = Duration.ofSeconds(15);
    static final int MAX_COMMAND_OUTPUT = 2 * 1_024 * 1_024;
    static final long MAX_HASH_BYTES = 256L * 1_024 * 1_024;

    private GitDeliveryProcess() {}

    static GitResult run(Path directory, Map<String, String> environment, byte[] input, String... arguments) {
        List<String> command = new ArrayList<>(arguments.length + 3);
        command.add("git");
        command.add("-C");
        command.add(directory.toString());
        command.addAll(Arrays.asList(arguments));
        Process process = null;
        Set<ProcessHandle> owned = new LinkedHashSet<>();
        GitResult result = GitResult.notStarted("Git command could not start");
        boolean interrupted = false;
        ExecutorService readers = Executors.newFixedThreadPool(3, runnable -> {
            Thread thread = new Thread(runnable, "longo-product-git");
            thread.setDaemon(true);
            return thread;
        });
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            GitProcessBoundary.isolate(builder);
            GitProcessBoundary.applyInternalOverrides(builder, environment);
            if ("merge-base".equals(arguments[0])) {
                // Prove parentage from actual commits, including in checkouts with local history overlays.
                builder.environment().put("GIT_NO_REPLACE_OBJECTS", "1");
                builder.environment().put("GIT_GRAFT_FILE", File.separatorChar == '\\' ? "NUL" : "/dev/null");
            }
            process = builder.start();
            owned.add(process.toHandle());
            Process running = process;
            Future<Captured> stderr = readers.submit(() -> drain(running.getErrorStream(), MAX_COMMAND_OUTPUT));
            Future<Captured> stdout = readers.submit(() -> drain(running.getInputStream(), MAX_HASH_BYTES));
            Future<?> stdin = readers.submit(() -> {
                try (OutputStream output = running.getOutputStream()) {
                    if (input != null) output.write(input);
                }
                return null;
            });
            if (!awaitGit(process, owned)) {
                result = GitResult.failed("Git command timed out");
            } else {
                Captured capturedOut = stdout.get(1, TimeUnit.SECONDS);
                Captured capturedErr = stderr.get(1, TimeUnit.SECONDS);
                stdin.get(1, TimeUnit.SECONDS);
                result = capturedOut.truncated() || capturedErr.truncated()
                        ? GitResult.failed("Git command output exceeded its byte budget")
                        : new GitResult(process.exitValue(), capturedOut.bytes(), capturedErr.text(), true);
            }
        } catch (InterruptedException failure) {
            interrupted = true;
            result = GitResult.failed("Git command was interrupted");
        } catch (Exception failure) {
            result = process == null ? GitResult.notStarted(failure.getClass().getSimpleName())
                    : GitResult.failed(failure.getClass().getSimpleName());
        } finally {
            try {
                if (process != null && owned.stream().anyMatch(ProcessHandle::isAlive)) {
                    if (result.exitCode() >= 0) {
                        result = result.uncertain("Git command left a running child process");
                    }
                    if (!terminate(process, owned)) {
                        result = result.uncertain("Git process cleanup could not be confirmed");
                    }
                }
            } catch (RuntimeException failure) {
                result = result.uncertain("Git process cleanup could not be confirmed: "
                        + failure.getClass().getSimpleName());
            }
            readers.shutdownNow();
            if (!awaitReaders(readers)) {
                result = result.uncertain("Git stream cleanup could not be confirmed");
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        return result;
    }

    private static boolean awaitGit(Process process, Set<ProcessHandle> owned) throws InterruptedException {
        long deadline = System.nanoTime() + GIT_TIMEOUT.toNanos();
        while (true) {
            rememberDescendants(owned);
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                return false;
            }
            if (process.waitFor(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(50)), TimeUnit.NANOSECONDS)) {
                return true;
            }
        }
    }

    private static void rememberDescendants(Set<ProcessHandle> owned) {
        for (ProcessHandle handle : List.copyOf(owned)) {
            owned.addAll(handle.descendants().toList());
        }
    }

    private static Captured drain(InputStream input, long maximum) throws IOException {
        ByteArrayOutputStream retained = new ByteArrayOutputStream((int) Math.min(maximum, 64 * 1_024));
        byte[] buffer = new byte[16 * 1_024];
        long observed = 0;
        int read;
        try (input) {
            while ((read = input.read(buffer)) >= 0) {
                if (read == 0) {
                    continue;
                }
                observed += read;
                int remaining = (int) Math.min(Integer.MAX_VALUE, maximum - retained.size());
                if (remaining > 0) {
                    retained.write(buffer, 0, Math.min(read, remaining));
                }
            }
        }
        return new Captured(retained.toByteArray(), observed > maximum);
    }

    private static boolean terminate(Process process, Set<ProcessHandle> owned) {
        boolean interrupted = Thread.interrupted();
        try {
            rememberDescendants(owned);
            owned.forEach(ProcessHandle::destroy);
            try {
                process.waitFor(200, TimeUnit.MILLISECONDS);
            } catch (InterruptedException failure) {
                interrupted = true;
            }
            // Keep the original handles: descendants can outlive and be reparented away from Git.
            rememberDescendants(owned);
            owned.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            for (ProcessHandle handle : owned) {
                while (handle.isAlive()) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        return false;
                    }
                    try {
                        handle.onExit().get(remaining, TimeUnit.NANOSECONDS);
                    } catch (InterruptedException failure) {
                        interrupted = true;
                    } catch (Exception failure) {
                        return false;
                    }
                }
            }
            return true;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static boolean awaitReaders(ExecutorService readers) {
        boolean interrupted = Thread.interrupted();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        try {
            while (!readers.isTerminated()) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return false;
                }
                try {
                    return readers.awaitTermination(remaining, TimeUnit.NANOSECONDS);
                } catch (InterruptedException failure) {
                    interrupted = true;
                }
            }
            return true;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private record Captured(byte[] bytes, boolean truncated) {
        private String text() {
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    record GitResult(int exitCode, byte[] bytes, String stderr, boolean started) {
        private static GitResult failed(String stderr) {
            return new GitResult(-1, new byte[0], stderr, true);
        }

        private static GitResult notStarted(String stderr) {
            return new GitResult(-1, new byte[0], stderr, false);
        }

        private GitResult uncertain(String reason) {
            return new GitResult(-1, new byte[0], (exitCode < 0 ? stderr + "; " : "") + reason, started);
        }

        boolean knownFailure() {
            return !started || exitCode > 0;
        }

        boolean rejectedRef(String remoteRef) {
            if (!knownFailure() || !started) {
                return false;
            }
            return text().lines().anyMatch(line -> {
                String[] fields = line.split("\t", -1);
                return fields.length == 3 && fields[0].equals("!") && fields[1].endsWith(":" + remoteRef)
                        && (fields[2].startsWith("[rejected]") || fields[2].startsWith("[remote rejected]"));
            });
        }

        boolean success() {
            return exitCode == 0;
        }

        String text() {
            return new String(bytes, StandardCharsets.UTF_8);
        }

        boolean bytesEmpty() {
            return bytes.length == 0;
        }
    }
}
