package io.github.ohyusu.longo.code.execution;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real OCI-engine evidence. Set compileflow.test.oci.runtime, image and platform;
 * the image must contain /bin/sh, setsid and sleep. No fake runtime is accepted.
 */
class OciExecutionDomainIT {
    @TempDir
    Path temporary;

    @Test
    void reopenedRecoverableWorkspaceKeepsTheOriginalDiffAndCommandEvidence() throws Exception {
        requireEngine();
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Path artifacts = temporary.resolve("artifacts");
        Files.writeString(root.resolve("source.txt"), "before\n");
        try (CodeWorkspace workspace = recoverableWorkspace(root, artifacts, false)) {
            var command = workspace
                .tools()
                .stream()
                .filter(tool -> tool.spec().name().equals("run_command"))
                .findFirst()
                .orElseThrow();
            ToolResult result = command
                .handler()
                .execute(new ToolInvocation(RunId.of("persistent"), TurnId.of("turn"), ToolCallId.of("write"),
                                "run_command",
                                ToolInput.json(CodeJson.write(Map.of("argv",
                                        List.of("/bin/sh", "-c", "printf 'after\\n' > source.txt")))), Map.of()),
                        new ToolExecutionContext(Instant.now().plusSeconds(30), () -> false))
                .toCompletableFuture()
                .join();
            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(workspace.productSnapshot().commands()).hasSize(1);
        }
        try (CodeWorkspace reopened = recoverableWorkspace(root, artifacts, true)) {
            assertThat(reopened.openingDisplayTexts(List.of("source.txt"))).containsEntry("source.txt", "before\n");
            assertThat(reopened.productSnapshot().changedFiles()).containsEntry("source.txt",
                    CodeDigests.sha256("after\n"));
            assertThat(reopened.productSnapshot().commands()).hasSize(1);
            assertThat(reopened.openingFileStates(List.of("source.txt")))
                .containsEntry("source.txt", CodeDigests.sha256("before\n"));
        }
    }

    @Test
    void rapidRootExitReclaimsSetsidReparentedChildWithRedirectedOutput() throws Exception {
        requireEngine();
        CommandRunner runner = runner(temporary);
        runner.requireRecoverableExecutionDomain();
        Path workspace = temporary.resolve("workspace");
        String script =
                """
                setsid /bin/sh -c 'printf ready > detached-ready; sleep 2; printf escaped > late-write' \
                    </dev/null >/dev/null 2>&1 &
                while [ ! -f detached-ready ]; do :; done
                exit 0
                """;
        CommandRunner.CommandOccurrence occurrence =
                runner.dispatch(List.of("/bin/sh", "-c", script), workspace, Map.of());
        Process process = occurrence.process();
        try {
            process.getOutputStream().close();
            assertThat(process.waitFor(20, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).isZero();
            assertThat(workspace.resolve("detached-ready")).hasContent("ready");
            assertThat(occurrence.backendCleanupVerified()).isTrue();
            Thread.sleep(2_300);
            assertThat(workspace.resolve("late-write")).doesNotExist();
            assertNoDomains(temporary);
        } finally {
            process.destroyForcibly();
            runner.recoverExecutionDomains();
        }
    }

    @Test
    void killedHostIsRecoveredByPersistedContainerIdBeforeWorkspaceReuse() throws Exception {
        requireEngine();
        Process host = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dcompileflow.test.oci.runtime=" + System.getProperty("compileflow.test.oci.runtime"),
                "-Dcompileflow.test.oci.image=" + System.getProperty("compileflow.test.oci.image"),
                "-Dcompileflow.test.oci.platform=" + System.getProperty("compileflow.test.oci.platform"), "-cp",
                System.getProperty("java.class.path"), OciExecutionDomainIT.class.getName(), temporary.toString())
            .redirectErrorStream(true)
            .redirectOutput(temporary.resolve("host.log").toFile())
            .start();
        CommandRunner recovered = null;
        try {
            awaitFile(temporary.resolve("host-ready"), Duration.ofSeconds(30));
            assertThat(Files.readString(temporary.resolve("host.log"))).doesNotContain("Exception");
            host.destroyForcibly();
            assertThat(host.waitFor(5, TimeUnit.SECONDS)).isTrue();
            // The daemon-owned domain remains recoverable after the JVM and its
            // local Process handles disappear.
            assertThat(domainCount(temporary)).isPositive();
            recovered = runner(temporary);
            recovered.requireRecoverableExecutionDomain();
            recovered.recoverExecutionDomains();
            assertNoDomains(temporary);
            Path heartbeat = temporary.resolve("workspace/heartbeat");
            String settled = Files.readString(heartbeat);
            Thread.sleep(600);
            assertThat(heartbeat).hasContent(settled);
        } finally {
            host.destroyForcibly();
            if (recovered != null) {
                recovered.recoverExecutionDomains();
            } else if (Files.isDirectory(temporary.resolve("control"))) {
                runner(temporary).recoverExecutionDomains();
            }
        }
    }

    public static void main(String[] arguments) throws Exception {
        Path root = Path.of(arguments[0]);
        CommandRunner runner = runner(root);
        runner.requireRecoverableExecutionDomain();
        runner.dispatch(List.of("/bin/sh", "-c",
                        """
                setsid /bin/sh -c 'while :; do printf x >> heartbeat; sleep 0.1; done' \
                    </dev/null >/dev/null 2>&1 &
                while :; do sleep 1; done
                """),
                root.resolve("workspace"), Map.of());
        awaitFile(root.resolve("workspace/heartbeat"), Duration.ofSeconds(15));
        Files.writeString(root.resolve("host-ready"), "ready");
        Thread.sleep(60_000);
    }

    private static CommandRunner runner(Path root) throws Exception {
        Path workspace = Files.createDirectories(root.resolve("workspace"));
        Path home = Files.createDirectories(root.resolve("home"));
        Path temporary = Files.createDirectories(root.resolve("temporary"));
        Path control = Files.createDirectories(root.resolve("control"));
        return CommandRunner.oci(Path.of(System.getProperty("compileflow.test.oci.runtime")),
                System.getProperty("compileflow.test.oci.image"), System.getProperty("compileflow.test.oci.platform"),
                "/workspace", workspace, home, temporary, control);
    }

    private static CodeWorkspace recoverableWorkspace(Path workspace, Path artifacts, boolean restoring)
            throws Exception {
        return CodeWorkspace
            .builder(workspace)
            .artifactDirectory(artifacts)
            .enableShell()
            .recoverableExecution(restoring)
            .isolateCommandsInContainer(Path.of(System.getProperty("compileflow.test.oci.runtime")),
                    System.getProperty("compileflow.test.oci.image"),
                    System.getProperty("compileflow.test.oci.platform"))
            .build();
    }

    private static long domainCount(Path root) throws Exception {
        try (var files = Files.list(root.resolve("control"))) {
            return files
                .filter(path -> path.getFileName().toString().endsWith(".domain"))
                .count();
        }
    }

    private static void assertNoDomains(Path root) throws Exception {
        assertThat(domainCount(root)).isZero();
    }

    private static void awaitFile(Path path, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!Files.isRegularFile(path) && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(path).isRegularFile();
    }

    private static void requireEngine() {
        Assumptions.assumeTrue(System.getProperty("compileflow.test.oci.runtime") != null,
                "Explicit real OCI runtime is required for this integration test");
        assertThat(System.getProperty("compileflow.test.oci.image")).contains("@sha256:");
        assertThat(System.getProperty("compileflow.test.oci.platform")).startsWith("linux/");
    }
}
