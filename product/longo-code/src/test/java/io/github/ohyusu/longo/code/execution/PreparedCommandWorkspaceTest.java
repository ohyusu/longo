package io.github.ohyusu.longo.code.execution;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PreparedCommandWorkspaceTest {
    @TempDir Path temporary;

    @Test void reopensThePreparedMechanismWithoutAnotherProbeAndExecutesThroughIt() throws Exception {
        var c = configuration();
        byte[] receipt = CommandRunner.prepareOci(c, ignored -> {});
        String fingerprint = CommandRunner.openPreparedOci(c, receipt).fingerprint();
        String preparedLog = log(c);
        var builder = CodeWorkspace.builder(c.workspace()).artifactDirectory(artifacts(c))
                .preparedContainerCommands(c, receipt);
        // The Host may release its own buffer after supplying the original receipt.
        receipt[0] ^= 1;
        try (var workspace = builder.build()) {
            assertEquals(preparedLog, log(c));
            assertEquals(fingerprint, workspace.commandRunner().fingerprint());
            var invocation = new ToolInvocation(RunId.of("prepared-run"), TurnId.of("prepared-turn"),
                    ToolCallId.of("prepared-command"), "run_command",
                    ToolInput.json("{\"argv\":[\"/usr/bin/true\"]}"), Map.of());
            var result = workspace.tools().stream().filter(tool -> tool.spec().name().equals("run_command"))
                    .findFirst().orElseThrow().handler().execute(invocation,
                            new ToolExecutionContext(Instant.now().plusSeconds(20), () -> false))
                    .toCompletableFuture().join();
            assertEquals(ToolResult.Outcome.SUCCEEDED, result.outcome());
            String dispatched = log(c).substring(preparedLog.length());
            assertTrue(dispatched.contains("arg=--entrypoint=/usr/bin/true"));
            assertEquals(1, dispatched.lines().filter("arg=create"::equals).count());
            assertFalse(dispatched.contains("arg=context"));
        }
    }

    @Test void rejectsAnotherWorkspaceOrAnyOtherPrivateExecutionDirectoryBeforeCallingRuntime() throws Exception {
        var c = configuration(); byte[] receipt = CommandRunner.prepareOci(c, ignored -> {});
        String before = log(c);
        Path other = Files.createDirectory(temporary.resolve("other"));
        assertThrows(IOException.class, () -> CodeWorkspace.builder(other).artifactDirectory(artifacts(c))
                .preparedContainerCommands(c, receipt).build());
        for (int changed = 0; changed < 3; changed++) {
            var directories = new java.util.ArrayList<>(List.of(c.executionHome(), c.executionTemporaryDirectory(), c.executionControlDirectory()));
            directories.set(changed, other);
            var different = new CommandRunner.OciConfiguration(c.runtimeExecutable(), c.imageDigestReference(), c.platform(),
                    c.containerWorkspacePath(), c.workspace(), directories.get(0), directories.get(1), directories.get(2), c.resources());
            var failure = assertThrows(IOException.class, () -> CodeWorkspace.builder(c.workspace()).artifactDirectory(artifacts(c))
                    .preparedContainerCommands(different, receipt).build());
            assertTrue(failure.getMessage().contains("different workspace or artifact directory"));
        }
        assertEquals(before, log(c));
    }

    @Test void rejectsMissingOrCorruptProofWithoutProbingOrFallingBack() throws Exception {
        var c = configuration(); byte[] receipt = CommandRunner.prepareOci(c, ignored -> {});
        String before = log(c);
        assertThrows(IOException.class, () -> CodeWorkspace.builder(c.workspace())
                .preparedContainerCommands(c, receipt).build());
        byte[] corrupt = receipt.clone(); corrupt[0] = '[';
        assertThrows(IOException.class, () -> CodeWorkspace.builder(c.workspace()).artifactDirectory(artifacts(c))
                .preparedContainerCommands(c, corrupt).build());
        assertThrows(IllegalArgumentException.class, () -> CodeWorkspace.builder(c.workspace())
                .preparedContainerCommands(c, new byte[0]));
        assertEquals(before, log(c));
    }

    @Test void missingPreparedDirectoriesAreNeverRecreatedAndInvalidProofDoesNotCaptureArtifacts() throws Exception {
        var c = configuration(); byte[] receipt = CommandRunner.prepareOci(c, ignored -> {});
        String before = log(c);
        Path absent = artifacts(c).resolveSibling("absent-artifacts");
        assertThrows(IOException.class, () -> CodeWorkspace.builder(c.workspace()).artifactDirectory(absent)
                .preparedContainerCommands(c, receipt).build());
        assertFalse(Files.exists(absent));
        var missing = c.executionHome();
        Path displaced = missing.resolveSibling("original-home");
        Files.move(missing, displaced);
        try {
            assertThrows(IOException.class, () -> CodeWorkspace.builder(c.workspace()).artifactDirectory(artifacts(c))
                    .preparedContainerCommands(c, receipt).build());
            assertFalse(Files.exists(missing));
        } finally {
            Files.move(displaced, missing);
        }
        byte[] invalid = receipt.clone(); invalid[0] = '[';
        var initial = snapshot(artifacts(c));
        assertThrows(IOException.class, () -> CodeWorkspace.builder(c.workspace()).artifactDirectory(artifacts(c))
                .preparedContainerCommands(c, invalid).build());
        assertEquals(initial, snapshot(artifacts(c)));
        assertEquals(before, log(c));
    }

    private static Map<String, String> snapshot(Path directory) throws IOException {
        var result = new java.util.TreeMap<String, String>();
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.toList()) result.put(directory.relativize(path).toString(), Files.isDirectory(path)
                    ? "directory" : io.github.ohyusu.longo.code.evidence.CodeDigests.sha256(path));
        }
        return result;
    }

    @Test void aPreparedMechanismCannotBeCombinedWithAnotherBoundaryInEitherOrder() throws Exception {
        var c = configuration(); byte[] receipt = {1};
        assertThrows(IllegalStateException.class, () -> CodeWorkspace.builder(c.workspace())
                .isolateCommandsLocally().preparedContainerCommands(c, receipt));
        assertThrows(IllegalStateException.class, () -> CodeWorkspace.builder(c.workspace())
                .preparedContainerCommands(c, receipt).isolateCommandsLocally());
        assertThrows(IllegalStateException.class, () -> CodeWorkspace.builder(c.workspace())
                .isolateCommandsInContainer(c.runtimeExecutable(), c.imageDigestReference(), c.platform())
                .preparedContainerCommands(c, receipt));
        assertThrows(IllegalStateException.class, () -> CodeWorkspace.builder(c.workspace())
                .preparedContainerCommands(c, receipt)
                .isolateCommandsInContainer(c.runtimeExecutable(), c.imageDigestReference(), c.platform()));
        assertFalse(Files.exists(c.runtimeExecutable().resolveSibling("docker.log")));
    }

    private CommandRunner.OciConfiguration configuration() throws Exception {
        var support = new OciContainerCommandRunnerTest(); support.temporary = temporary;
        Path artifact = Files.createDirectory(temporary.resolve("artifacts"));
        return new CommandRunner.OciConfiguration(support.fakeDocker(), "registry.example/java-evaluator@sha256:" + "a".repeat(64),
                "linux/amd64", "/workspace", Files.createDirectory(temporary.resolve("workspace")).toRealPath(),
                Files.createDirectory(artifact.resolve("execution-home")).toRealPath(),
                Files.createDirectory(artifact.resolve("execution-tmp")).toRealPath(),
                Files.createDirectory(artifact.resolve("execution-control")).toRealPath(), new OciResourceLimits("1", "256m", 64));
    }
    private static Path artifacts(CommandRunner.OciConfiguration c) { return c.executionControlDirectory().getParent(); }
    private static String log(CommandRunner.OciConfiguration c) throws IOException {
        return Files.readString(c.runtimeExecutable().resolveSibling("docker.log"));
    }
}
