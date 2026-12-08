package io.github.ohyusu.longo.code.execution;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Same-host operating-system sandbox for ordinary Product command execution.
 *
 * <p>The backend is selected only from fixed, trusted executable paths. macOS uses Seatbelt and
 * Linux uses bubblewrap. Both make the workspace and Product-owned execution directories writable,
 * deny network access, and confine descendants. Seatbelt denies repository control path names
 * and their resolved symbolic-link targets;
 * bubblewrap keeps existing regular repository control metadata read-only and rejects symbolic
 * metadata paths that Linux mount namespaces cannot protect without following the link.
 * Construction checks the launcher and directories. At dispatch the launcher applies the sandbox
 * policy. If the host denies sandbox setup, the command fails before the requested program runs.</p>
 *
 * <p>This is capability confinement, not a persistent cleanup receipt. Linux's
 * PID namespace and parent-death signal do not provide this implementation with
 * a restart-readable proof of completed teardown. macOS Seatbelt has no process
 * namespace. Recoverable Product tasks therefore require OCI on both platforms;
 * unsupported Windows hosts fail before dispatch.</p>
 */
final class LocalSandboxCommandRunner implements CommandRunner.Dispatcher {
    private static final Path MACOS_SANDBOX_EXEC = Path.of("/usr/bin/sandbox-exec");
    private static final List<Path> LINUX_BWRAP_PATHS = List.of(Path.of("/usr/bin/bwrap"), Path.of("/bin/bwrap"));
    private static final List<String> PROTECTED_METADATA = List.of(".git", ".codex");
    private static final String MACOS_POLICY =
            """
            (version 1)
            (deny default)
            (import "system.sb")
            (allow process-exec)
            (allow process-fork)
            (allow signal (target same-sandbox))
            (allow process-info* (target same-sandbox))
            (allow file-read*)
            (allow file-write-data (literal "/dev/null"))
            (allow file-write*
              (subpath (param "WORKSPACE"))
              (subpath (param "EXECUTION_HOME"))
              (subpath (param "EXECUTION_TEMP"))
              (subpath (param "EXECUTION_CONTROL")))
            (deny file-write-unlink
              (require-all (literal (param "WORKSPACE")) (vnode-type DIRECTORY)))
            (deny file-write* (literal (param "GIT_METADATA")))
            (deny file-write* (subpath (param "GIT_METADATA")))
            (deny file-write* (literal (param "CODEX_METADATA")))
            (deny file-write* (subpath (param "CODEX_METADATA")))
            """;
    private final Backend backend;
    private final Path launcher;
    private final Path workspace;
    private final Path executionHome;
    private final Path executionTemporaryDirectory;
    private final Path executionControlDirectory;
    private final Map<String, Object> configuredEvidence;

    static LocalSandboxCommandRunner create(Path workspace, Path executionHome, Path executionTemporaryDirectory,
            Path executionControlDirectory) throws IOException {
        Backend backend = platformBackend();
        Path launcher = switch (backend) {
            case MACOS_SEATBELT -> MACOS_SANDBOX_EXEC;
            case LINUX_BUBBLEWRAP -> LINUX_BWRAP_PATHS.stream()
                .filter(LocalSandboxCommandRunner::trustedExecutable)
                .findFirst()
                .orElseThrow(() -> new IOException(
                        "Local command sandbox is unavailable: install bubblewrap or configure the OCI boundary"));
        };
        return create(backend, launcher, workspace, executionHome, executionTemporaryDirectory, executionControlDirectory);
    }

    static Backend platformBackend() throws IOException {
        String operatingSystem = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (operatingSystem.contains("mac")) return Backend.MACOS_SEATBELT;
        if (operatingSystem.contains("linux")) return Backend.LINUX_BUBBLEWRAP;
        if (operatingSystem.startsWith("windows")) {
            throw new WindowsLocalSandboxUnavailableException();
        }
        throw new IOException(
                "Local command sandbox is unsupported on " + System.getProperty("os.name", "unknown")
                + "; configure the OCI boundary or explicitly use complete access");
    }

    private static LocalSandboxCommandRunner create(Backend backend, Path launcher, Path workspace, Path executionHome,
            Path executionTemporaryDirectory, Path executionControlDirectory) throws IOException {
        if (!trustedExecutable(launcher)) {
            throw new IOException("Trusted local sandbox launcher is unavailable: " + launcher);
        }
        Path canonicalWorkspace = canonicalDirectory(workspace, "workspace");
        if (backend == Backend.LINUX_BUBBLEWRAP) {
            requireLinuxProtectedMetadataMountable(canonicalWorkspace);
        }
        return new LocalSandboxCommandRunner(backend, launcher.toRealPath(), canonicalWorkspace,
                canonicalDirectory(executionHome, "execution home"),
                canonicalDirectory(executionTemporaryDirectory, "execution temporary directory"),
                canonicalDirectory(executionControlDirectory, "execution control directory"));
    }

    private LocalSandboxCommandRunner(Backend backend, Path launcher, Path workspace, Path executionHome,
            Path executionTemporaryDirectory, Path executionControlDirectory) {
        this.backend = Objects.requireNonNull(backend, "backend");
        this.launcher = Objects.requireNonNull(launcher, "launcher");
        this.workspace = Objects.requireNonNull(workspace, "workspace");
        this.executionHome = Objects.requireNonNull(executionHome, "executionHome");
        this.executionTemporaryDirectory = Objects.requireNonNull(executionTemporaryDirectory,
                "executionTemporaryDirectory");
        this.executionControlDirectory = Objects.requireNonNull(executionControlDirectory, "executionControlDirectory");
        this.configuredEvidence = buildConfiguredEvidence();
    }

    @Override
    public CommandRunner.CommandOccurrence dispatch(List<String> command, Path cwd, Map<String, String> environment)
            throws IOException {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(environment, "environment");
        if (command.isEmpty()) {
            throw new IOException("Command must not be empty");
        }
        Path canonicalCwd = canonicalDirectory(cwd, "command working directory");
        if (!canonicalCwd.startsWith(workspace)) {
            throw new IOException("Command working directory is outside the sandbox workspace");
        }
        List<String> sandboxed =
                backend == Backend.MACOS_SEATBELT ? macosCommand(command) : linuxCommand(command, canonicalCwd);
        ProcessBuilder builder = new ProcessBuilder(sandboxed).directory(canonicalCwd.toFile());
        builder.environment().clear();
        builder.environment().putAll(environment);
        Process process = builder.start();
        long dispatchedAtNanos = System.nanoTime();
        return new CommandRunner.CommandOccurrence(process, dispatchedAtNanos, new CommandRunner.Evidence() {
            @Override
            public Map<String, Object> snapshot() {
                Map<String, Object> result = new LinkedHashMap<>(configuredEvidence);
                result.put("launchStatus", "STARTED");
                result.put("backendCleanup", "NOT_APPLICABLE");
                return Map.copyOf(result);
            }

            @Override
            public boolean backendCleanupVerified() {
                return false;
            }
        });
    }

    @Override
    public String fingerprint() {
        return "local-os-sandbox-v2:" + backend.id + ":" + launcher + ":" + workspace;
    }

    @Override
    public Map<String, Object> configuredEvidence() {
        return configuredEvidence;
    }

    private List<String> macosCommand(List<String> command) throws IOException {
        StringBuilder policy = new StringBuilder(MACOS_POLICY);
        List<String> protectedDefinitions = new ArrayList<>();
        for (String metadata : PROTECTED_METADATA) {
            Path logical = workspace.resolve(metadata);
            if (!Files.exists(logical, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            Path resolved = logical.toRealPath();
            if (resolved.equals(logical)) {
                continue;
            }
            String parameter = "RESOLVED_METADATA_" + protectedDefinitions.size();
            protectedDefinitions.add(definition(parameter, resolved));
            policy
                .append("(deny file-write* (literal (param \"")
                .append(parameter)
                .append("\")) (subpath (param \"")
                .append(parameter)
                .append("\")))\n");
            // A writable ancestor could otherwise move the target out of its protected pathname.
            // Preserve the logical .git/.codex denies as well: resolving a link must not permit
            // replacing that link. Broken metadata links fail before dispatch via toRealPath().
            for (
                    Path ancestor = resolved.getParent();
                    ancestor != null && ancestor.startsWith(workspace) && !ancestor.equals(workspace);
                    ancestor = ancestor.getParent()) {
                String anchor = "METADATA_ANCESTOR_" + protectedDefinitions.size();
                protectedDefinitions.add(definition(anchor, ancestor));
                policy
                    .append("(deny file-write-unlink (require-all (vnode-type DIRECTORY) (literal (param \"")
                    .append(anchor)
                    .append("\"))))\n");
            }
        }
        List<String> result = new ArrayList<>();
        result.add(launcher.toString());
        result.add("-p");
        result.add(policy.toString());
        result.add(definition("WORKSPACE", workspace));
        result.add(definition("EXECUTION_HOME", executionHome));
        result.add(definition("EXECUTION_TEMP", executionTemporaryDirectory));
        result.add(definition("EXECUTION_CONTROL", executionControlDirectory));
        result.add(definition("GIT_METADATA", workspace.resolve(".git")));
        result.add(definition("CODEX_METADATA", workspace.resolve(".codex")));
        result.addAll(protectedDefinitions);
        result.add("--");
        result.addAll(command);
        return result;
    }

    private List<String> linuxCommand(List<String> command, Path cwd) throws IOException {
        requireLinuxProtectedMetadataMountable(workspace);
        List<String> result = new ArrayList<>(List.of(launcher.toString(), "--die-with-parent", "--new-session",
                "--unshare-net", "--unshare-pid", "--unshare-ipc", "--unshare-uts", "--ro-bind", "/", "/", "--dev",
                "/dev", "--proc", "/proc"));
        bindWritable(result, workspace);
        bindWritable(result, executionHome);
        bindWritable(result, executionTemporaryDirectory);
        bindWritable(result, executionControlDirectory);
        for (String metadata : PROTECTED_METADATA) {
            Path protectedPath = workspace.resolve(metadata);
            if (Files.exists(protectedPath, LinkOption.NOFOLLOW_LINKS)) {
                result.add("--ro-bind");
                result.add(protectedPath.toString());
                result.add(protectedPath.toString());
            }
        }
        result.add("--chdir");
        result.add(cwd.toString());
        result.add("--");
        result.addAll(command);
        return result;
    }

    private static void requireLinuxProtectedMetadataMountable(Path workspace) throws IOException {
        for (String metadata : PROTECTED_METADATA) {
            if (Files.isSymbolicLink(workspace.resolve(metadata))) {
                throw new IOException(
                        "Linux local sandbox cannot safely protect symbolic repository metadata: " + metadata
                        + "; replace it with a regular path or configure the OCI boundary");
            }
        }
    }

    private Map<String, Object> buildConfiguredEvidence() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("mechanism", "LOCAL_OS_SANDBOX");
        result.put("backend", backend.id);
        result.put("launcher", launcher.toString());
        result.put("boundary", "SAME_HOST_OS_ENFORCED");
        result.put("filesystemEnforcement", "WORKSPACE_AND_PRIVATE_EXECUTION_WRITE");
        result.put("networkEnforcement", "DENY");
        result.put("descendantsConfined", "TRUE");
        result.put("protectedMetadata", PROTECTED_METADATA);
        result.put("protectedMetadataEnforcement",
                backend == Backend.MACOS_SEATBELT ? "PATH_NAMES_DENIED" : "REGULAR_PATHS_READ_ONLY_SYMLINKS_REJECTED");
        return Map.copyOf(result);
    }

    private static void bindWritable(List<String> arguments, Path path) {
        arguments.add("--bind");
        arguments.add(path.toString());
        arguments.add(path.toString());
    }

    private static String definition(String name, Path value) {
        return "-D" + name + "=" + value;
    }

    private static Path canonicalDirectory(Path path, String label) throws IOException {
        Path value = Objects.requireNonNull(path, label).toRealPath();
        if (!Files.isDirectory(value)) {
            throw new IOException(label + " must be a directory: " + value);
        }
        return value;
    }

    private static boolean trustedExecutable(Path path) {
        return path.isAbsolute() && Files.isRegularFile(path) && Files.isExecutable(path);
    }

    private enum Backend {
        MACOS_SEATBELT("macos-seatbelt"),
        LINUX_BUBBLEWRAP("linux-bubblewrap");
        private final String id;

        Backend(String id) {
            this.id = id;
        }
    }
}
