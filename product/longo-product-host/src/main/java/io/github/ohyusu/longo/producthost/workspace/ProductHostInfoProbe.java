package io.github.ohyusu.longo.producthost.workspace;

import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import io.github.ohyusu.longo.producthost.configuration.ProductModelCatalog;
import io.github.ohyusu.longo.code.execution.GitProcessBoundary;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Bounded read-only Product metadata captured from one canonical workspace.
 */
public final class ProductHostInfoProbe {
    private static final int MAX_GIT_OUTPUT_BYTES = 16 * 1_024;
    private static final Duration GIT_TIMEOUT = Duration.ofSeconds(2);

    private ProductHostInfoProbe() {
    }

    public static AppProtocol.ProductHostInfo capture(Path workspace, ProductModelProfile modelProfile,
            ProductModelCatalog modelCatalog) {
        GitResult rootResult = git(workspace, "rev-parse", "--show-toplevel");
        boolean repository = rootResult.success() && !rootResult.output().isBlank();
        String repositoryRoot = repository ? safeDisplay(rootResult.output().strip(), 8_192) : "";
        String workspacePath = safeDisplay(workspace.toString(), 8_192);
        String workspaceName = repository ? finalName(repositoryRoot) : finalName(workspacePath);

        String branch = "";
        boolean dirtyKnown = false;
        boolean dirty = false;
        if (repository) {
            GitResult branchResult = git(workspace, "symbolic-ref", "--quiet", "--short", "HEAD");
            if (branchResult.success() && !branchResult.output().isBlank()) {
                branch = safeDisplay(branchResult.output().strip(), 512);
            } else {
                GitResult head = git(workspace, "rev-parse", "--short=12", "HEAD");
                if (head.success() && !head.output().isBlank()) {
                    branch = "detached@" + safeDisplay(head.output().strip(), 32);
                }
            }
            try {
                GitProcessBoundary.requireNoExecutableFilters(workspace);
                GitResult status = git(workspace, "status", "--porcelain=v1", "--untracked-files=normal");
                dirtyKnown = status.success();
                dirty = dirtyKnown && status.outputSeen();
            } catch (IllegalStateException unsafe) {
                dirtyKnown = false;
                dirty = false;
            }
        }

        return new AppProtocol.ProductHostInfo(true, workspaceName, workspacePath, repository, repositoryRoot, branch,
                dirtyKnown, dirty, modelProfile.providerId(), modelProfile.model(), modelProfile.reasoningEffort(),
                modelCatalog.defaultProfileId(), modelCatalog.protocolOptions());
    }

    private static String finalName(String path) {
        try {
            Path value = Path.of(path);
            Path name = value.getFileName();
            return safeDisplay(name == null ? value.toString() : name.toString(), 512);
        } catch (RuntimeException invalid) {
            return safeDisplay(path, 512);
        }
    }

    private static String safeDisplay(String value, int maximum) {
        StringBuilder result = new StringBuilder(Math.min(value.length(), maximum));
        for (int offset = 0; offset < value.length() && result.length() < maximum; ) {
            int codePoint = value.codePointAt(offset);
            offset += Character.charCount(codePoint);
            int type = Character.getType(codePoint);
            boolean unsafe = Character.isISOControl(codePoint) || type == Character.FORMAT
                    || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR;
            String text = unsafe ? "�" : new String(Character.toChars(codePoint));
            if (result.length() + text.length() > maximum) {
                break;
            }
            result.append(text);
        }
        return result.toString().trim();
    }

    private static GitResult git(Path workspace, String... arguments) {
        List<String> command = new ArrayList<>(arguments.length + 5);
        command.add("git");
        command.add("-c");
        command.add("core.fsmonitor=false");
        command.add("-C");
        command.add(workspace.toString());
        command.addAll(List.of(arguments));
        Process process = null;
        ExecutorService reader = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "longo-product-host-info-probe");
            thread.setDaemon(true);
            return thread;
        });
        try {
            ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
            GitProcessBoundary.isolate(builder);
            builder.environment().put("GIT_OPTIONAL_LOCKS", "0");
            builder.environment().put("GIT_TERMINAL_PROMPT", "0");
            process = builder.start();
            Process running = process;
            Future<CapturedOutput> output = reader.submit(() -> drain(running, MAX_GIT_OUTPUT_BYTES));
            if (!process.waitFor(GIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                terminate(process);
                return GitResult.failed();
            }
            CapturedOutput captured = output.get(1, TimeUnit.SECONDS);
            return new GitResult(process.exitValue(), captured.text(), captured.outputSeen());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            if (process != null) {
                terminate(process);
            }
            return GitResult.failed();
        } catch (Exception failure) {
            if (process != null) {
                terminate(process);
            }
            return GitResult.failed();
        } finally {
            reader.shutdownNow();
        }
    }

    private static CapturedOutput drain(Process process, int maximum) throws IOException {
        ByteArrayOutputStream retained = new ByteArrayOutputStream(maximum);
        byte[] buffer = new byte[4_096];
        boolean seen = false;
        int read;
        while ((read = process.getInputStream().read(buffer)) >= 0) {
            if (read == 0) {
                continue;
            }
            seen = true;
            int remaining = maximum - retained.size();
            if (remaining > 0) {
                retained.write(buffer, 0, Math.min(read, remaining));
            }
        }
        return new CapturedOutput(retained.toString(StandardCharsets.UTF_8), seen);
    }

    private static void terminate(Process process) {
        process.descendants().forEach(ProcessHandle::destroy);
        process.destroy();
        try {
            if (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    private record CapturedOutput(String text, boolean outputSeen) {}

    private record GitResult(int exitCode, String output, boolean outputSeen) {
        private static GitResult failed() {
            return new GitResult(-1, "", false);
        }

        private boolean success() {
            return exitCode == 0;
        }
    }
}
