package io.github.ohyusu.longo.code.execution;

import java.util.Locale;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Security boundary shared by every Product-owned automatic Git subprocess.
 *
 * <p>Repository-configured Git filters are executable code. Product automation
 * rejects them instead of silently changing checkout/staging semantics or
 * executing repository-selected commands. Interactive user terminals remain a
 * separate, explicit execution boundary.</p>
 */
public final class GitProcessBoundary {
    private static final Duration INSPECTION_TIMEOUT = Duration.ofSeconds(15);
    private static final int MAX_CONFIGURATION_BYTES = 64 * 1_024;
    private static final Set<String> RETAINED_ENVIRONMENT = Set.of("PATH", "Path", "PATHEXT", "SystemRoot", "SYSTEMROOT",
            "COMSPEC", "HOME", "USERPROFILE", "HOMEDRIVE", "HOMEPATH", "XDG_CONFIG_HOME", "USER", "LOGNAME", "EMAIL",
            "TMPDIR", "TMP", "TEMP", "LANG", "TZ");

    private GitProcessBoundary() {
    }

    /**
     * Replaces the inherited process environment with the minimum Git needs.
     * Provider credentials, agent state, SSH agents and arbitrary configuration
     * injection cannot cross this boundary.
     *
     * @param builder exact Git process builder
     */
    public static void isolate(ProcessBuilder builder) {
        Objects.requireNonNull(builder, "builder");
        Map<String, String> inherited = Map.copyOf(builder.environment());
        builder.environment().clear();
        RETAINED_ENVIRONMENT.forEach(name -> {
            String value = inherited.get(name);
            if (value != null && !value.isBlank()) {
                builder.environment().put(name, value);
            }
        });
        inherited.forEach((name, value) -> {
            if (name.startsWith("LC_") && value != null && !value.isBlank()) {
                builder.environment().put(name, value);
            }
        });
        builder.environment().put("GIT_ATTR_NOSYSTEM", "1");
        builder.environment().put("GIT_CONFIG_COUNT", "4");
        builder.environment().put("GIT_CONFIG_KEY_0", "core.fsmonitor");
        builder.environment().put("GIT_CONFIG_VALUE_0", "");
        builder.environment().put("GIT_CONFIG_KEY_1", "core.hooksPath");
        builder.environment().put("GIT_CONFIG_VALUE_1", isWindows() ? "NUL" : "/dev/null");
        builder.environment().put("GIT_CONFIG_KEY_2", "diff.external");
        builder.environment().put("GIT_CONFIG_VALUE_2", "");
        builder.environment().put("GIT_CONFIG_KEY_3", "core.pager");
        builder.environment().put("GIT_CONFIG_VALUE_3", "cat");
        builder.environment().put("GIT_LFS_SKIP_SMUDGE", "1");
        builder.environment().put("GIT_PAGER", "cat");
        builder.environment().put("GIT_TERMINAL_PROMPT", "0");
        builder.environment().put("LC_ALL", "C");
    }

    /**
     * Fails before any worktree inspection when repository or worktree configuration,
     * including its includes, contains a clean, smudge or long-running process filter.
     *
     * @param repository repository whose effective configuration is inspected
     */
    public static void requireNoExecutableFilters(Path repository) {
        Objects.requireNonNull(repository, "repository");
        List<String> command = List.of("git", "-C", repository.toString(), "config", "--includes", "--null",
                "--show-scope", "--name-only", "--get-regexp", "^filter\\..*\\.(clean|smudge|process|required)$");
        Process process = null;
        ExecutorService reader = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "compileflow-git-configuration-inspection");
            thread.setDaemon(true);
            return thread;
        });
        try {
            ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
            isolate(builder);
            process = builder.start();
            process.getOutputStream().close();
            Process running = process;
            Future<Captured> captured = reader.submit(() -> drain(running.getInputStream()));
            if (!process.waitFor(INSPECTION_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                terminate(process);
                throw new IllegalStateException("Git filter configuration inspection timed out");
            }
            Captured output = captured.get(1, TimeUnit.SECONDS);
            if (output.truncated()) {
                throw new IllegalStateException("Git filter configuration exceeded the inspection bound");
            }
            int exitCode = process.exitValue();
            if (exitCode == 1 && output.bytes().length == 0) {
                return;
            }
            if (exitCode != 0) {
                throw new IllegalStateException("Git filter configuration could not be inspected");
            }
            // Git owns include expansion and the effective repository/worktree scope.
            // --local alone omits config.worktree; NUL framing keeps subsection text opaque.
            String[] fields = new String(output.bytes(), StandardCharsets.UTF_8).split("\\x00", -1);
            if (fields.length < 3 || fields.length % 2 != 1 || !fields[fields.length - 1].isEmpty()) {
                throw new IllegalStateException("Git filter configuration scopes could not be inspected");
            }
            for (int index = 0; index < fields.length - 1; index += 2) {
                String scope = fields[index];
                if (fields[index + 1].isEmpty()
                        || !Set.of("system", "global", "local", "worktree", "command").contains(scope)) {
                    throw new IllegalStateException("Git filter configuration scopes could not be inspected");
                }
                if (scope.equals("local") || scope.equals("worktree")) {
                    throw new IllegalStateException(
                            "Product automation does not support repository-configured Git filters because they are executable code");
                }
            }
        } catch (IOException failure) {
            if (process != null) {
                terminate(process);
            }
            throw new IllegalStateException("Git filter configuration could not be inspected", failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            if (process != null) {
                terminate(process);
            }
            throw new IllegalStateException("Git filter configuration inspection was interrupted", interrupted);
        } catch (ExecutionException | TimeoutException failure) {
            if (process != null) {
                terminate(process);
            }
            throw new IllegalStateException("Git filter configuration output could not be captured", failure);
        } finally {
            reader.shutdownNow();
        }
    }

    private static Captured drain(InputStream input) throws IOException {
        ByteArrayOutputStream retained = new ByteArrayOutputStream(MAX_CONFIGURATION_BYTES);
        byte[] buffer = new byte[8_192];
        boolean truncated = false;
        int read;
        while ((read = input.read(buffer)) >= 0) {
            int writable = Math.min(read, MAX_CONFIGURATION_BYTES - retained.size());
            if (writable > 0) {
                retained.write(buffer, 0, writable);
            }
            truncated |= writable < read;
        }
        return new Captured(retained.toByteArray(), truncated);
    }

    private static void terminate(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private record Captured(byte[] bytes, boolean truncated) {}

    /**
     * Returns the only Product-owned Git environment override accepted after
     * isolation. The value is a private temporary index, not inherited input.
     *
     * @param environment requested command-local overrides
     */
    public static void applyInternalOverrides(ProcessBuilder builder, Map<String, String> environment) {
        Objects.requireNonNull(builder, "builder");
        Map<String, String> exact = Map.copyOf(Objects.requireNonNull(environment, "environment"));
        if (!exact.keySet().stream().allMatch("GIT_INDEX_FILE"::equals)) {
            throw new IllegalArgumentException("Automatic Git accepts only its private index override");
        }
        exact.forEach(builder.environment()::put);
    }
}
