package io.github.ohyusu.longo.code.execution;

import java.io.IOException;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.code.workspace.CodeWorkspaceTest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalSandboxCommandRunnerTest {
    @TempDir
    Path temporary;

    @Test
    void javaCommandsUsePrivateTemporaryAndPreferenceDirectoriesThroughSandbox() throws Exception {
        assumeBackendAvailable();
        Path root = Files.createDirectory(temporary.resolve("java-workspace"));
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(temporary.resolve("java artifacts with spaces"))
            .isolateCommandsLocally()
            .build()) {
            Tool tool = workspace.tools().stream()
                .filter(candidate -> candidate.spec().name().equals("run_command"))
                .findFirst().orElseThrow();
            List<String> command = List.of(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("java.class.path"),
                    CodeWorkspaceTest.CommandFixture.class.getName(),
                    "private-java-directories",
                    workspace.executionTemporaryDirectory().toString(),
                    workspace.executionHome().toString());
            ToolInvocation invocation = new ToolInvocation(RunId.of("run"), TurnId.of("turn"),
                    ToolCallId.of("call"), tool.spec().name(),
                    ToolInput.json(CodeJson.write(Map.of("argv", command, "timeoutSeconds", 10))), Map.of());

            ToolResult result = tool.handler()
                .execute(invocation, new ToolExecutionContext(Instant.now().plusSeconds(30), () -> false))
                .toCompletableFuture().join();

            assertThat(result.outcome()).as("command result (%s): %s", result.errorCode(),
                    result.structuredJson().orElseGet(result::requireTextOnly))
                .isEqualTo(ToolResult.Outcome.SUCCEEDED);
            var output = JsonMapper.builder().build().readTree(result.structuredJson().orElseThrow());
            assertThat(output.get("exitCode").intValue()).isZero();
            assertThat(output.get("stdout").get("content").stringValue())
                .isEqualTo("PRIVATE_JAVA_DIRECTORIES_OK\n");
        }
    }

    @Test
    void permitsWorkspaceWritesWhileDenyingOutsideAndRepositoryMetadataWrites() throws Exception {
        assumeBackendAvailable();
        Path workspaceRoot = Files.createDirectory(temporary.resolve("workspace"));
        Path git = Files.createDirectory(workspaceRoot.resolve(".git"));
        Path gitConfig = Files.writeString(git.resolve("config"), "original", StandardCharsets.UTF_8);
        Path artifacts = Files.createDirectory(temporary.resolve("artifacts"));
        Path outside = temporary.resolve("outside.txt");

        try (CodeWorkspace workspace =
                CodeWorkspace.builder(workspaceRoot).artifactDirectory(artifacts).isolateCommandsLocally().build()) {
            CommandRunner runner = workspace.commandRunner();

            assertThat(run(runner, workspaceRoot, "printf allowed > inside.txt")).isZero();
            assertThat(workspaceRoot.resolve("inside.txt")).hasContent("allowed");

            assertThat(run(runner, workspaceRoot, "printf denied > '" + outside + "'")).isNotZero();
            assertThat(outside).doesNotExist();

            assertThat(run(runner, workspaceRoot, "printf changed > .git/config")).isNotZero();
            assertThat(gitConfig).hasContent("original");

            assertThat(runner.configuredEvidence())
                .containsEntry("mechanism", "LOCAL_OS_SANDBOX")
                .containsEntry("networkEnforcement", "DENY")
                .containsEntry("descendantsConfined", "TRUE");
            assertThat(runner.fingerprint()).startsWith("local-os-sandbox-v2:");
        }
    }

    @Test
    void deniesLoopbackNetworkForDescendants() throws Exception {
        assumeBackendAvailable();
        requireOrSkip(Files.isExecutable(Path.of("/usr/bin/nc")), "loopback probe executable");
        Path workspaceRoot = Files.createDirectory(temporary.resolve("network-workspace"));
        Path artifacts = Files.createDirectory(temporary.resolve("network-artifacts"));
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
                CodeWorkspace workspace =
                CodeWorkspace.builder(workspaceRoot).artifactDirectory(artifacts).isolateCommandsLocally().build()) {
            // Keep the parent shell alive so the network attempt is made by its descendant.
            String probe = "/usr/bin/nc -z -w 2 127.0.0.1 " + server.getLocalPort() + "; status=$?; exit \"$status\"";
            assertThat(run(CommandRunner.unconfinedHost(), workspaceRoot, probe)).isZero();
            server.setSoTimeout(2000);
            server.accept().close();
            int exit = run(workspace.commandRunner(), workspaceRoot, probe);
            assertThat(exit).isNotZero();
        }
    }

    @Test
    void deniesWritesThroughWorkspaceSymlinkToOutside() throws Exception {
        assumeBackendAvailable();
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Path outside = Files.createDirectory(temporary.resolve("outside"));
        Path original = Files.writeString(outside.resolve("existing.txt"), "original");
        Files.createSymbolicLink(root.resolve("linked"), outside);
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(temporary.resolve("artifacts"))
            .isolateCommandsLocally()
            .build()) {
            assertThat(run(workspace.commandRunner(), root, "printf changed > linked/existing.txt")).isNotZero();
            assertThat(run(workspace.commandRunner(), root, "printf added > linked/new.txt")).isNotZero();
            assertThat(original).hasContent("original");
            assertThat(outside.resolve("new.txt")).doesNotExist();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {".git", ".codex"})
    void deniesRenamingOrReplacingProtectedMetadata(String name) throws Exception {
        assumeBackendAvailable();
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Path metadata = Files.createDirectory(root.resolve(name));
        Path original = Files.writeString(metadata.resolve("config"), "original");
        Files.writeString(root.resolve("replacement"), "changed");
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(temporary.resolve("artifacts"))
            .isolateCommandsLocally()
            .build()) {
            assertThat(run(workspace.commandRunner(), root, "mv " + name + " renamed")).isNotZero();
            assertThat(run(workspace.commandRunner(), root, "mv replacement " + name + "/config")).isNotZero();
            assertThat(original).hasContent("original");
            assertThat(root.resolve("renamed")).doesNotExist();
        }
    }

    @Test
    void protectsWorktreeGitPointerFile() throws Exception {
        assumeBackendAvailable();
        Path root = Files.createDirectory(temporary.resolve("worktree"));
        Path pointer = Files.writeString(root.resolve(".git"), "gitdir: ../repository/.git/worktrees/task\n");
        Files.writeString(root.resolve("replacement"), "gitdir: attacker\n");
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(temporary.resolve("artifacts"))
            .isolateCommandsLocally()
            .build()) {
            assertThat(run(workspace.commandRunner(), root, "printf changed > .git")).isNotZero();
            assertThat(run(workspace.commandRunner(), root, "mv replacement .git")).isNotZero();
            assertThat(pointer).hasContent("gitdir: ../repository/.git/worktrees/task\n");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {".git", ".codex"})
    void protectsMetadataSymlinkTargetInsideWorkspaceOrFailsBeforeDispatch(String name) throws Exception {
        requireSandboxLauncher();
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Path target = Files.createDirectories(root.resolve("metadata/nested"));
        Path original = Files.writeString(target.resolve("config"), "original");
        Files.createSymbolicLink(root.resolve(name), target);
        if (isLinux()) {
            assertThatThrownBy(() -> CodeWorkspace
                .builder(root)
                .artifactDirectory(temporary.resolve("artifacts"))
                .isolateCommandsLocally()
                .build())
                .isInstanceOf(IOException.class)
                .hasMessageContaining("cannot safely protect symbolic repository metadata")
                .hasMessageContaining(name);
            assertThat(original).hasContent("original");
            assertThat(root.resolve("ordinary.txt")).doesNotExist();
            return;
        }
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(temporary.resolve("artifacts"))
            .isolateCommandsLocally()
            .build()) {
            assertThat(run(workspace.commandRunner(), root, "printf changed > " + name + "/config")).isNotZero();
            assertThat(run(workspace.commandRunner(), root, "printf changed > metadata/nested/config")).isNotZero();
            assertThat(run(workspace.commandRunner(), root, "mv metadata moved")).isNotZero();
            assertThat(run(workspace.commandRunner(), root, "mv " + name + " link-moved")).isNotZero();
            assertThat(run(workspace.commandRunner(), root, "printf allowed > ordinary.txt")).isZero();
            assertThat(original).hasContent("original");
        }
    }

    @Test
    void rejectsLinuxMetadataSymlinkCreatedAfterSandboxConstruction() throws Exception {
        Assumptions.assumeTrue(isLinux());
        requireSandboxLauncher();
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Path target = Files.createDirectories(root.resolve("metadata/nested"));
        Path original = Files.writeString(target.resolve("config"), "original");
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(temporary.resolve("artifacts"))
            .isolateCommandsLocally()
            .build()) {
            Files.createSymbolicLink(root.resolve(".git"), target);
            assertThatThrownBy(() -> run(workspace.commandRunner(), root, "printf dispatched > marker"))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("cannot safely protect symbolic repository metadata")
                .hasMessageContaining(".git");
            assertThat(original).hasContent("original");
            assertThat(root.resolve("marker")).doesNotExist();
        }
    }

    @Test
    void failsBeforeDispatchWhenMacMetadataSymlinkCannotBeResolved() throws Exception {
        Assumptions.assumeTrue(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac"));
        requireSandboxLauncher();
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Files.createSymbolicLink(root.resolve(".git"), root.resolve("missing"));
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(temporary.resolve("artifacts"))
            .isolateCommandsLocally()
            .build()) {
            assertThatThrownBy(() -> run(workspace.commandRunner(), root, "printf dispatched > marker"))
                .isInstanceOf(IOException.class);
            assertThat(root.resolve("marker")).doesNotExist();
        }
    }

    private static int run(CommandRunner runner, Path cwd, String script) throws Exception {
        CommandRunner.CommandOccurrence occurrence = runner.dispatch(List.of("/bin/sh", "-c", script), cwd,
                Map.of("PATH", "/usr/bin:/bin", "HOME", cwd.toString(), "TMPDIR", cwd.toString()));
        Process process = occurrence.process();
        try {
            process.getOutputStream().close();
            // These probes produce only short diagnostics. Bound the wait before reading pipes,
            // otherwise a stuck sandbox launcher can hang the test before its timeout assertion.
            assertThat(process.waitFor(10, TimeUnit.SECONDS)).as("sandbox probe completed").isTrue();
            return process.exitValue();
        } finally {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            if (process.isAlive()) {
                process.destroyForcibly();
            }
            process.getInputStream().close();
            process.getErrorStream().close();
        }
    }

    private static void assumeBackendAvailable() throws IOException, InterruptedException {
        Path launcher = requireSandboxLauncher();
        if (!isLinux()) {
            return;
        }
        // A container may install bubblewrap while denying the socket it needs for an isolated network.
        // Probe the host independently so a failing Longo command can never cause a test to skip.
        ProcessBuilder builder = new ProcessBuilder(launcher.toString(), "--unshare-net", "--ro-bind", "/", "/",
                "--", "/bin/true");
        builder.environment().clear();
        builder.environment().put("LC_ALL", "C");
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        Process probe = builder.start();
        try (var diagnostics = probe.getErrorStream()) {
            assertThat(probe.waitFor(10, TimeUnit.SECONDS)).as("bubblewrap network probe completed").isTrue();
            int exit = probe.exitValue();
            String error = new String(diagnostics.readAllBytes(), StandardCharsets.UTF_8).strip();
            if (exit == 1 && error.equals(
                    "bwrap: loopback: Failed to create NETLINK_ROUTE socket: Operation not permitted")) {
                requireOrSkip(false, error);
            }
            assertThat(exit).as("bubblewrap network probe: %s", error).isZero();
        } finally {
            probe.destroyForcibly();
        }
    }

    private static Path requireSandboxLauncher() {
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac")) {
            Path launcher = Path.of("/usr/bin/sandbox-exec");
            requireOrSkip(Files.isExecutable(launcher), "macOS Seatbelt launcher");
            return launcher;
        }
        Path launcher = Path.of("/usr/bin/bwrap");
        if (!Files.isExecutable(launcher)) {
            launcher = Path.of("/bin/bwrap");
        }
        requireOrSkip(isLinux() && Files.isExecutable(launcher), "Linux bubblewrap launcher");
        return launcher;
    }

    private static boolean isLinux() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");
    }

    private static void requireOrSkip(boolean available, String capability) {
        if (Boolean.getBoolean("longo.test.requireLocalSandbox")) {
            assertThat(available).as("Required platform evidence: %s", capability).isTrue();
        }
        Assumptions.assumeTrue(available, capability);
    }
}
