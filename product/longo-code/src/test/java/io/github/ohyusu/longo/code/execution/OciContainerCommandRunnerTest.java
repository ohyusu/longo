package io.github.ohyusu.longo.code.execution;

import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OciContainerCommandRunnerTest {
    private static final String IMAGE = "registry.example/java-evaluator@sha256:" + "a".repeat(64);
    @TempDir
    Path temporary;

    @Test
    void appliesConfiguredResourcesToCreateAndItsExecutionReceipt() throws Exception {
        Path runtime = fakeDocker();
        Path root = Files.createDirectory(temporary.resolve("resource-workspace"));
        Path artifacts = Files.createDirectory(temporary.resolve("resource-artifacts"));
        OciResourceLimits limits = new OciResourceLimits("2", "2g", 256);
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(artifacts)
            .isolateCommandsInContainer(runtime, IMAGE, "linux/amd64", "/workspace", limits)
            .build()) {
            CommandRunner.CommandOccurrence command =
                    workspace.commandRunner().dispatch(List.of("/usr/bin/true"), root, Map.of());
            assertThat(command.process().waitFor(5, TimeUnit.SECONDS)).isTrue();
            String log = Files.readString(runtime.resolveSibling("docker.log"));
            assertThat(log)
                .contains("arg=--name=longo-agent-", "arg=--cpus=2", "arg=--memory=2g", "arg=--pids-limit=256")
                .doesNotContain("arg=--cpus=4", "arg=--memory=12g", "arg=--pids-limit=1024");
            JsonNode receipt =
                    CodeJson.object(Files.readString(artifacts.resolve("execution-control/oci-resource-profile.json")));
            assertThat(receipt.get("resources").get("cpus").stringValue()).isEqualTo("2");
            assertThat(receipt.get("resources").get("memory").stringValue()).isEqualTo("2g");
            assertThat(receipt.get("resources").get("pids").intValue()).isEqualTo(256);
            assertThat(receipt.get("ociArguments").toString()).isEqualTo(
                    "[\"--pids-limit=256\",\"--memory=2g\",\"--cpus=2\"]");
            assertThat(workspace.commandRunner().configuredEvidence().get("resources"))
                .isEqualTo(Map.of("cpus", "2", "memory", "2g", "pids", 256));
        }
    }

    @Test
    void recoverableContractRejectsAnUnconfinedProcessTree() {
        assertThatThrownBy(() -> CommandRunner.unconfinedHost().requireRecoverableExecutionDomain())
            .isInstanceOf(IOException.class)
            .hasMessageContaining("configure OCI");
    }

    @Test
    void disabledDispatchStillRequiresAndRecoversTheConfiguredOciDomain() throws Exception {
        Path runtime = fakeDocker();
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Path artifacts = Files.createDirectory(temporary.resolve("artifacts"));
        List<Path> domains;
        try (CodeWorkspace original = CodeWorkspace.builder(root).artifactDirectory(artifacts)
                .isolateCommandsInContainer(runtime, IMAGE, "linux/amd64").recoverableExecution().build()) {
            CommandRunner.CommandOccurrence occurrence =
                    original.commandRunner().dispatch(List.of("/usr/bin/true"), root, Map.of());
            occurrence.process().toHandle().onExit().get(5, TimeUnit.SECONDS);
            try (var files = Files.list(artifacts.resolve("execution-control"))) {
                domains = files.filter(path -> path.toString().endsWith(".domain")).toList();
            }
            assertThat(domains).hasSize(1);
        }

        Files.writeString(runtime.resolveSibling("docker.rm-fails"), "fail cleanup");
        assertThatThrownBy(() -> CodeWorkspace.builder(root).artifactDirectory(artifacts)
                .isolateCommandsInContainer(runtime, IMAGE, "linux/amd64")
                .disableCommands().recoverableExecution(true).build())
            .isInstanceOf(IOException.class)
            .hasMessageContaining("workspace remains occupied");
        assertThat(domains.get(0)).exists();
        Files.delete(runtime.resolveSibling("docker.rm-fails"));

        try (CodeWorkspace recovered = CodeWorkspace.builder(root).artifactDirectory(artifacts)
                .isolateCommandsInContainer(runtime, IMAGE, "linux/amd64")
                .disableCommands().recoverableExecution(true).build()) {
            assertThat(domains.get(0)).doesNotExist();
            assertThat(recovered.commandRunner().recoverableExecutionDomainRequired()).isTrue();
            recovered.commandRunner().recoverExecutionDomains();
            String before = Files.readString(runtime.resolveSibling("docker.log"));
            assertThatThrownBy(() -> recovered.commandRunner().dispatch(List.of("/usr/bin/true"), root, Map.of()))
                .isInstanceOf(IOException.class)
                .hasMessage("Command execution is disabled for this workspace");
            assertThat(Files.readString(runtime.resolveSibling("docker.log"))).isEqualTo(before);
            assertThat(recovered.commandRunner().configuredEvidence()).containsEntry("mechanism", "DISABLED");
        }
    }

    @Test
    void durableIdentityPrecedesStartAndRecoveryPrecedesAnyFreshWorkspaceProbe() throws Exception {
        Path runtime = fakeDocker();
        Path workspaceRoot = Files.createDirectory(temporary.resolve("workspace"));
        Path artifacts = Files.createDirectory(temporary.resolve("artifacts"));
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(workspaceRoot)
            .artifactDirectory(artifacts)
            .isolateCommandsInContainer(runtime, IMAGE, "linux/amd64")
            .build()) {
            workspace.commandRunner().requireRecoverableExecutionDomain();
            CommandRunner.CommandOccurrence occurrence =
                    workspace.commandRunner().dispatch(List.of("/usr/bin/true"), workspaceRoot, Map.of());
            occurrence.process().toHandle().onExit().get(5, TimeUnit.SECONDS);
            List<Path> records;
            try (var files = Files.list(artifacts.resolve("execution-control"))) {
                records = files
                    .filter(path -> path.toString().endsWith(".domain"))
                    .toList();
            }
            assertThat(records).hasSize(1);
            assertThat(Files.readAllLines(records.get(0)).get(3)).isEqualTo("0".repeat(64));
            List<String> log = Files.readAllLines(runtime.resolveSibling("docker.log"));
            assertThat(log).contains("arg=create", "arg=start", "arg=" + "0".repeat(64));
            Files.writeString(runtime.resolveSibling("docker.wait-fails"), "unconfirmed exit");
            int beforeFailedWait = log.size();
            assertThat(occurrence.process().waitFor(2, TimeUnit.SECONDS)).isFalse();
            List<String> failedWaitLog = Files.readAllLines(runtime.resolveSibling("docker.log"));
            assertThat(failedWaitLog.subList(beforeFailedWait, failedWaitLog.size())).doesNotContain("arg=rm");
            assertThat(records.get(0)).exists();
            Files.delete(runtime.resolveSibling("docker.wait-fails"));
            Files.writeString(runtime.resolveSibling("docker.rm-fails"), "fail");
            int beforeRecovery = failedWaitLog.size();
            assertThatThrownBy(() -> CodeWorkspace
                .builder(workspaceRoot)
                .artifactDirectory(artifacts)
                .isolateCommandsInContainer(runtime, IMAGE, "linux/amd64")
                .build())
                .isInstanceOf(IOException.class)
                .hasMessageContaining("workspace remains occupied");
            assertThat(Files
                .readAllLines(runtime.resolveSibling("docker.log"))
                .subList(beforeRecovery, Files.readAllLines(runtime.resolveSibling("docker.log")).size()))
                .doesNotContain("arg=create");
            Files.delete(runtime.resolveSibling("docker.rm-fails"));
            try (CodeWorkspace recovered = CodeWorkspace
                .builder(workspaceRoot)
                .artifactDirectory(artifacts)
                .isolateCommandsInContainer(runtime, IMAGE, "linux/amd64")
                .build()) {
                assertThat(records.get(0)).doesNotExist();
                recovered.commandRunner().recoverExecutionDomains();
            }
        }
    }

    @Test
    void absentUnconfirmedCreateKeepsItsJournalAndNeverIssuesStart() throws Exception {
        Path runtime = fakeDocker();
        Path workspaceRoot = Files.createDirectory(temporary.resolve("workspace"));
        Path artifacts = Files.createDirectory(temporary.resolve("artifacts"));
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(workspaceRoot)
            .artifactDirectory(artifacts)
            .isolateCommandsInContainer(runtime, IMAGE, "linux/amd64")
            .build()) {
            Files.writeString(runtime.resolveSibling("docker.missing-cid"), "missing");
            Files.writeString(runtime.resolveSibling("docker.inspect-fails"), "unavailable");
            int beforeDispatch = Files.readAllLines(runtime.resolveSibling("docker.log")).size();
            assertThatThrownBy(() -> workspace
                .commandRunner()
                .dispatch(List.of("/bin/sh", "-c", "printf dispatched > forbidden"), workspaceRoot, Map.of()))
                .isInstanceOf(CommandRunner.DispatchOutcomeUnknownException.class);
            assertThat(workspaceRoot.resolve("forbidden")).doesNotExist();
            List<String> log = Files.readAllLines(runtime.resolveSibling("docker.log"));
            assertThat(log.subList(beforeDispatch, log.size())).doesNotContain("arg=start");
            assertThatThrownBy(workspace.commandRunner()::recoverExecutionDomains).isInstanceOf(IOException.class);
            try (var files = Files.list(artifacts.resolve("execution-control"))) {
                assertThat(files
                    .filter(path -> path.toString().endsWith(".domain"))
                    .count()).isEqualTo(1);
            }
            Files.delete(runtime.resolveSibling("docker.inspect-fails"));
            workspace.commandRunner().recoverExecutionDomains();
        }
    }

    @Test
    void dispatchesThroughTheFixedIsolationProfileAndCleansTheEnvironmentFile() throws Exception {
        Path runtime = fakeDocker();
        Path workspaceRoot = Files.createDirectory(temporary.resolve("workspace"));
        Path nested = Files.createDirectory(workspaceRoot.resolve("nested"));
        Path artifacts = Files.createDirectory(temporary.resolve("artifacts"));
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(workspaceRoot)
            .artifactDirectory(artifacts)
            .isolateCommandsInContainer(runtime, IMAGE, "linux/amd64")
            .build()) {
            CommandRunner runner = workspace.commandRunner();

            CommandRunner.CommandOccurrence occurrence = runner.dispatch(List.of("/bin/sh", "-c",
                            "printf 'cwd=%s\\nHOME=%s\\nMAVEN_OPTS=%s\\nJAVA_TOOL_OPTIONS=%s\\nLANG=%s\\nSAFE=%s\\nKEY=%s\\n"
                            + "GIT_OPTIONAL_LOCKS=%s\\nGIT_TERMINAL_PROMPT=%s\\nGIT_SAFE_DIRECTORY=%s:%s:%s\\n' "
                            + "\"$PWD\" \"$HOME\" \"${MAVEN_OPTS-unset}\" \"${JAVA_TOOL_OPTIONS-unset}\" "
                            + "\"${LANG-unset}\" " + "\"${SAFE-unset}\" \"${OPENAI_API_KEY-unset}\" "
                            + "\"${GIT_OPTIONAL_LOCKS-unset}\" " + "\"${GIT_TERMINAL_PROMPT-unset}\" "
                            + "\"${GIT_CONFIG_COUNT-unset}\" \"${GIT_CONFIG_KEY_0-unset}\" "
                            + "\"${GIT_CONFIG_VALUE_0-unset}\""), nested,
                    Map.of("PATH", System.getenv().getOrDefault("PATH", "/usr/bin:/bin"), "JAVA_HOME",
                            System.getProperty("java.home"), "LANG", "C.UTF-8", "SAFE", "must-not-cross", "MAVEN_OPTS",
                            "-Duser.home=/testbed", "OPENAI_API_KEY", "provider-secret"));
            Process process = occurrence.process();
            process.getOutputStream().close();
            String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            String stderr = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            int exit = process.waitFor();

            assertThat(exit).as(stderr).isZero();
            assertThat(stdout)
                .contains("cwd=" + nested.toRealPath())
                .contains("HOME=/home/longo")
                .contains("MAVEN_OPTS=-Duser.home=/home/longo")
                .contains(
                        "JAVA_TOOL_OPTIONS=-Duser.home=/home/longo"
                        + " -Djava.util.prefs.userRoot=/home/longo/.java/.userPrefs"
                        + " -Djava.util.prefs.systemRoot=/home/longo/.java/.systemPrefs"
                        + " -Djava.io.tmpdir=/tmp/compileflow")
                .contains("LANG=C.UTF-8")
                .contains("SAFE=unset")
                .contains("KEY=unset")
                .contains("GIT_OPTIONAL_LOCKS=0")
                .contains("GIT_TERMINAL_PROMPT=0")
                .contains("GIT_SAFE_DIRECTORY=1:safe.directory:/workspace")
                .doesNotContain("provider-secret", "must-not-cross", "-Duser.home=/testbed");
            assertThat(occurrence.executionEvidence())
                .containsEntry("mechanism", "OCI_CONTAINER_COMMAND")
                .containsEntry("workspaceBinding", "PROVEN")
                .containsEntry("imageCommandProbe", "PROVEN")
                .containsEntry("imageCommands",
                        "java=/usr/bin/java,javac=/usr/bin/javac,mvn=/usr/bin/mvn,"
                        + "gradle=(missing),node=(missing),npm=(missing),bun=(missing),python=/usr/bin/python,"
                        + "python3=/usr/bin/python3,git=/usr/bin/git,which=(missing)")
                .containsEntry("filesystemBoundary",
                        "CONTAINER_ROOT_READ_ONLY_WORKSPACE_WRITE_ROOT_GIT_METADATA_READ_ONLY")
                .containsEntry("networkBoundary", "DENIED")
                .containsEntry("launchStatus", "STARTED");

            List<String> log = Files.readAllLines(runtime.resolveSibling("docker.log"));
            assertThat(log)
                .contains("arg=--pull=never")
                .contains("arg=--network=none")
                .contains("arg=--read-only")
                .contains("arg=--cap-drop=ALL")
                .contains("arg=--security-opt=no-new-privileges")
                .contains("arg=--pids-limit=1024")
                .contains("arg=--memory=12g")
                .contains("arg=--cpus=4")
                .contains("arg=--platform=linux/amd64")
                .contains("arg=--workdir=/workspace/nested")
                .contains("arg=" + IMAGE)
                .contains("ambient-openai=unset")
                .contains("ambient-docker-host=unset")
                .contains("arg=--host=unix:///var/run/fake-docker.sock");
            String environmentArgument =
                    log
                .stream()
                .filter(line -> line.startsWith("arg=--env-file="))
                .findFirst()
                .orElseThrow();
            Path environmentFile = Path.of(environmentArgument.substring("arg=--env-file=".length()));
            assertThat(environmentFile).doesNotExist();
            assertThat(environmentFile.getParent().getFileName().toString()).isEqualTo("execution-control");
            String containerIdArgument =
                    log
                .stream()
                .filter(line -> line.startsWith("arg=--cidfile="))
                .findFirst()
                .orElseThrow();
            Path containerIdFile = Path.of(containerIdArgument.substring("arg=--cidfile=".length()));
            assertThat(containerIdFile).doesNotExist();
            assertThat(containerIdFile.getParent()).isEqualTo(environmentFile.getParent());
            assertThat(log
                .stream()
                .filter(line -> line.startsWith("arg=type=bind")))
                .noneMatch(line -> line.contains(environmentFile.getParent().toString()));
            assertThat(runner.fingerprint())
                .contains("oci-command-v5")
                .contains(CodeDigests.sha256(runtime))
                .contains(IMAGE)
                .contains("linux/amd64")
                .contains("12g");
        }
    }

    @Test
    void acceptsOnlyCompleteBoundedImageCommandProbeEvidence() {
        String complete =
                "noise\n" + "compileflow-command\tjava\t/usr/bin/java\n"
                + "compileflow-command\tjavac\t/usr/bin/javac\n" + "compileflow-command\tmvn\t/usr/bin/mvn\n"
                + "compileflow-command\tgradle\t-\n" + "compileflow-command\tnode\t-\n"
                + "compileflow-command\tnpm\t-\n" + "compileflow-command\tbun\t-\n"
                + "compileflow-command\tpython\t/usr/bin/python\n" + "compileflow-command\tpython3\t/usr/bin/python3\n"
                + "compileflow-command\tgit\t/usr/bin/git\n" + "compileflow-command\twhich\t-\n";

        assertThat(OciContainerCommandRunner.parseImageCommandProbe(complete))
            .containsEntry("mvn", "/usr/bin/mvn")
            .containsEntry("which", "-")
            .hasSize(11);
        assertThat(OciContainerCommandRunner.parseImageCommandProbe(complete.replace("/usr/bin/mvn", "malicious\npath")))
            .isEmpty();
        assertThat(OciContainerCommandRunner.parseImageCommandProbe(complete.replace("compileflow-command\twhich\t-"
                + "\n", "")))
            .isEmpty();
    }

    @Test
    void exitReceiptAndNonForceRemovalArePartOfTerminationProof() throws Exception {
        Path runtime = fakeDocker();
        Path workspaceRoot = Files.createDirectory(temporary.resolve("workspace"));
        Path artifacts = Files.createDirectory(temporary.resolve("artifacts"));
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(workspaceRoot)
            .artifactDirectory(artifacts)
            .isolateCommandsInContainer(runtime, IMAGE, "linux/amd64")
            .build()) {
            Process process =
                    workspace
                .commandRunner()
                .dispatch(List.of("/bin/sh", "-c", "sleep 30"), workspaceRoot, Map.of())
                .process();
            process.getOutputStream().close();

            process.destroyForcibly();

            assertThat(process.waitFor(2, TimeUnit.SECONDS)).isTrue();
            assertThat(process.isAlive()).isFalse();
            assertThat(Files.readAllLines(runtime.resolveSibling("docker.log")))
                .anyMatch(line -> line.equals("arg=rm"))
                .anyMatch(line -> line.equals("arg=wait"));
            assertThat(Files.readAllLines(runtime.resolveSibling("docker.log"))).doesNotContain("arg=--force");
        }
    }

    @Test
    void mapsAnEvaluatorPreparedWorkspaceToExactTestbedPath() throws Exception {
        Path runtime = fakeDocker();
        Path workspaceRoot = Files.createDirectory(temporary.resolve("workspace"));
        Path nested = Files.createDirectory(workspaceRoot.resolve("module"));
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(workspaceRoot)
            .artifactDirectory(Files.createDirectory(temporary.resolve("artifacts")))
            .isolateCommandsInContainer(runtime, IMAGE, "linux/amd64", "/testbed")
            .build()) {
            Process process =
                    workspace
                .commandRunner()
                .dispatch(List.of("/usr/bin/printf", "prepared"), nested, Map.of())
                .process();
            process.getOutputStream().close();

            try {
                assertThat(process.waitFor()).isZero();
            } catch (IllegalStateException unverified) {
                String trace = "unavailable";
                try {
                    trace = Files.readAllLines(runtime.resolveSibling("docker.log")).stream()
                        .filter(line -> line.startsWith("control-")).toList().toString();
                } catch (IOException observationFailure) {
                    unverified.addSuppressed(observationFailure);
                }
                throw new AssertionError("OCI fixture control trace before failed cleanup: " + trace, unverified);
            }
            assertThat(Files.readAllLines(runtime.resolveSibling("docker.log")))
                .contains("arg=--workdir=/testbed/module")
                .anyMatch(line -> line.startsWith("arg=type=bind,") && line.contains("target=/testbed,rw"));
            assertThat(workspace.commandRunner().fingerprint()).contains("/testbed");
            assertThat(workspace.commandRunner().configuredEvidence())
                .containsEntry("workspacePath", "/testbed")
                .containsEntry("workspaceBinding", "PROVEN");
        }
    }

    @Test
    void removalFailureKeepsTheOutcomeUnsettledUntilRemovalCanBeVerified() throws Exception {
        Path runtime = fakeDocker();
        Path workspaceRoot = Files.createDirectory(temporary.resolve("workspace"));
        Path artifacts = Files.createDirectory(temporary.resolve("artifacts"));
        Path removalFailure = runtime.resolveSibling("docker.rm-fails");
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(workspaceRoot)
            .artifactDirectory(artifacts)
            .isolateCommandsInContainer(runtime, IMAGE, "linux/amd64")
            .build()) {
            Files.writeString(removalFailure, "fail\n");
            Process process = workspace
                .commandRunner()
                .dispatch(List.of("/usr/bin/printf", "finished"), workspaceRoot, Map.of())
                .process();
            process.getOutputStream().close();

            assertThat(process.waitFor(2, TimeUnit.SECONDS)).isFalse();
            assertThat(process.isAlive()).isTrue();
            assertThatThrownBy(process::exitValue)
                .isInstanceOf(IllegalThreadStateException.class)
                .hasMessageContaining("removal has not been verified");

            Files.delete(removalFailure);
            assertThat(process.waitFor(2, TimeUnit.SECONDS)).isTrue();
            assertThat(process.isAlive()).isFalse();
        }
    }

    @Test
    void commandEvidenceBindsTheContainerProfileAndImageDigest() throws Exception {
        Path runtime = fakeDocker();
        Path workspaceRoot = Files.createDirectory(temporary.resolve("workspace"));
        String secondImage = "registry.example/java-evaluator@sha256:" + "b".repeat(64);
        String firstDigest;
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(workspaceRoot)
            .artifactDirectory(Files.createDirectory(temporary.resolve("artifacts-a")))
            .isolateCommandsInContainer(runtime, IMAGE, "linux/amd64")
            .build()) {
            JsonNode result = invokeCommand(workspace);
            JsonNode execution = result.get("execution");
            JsonNode settlement = result.get("settlement");
            assertThat(execution.get("mechanism").stringValue()).isEqualTo("OCI_CONTAINER_COMMAND");
            assertThat(execution.get("workspaceBinding").stringValue()).isEqualTo("PROVEN");
            assertThat(execution.get("filesystemBoundary").stringValue())
                .isEqualTo("CONTAINER_ROOT_READ_ONLY_WORKSPACE_WRITE_ROOT_GIT_METADATA_READ_ONLY");
            assertThat(execution.get("networkBoundary").stringValue()).isEqualTo("DENIED");
            assertThat(settlement.get("cleanupProven").booleanValue()).isTrue();
            firstDigest = result.get("commandDigest").stringValue();
        }
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(workspaceRoot)
            .artifactDirectory(Files.createDirectory(temporary.resolve("artifacts-b")))
            .isolateCommandsInContainer(runtime, secondImage, "linux/amd64")
            .build()) {
            assertThat(invokeCommand(workspace).get("commandDigest").stringValue()).isNotEqualTo(firstDigest);
        }
    }

    @Test
    void workspaceBindingProofDoesNotClaimACommandOccurrence() throws Exception {
        Path runtime = fakeDocker();
        Path workspaceRoot = Files.createDirectory(temporary.resolve("workspace"));
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(workspaceRoot)
            .artifactDirectory(Files.createDirectory(temporary.resolve("artifacts")))
            .isolateCommandsInContainer(runtime, IMAGE, "linux/amd64")
            .build()) {
            assertThat(workspace.commandRunner().configuredEvidence())
                .containsEntry("workspaceBinding", "PROVEN")
                .doesNotContainKeys("launchStatus", "backendCleanup");
        }
    }

    @Test
    void invalidContainerIdentityMakesDispatchOutcomeUnknown() throws Exception {
        Path runtime = fakeDocker();
        Files.writeString(runtime.resolveSibling("docker.invalid-cid"), "invalid\n");
        Path workspaceRoot = Files.createDirectory(temporary.resolve("workspace"));
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(workspaceRoot)
            .artifactDirectory(Files.createDirectory(temporary.resolve("artifacts")))
            .isolateCommandsInContainer(runtime, IMAGE, "linux/amd64")
            .build()) {
            assertThatThrownBy(() -> workspace
                .commandRunner()
                .dispatch(List.of("/usr/bin/true"), workspaceRoot, Map.of()))
                .isInstanceOf(CommandRunner.DispatchOutcomeUnknownException.class)
                .hasMessageContaining("not durably confirmed");
        }
    }

    @Test
    void rejectsMutableImagesRelativeRuntimesAndWritableRuntimePlacement() throws Exception {
        Path workspaceRoot = Files.createDirectory(temporary.resolve("workspace"));
        Path artifacts = Files.createDirectory(temporary.resolve("artifacts"));
        Path runtime = fakeDocker();

        assertThatThrownBy(() -> CodeWorkspace
            .builder(workspaceRoot)
            .artifactDirectory(artifacts)
            .isolateCommandsInContainer(Path.of("docker"), IMAGE, "linux/amd64")
            .build())
            .isInstanceOf(IOException.class)
            .hasMessageContaining("absolute");
        assertThatThrownBy(() -> CodeWorkspace
            .builder(workspaceRoot)
            .artifactDirectory(artifacts)
            .isolateCommandsInContainer(runtime, "registry.example/java:latest", "linux/amd64")
            .build())
            .isInstanceOf(IOException.class)
            .hasMessageContaining("digest-pinned");

        Path workspaceRuntime = workspaceRoot.resolve("docker");
        Files.copy(runtime, workspaceRuntime);
        Files.setPosixFilePermissions(workspaceRuntime, executablePermissions());
        assertThatThrownBy(() -> CodeWorkspace
            .builder(workspaceRoot)
            .artifactDirectory(artifacts)
            .isolateCommandsInContainer(workspaceRuntime, IMAGE, "linux/amd64")
            .build())
            .isInstanceOf(IOException.class)
            .hasMessageContaining("outside writable container mounts");
    }

    @Test
    void rejectsRemoteDockerContextsBeforeAnyWorkloadDispatch() throws Exception {
        Path runtime = fakeDocker();
        Files.writeString(runtime.resolveSibling("docker.endpoint"), "tcp://remote.example:2376\n");
        Path workspaceRoot = Files.createDirectory(temporary.resolve("workspace"));

        assertThatThrownBy(() -> CodeWorkspace
            .builder(workspaceRoot)
            .artifactDirectory(Files.createDirectory(temporary.resolve("artifacts")))
            .isolateCommandsInContainer(runtime, IMAGE, "linux/amd64")
            .build())
            .isInstanceOf(IOException.class)
            .hasMessageContaining("host unix socket");
        assertThat(Files.readAllLines(runtime.resolveSibling("docker.log")))
            .doesNotContain("arg=create", "arg=start", "arg=run");
    }

    @Test
    void failsClosedWhenTheDaemonDoesNotExposeTheSameWorkspace() throws Exception {
        Path runtime = fakeDocker();
        Files.writeString(runtime.resolveSibling("docker.no-bind"), "split world\n");
        Path workspaceRoot = Files.createDirectory(temporary.resolve("workspace"));

        assertThatThrownBy(() -> CodeWorkspace
            .builder(workspaceRoot)
            .artifactDirectory(Files.createDirectory(temporary.resolve("artifacts")))
            .isolateCommandsInContainer(runtime, IMAGE, "linux/amd64")
            .build())
            .isInstanceOf(IOException.class)
            .hasMessageContaining("bidirectionally observable");
        try (var files = Files.list(workspaceRoot)) {
            assertThat(files).noneMatch(path -> path
                .getFileName()
                .toString()
                .startsWith(".longo-bind-proof-"));
        }
    }

    @Test
    void protectsTheWorkspaceRootGitMetadataWithAReadOnlyOverlay() throws Exception {
        Path runtime = fakeDocker();
        Path workspaceRoot = Files.createDirectory(temporary.resolve("workspace"));
        Path dotGit = Files.createDirectory(workspaceRoot.resolve(".git"));
        Files.writeString(dotGit.resolve("HEAD"), "ref: refs/heads/main\n");

        try (CodeWorkspace workspace = CodeWorkspace
            .builder(workspaceRoot)
            .artifactDirectory(Files.createDirectory(temporary.resolve("artifacts")))
            .isolateCommandsInContainer(runtime, IMAGE, "linux/amd64")
            .build()) {
            assertThat(workspace.commandRunner().configuredEvidence()).containsEntry("protectedGitMounts", 1);
            assertThat(Files.readAllLines(runtime.resolveSibling("docker.log")))
                .contains("arg=type=bind,source=" + dotGit.toRealPath() + ",target=/workspace/.git,readonly");
        }
    }

    @Test
    void acceptsOnlyPinnedLoopbackPodmanMachineConnections() throws Exception {
        Path identity = Files.writeString(temporary.resolve("podman-machine-key"), "fixture identity\n");
        Path runtime = fakePodman("ssh://core@127.0.0.1:54321/run/user/1000/podman/podman.sock", identity);
        Path workspaceRoot = Files.createDirectory(temporary.resolve("workspace"));

        try (CodeWorkspace workspace = CodeWorkspace
            .builder(workspaceRoot)
            .artifactDirectory(Files.createDirectory(temporary.resolve("artifacts")))
            .isolateCommandsInContainer(runtime, IMAGE, "linux/arm64")
            .build()) {
            assertThat(workspace.commandRunner().configuredEvidence())
                .containsEntry("runtimeFamily", "podman")
                .containsEntry("workspaceBinding", "PROVEN");
            assertThat(Files.readAllLines(runtime.resolveSibling("podman.log")))
                .contains("arg=--url=ssh://core@127.0.0.1:54321/run/user/1000/podman/podman.sock",
                        "arg=--identity=" + identity.toRealPath());
        }

        Files.writeString(runtime.resolveSibling("podman.connection"),
                "ssh://core@remote.example:22/run/user/1000/podman/podman.sock\t" + identity.toRealPath() + "\n");
        Path secondWorkspace = Files.createDirectory(temporary.resolve("remote-workspace"));
        assertThatThrownBy(() -> CodeWorkspace
            .builder(secondWorkspace)
            .artifactDirectory(Files.createDirectory(temporary.resolve("remote-artifacts")))
            .isolateCommandsInContainer(runtime, IMAGE, "linux/arm64")
            .build())
            .isInstanceOf(IOException.class)
            .hasMessageContaining("loopback Podman Machine SSH");
    }

    @Test
    void usesExplicitPodmanTransportIdentityWithoutDependingOnTheAgentHome() throws Exception {
        Path identity = Files.writeString(temporary.resolve("explicit-podman-machine-key"), "fixture identity\n");
        String endpoint = "ssh://core@127.0.0.1:54321/run/user/1000/podman/podman.sock";
        Path runtime = fakePodman(endpoint, identity);
        Files.delete(runtime.resolveSibling("podman.connection"));
        Path workspaceRoot = Files.createDirectory(temporary.resolve("workspace"));
        Path executionHome = Files.createDirectory(temporary.resolve("execution-home"));
        Path executionTemporary = Files.createDirectory(temporary.resolve("execution-tmp"));
        Path executionControl = Files.createDirectory(temporary.resolve("execution-control"));

        OciContainerCommandRunner.create(runtime, IMAGE, "linux/arm64", "/testbed", workspaceRoot, executionHome,
                executionTemporary, executionControl,
                Map.of("HOME", executionHome.toString(), "PATH", "/usr/bin:/bin", "CONTAINER_HOST", endpoint,
                        "CONTAINER_SSHKEY", identity.toRealPath().toString()));

        assertThat(Files.readAllLines(runtime.resolveSibling("podman.log")))
            .contains("arg=--url=" + endpoint, "arg=--identity=" + identity.toRealPath())
            .doesNotContain("arg=system", "arg=connection", "arg=list");
    }

    @Test
    void selectsTheExactNamedPodmanConnectionInsteadOfTheConfiguredDefault() throws Exception {
        Path identity = Files.writeString(temporary.resolve("named-podman-key"), "named fixture identity\n");
        String selected = "ssh://root@127.0.0.1:54321/run/podman/podman.sock";
        String originalDefault = "ssh://core@127.0.0.1:54321/run/user/1000/podman/podman.sock";
        Path runtime = fakePodman(originalDefault, identity);
        Files.writeString(runtime.resolveSibling("podman.named-connection"),
                selected + "\t" + identity.toRealPath() + "\n");

        namedPodmanRunner(runtime, Map.of("CONTAINER_CONNECTION", "selected-machine"));

        assertThat(Files.readAllLines(runtime.resolveSibling("podman.log")))
            .contains("arg=--url=" + selected, "arg=--identity=" + identity.toRealPath())
            .doesNotContain("arg=--url=" + originalDefault);
        assertThat(Files.readString(runtime.resolveSibling("podman.connection")))
            .isEqualTo(originalDefault + "\t" + identity.toRealPath() + "\n");
    }

    @Test
    void namedPodmanConnectionPrecedesAnExplicitHostAndItsSshKey() throws Exception {
        Path identity = Files.writeString(temporary.resolve("named-podman-key"), "named fixture identity\n");
        String selected = "ssh://root@127.0.0.1:54321/run/podman/podman.sock";
        Path runtime = fakePodman("ssh://core@127.0.0.1:54321/run/user/1000/podman/podman.sock", identity);
        Files.writeString(runtime.resolveSibling("podman.named-connection"),
                selected + "\t" + identity.toRealPath() + "\n");

        namedPodmanRunner(runtime, Map.of("CONTAINER_CONNECTION", "selected-machine",
                "CONTAINER_HOST", "ssh://core@remote.example:22/run/podman/podman.sock",
                "CONTAINER_SSHKEY", temporary.resolve("unrelated-missing-key").toString()));

        assertThat(Files.readAllLines(runtime.resolveSibling("podman.log")))
            .contains("arg=--url=" + selected, "arg=--identity=" + identity.toRealPath())
            .doesNotContain("arg=--url=ssh://core@remote.example:22/run/podman/podman.sock");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
        "missing", "duplicate", "remote", "missing-identity", "whitespace", "invalid-fields"
    })
    void invalidNamedPodmanConnectionNeverFallsBackOrDispatches(String scenario) throws Exception {
        Path identity = Files.writeString(temporary.resolve("named-podman-key"), "named fixture identity\n");
        String selected = "ssh://root@127.0.0.1:54321/run/podman/podman.sock";
        Path runtime = fakePodman("ssh://core@127.0.0.1:54321/run/user/1000/podman/podman.sock", identity);
        String row = selected + "\t" + identity.toRealPath() + "\n";
        String output = switch (scenario) {
            case "missing", "whitespace" -> "";
            case "duplicate" -> row + row;
            case "remote" -> "ssh://root@remote.example:22/run/podman/podman.sock\t" + identity.toRealPath() + "\n";
            case "missing-identity" -> selected + "\t" + temporary.resolve("missing-key") + "\n";
            case "invalid-fields" -> "unix:///tmp/selected-podman.sock\tignored\tunexpected\n";
            default -> throw new AssertionError("Unknown fixture");
        };
        Files.writeString(runtime.resolveSibling("podman.named-connection"), output);
        String name = scenario.equals("whitespace") ? " " : "selected-machine";

        assertThatThrownBy(() -> namedPodmanRunner(runtime, Map.of("CONTAINER_CONNECTION", name)))
            .isInstanceOf(IOException.class);

        assertThat(Files.readAllLines(runtime.resolveSibling("podman.log")))
            .doesNotContain("arg=create", "arg=start");
    }

    @Test
    void aNamedPodmanConnectionIsAnExactQuotedTemplateLiteral() throws Exception {
        Path identity = Files.writeString(temporary.resolve("named-podman-key"), "named fixture identity\n");
        String selected = "ssh://root@127.0.0.1:54321/run/podman/podman.sock";
        Path runtime = fakePodman("ssh://core@127.0.0.1:54321/run/user/1000/podman/podman.sock", identity);
        Files.writeString(runtime.resolveSibling("podman.named-connection"),
                selected + "\t" + identity.toRealPath() + "\n");
        String name = "literal-\"\\{{.Default}}";

        namedPodmanRunner(runtime, Map.of("CONTAINER_CONNECTION", name));

        assertThat(Files.readString(runtime.resolveSibling("podman.log")))
            .contains("arg={{if eq .Name \"literal-\\\"\\\\{{.Default}}\"}}{{printf \"%s\\t%s\" .URI .Identity}}{{end}}");
        assertThat(Files.readAllLines(runtime.resolveSibling("podman.log")))
            .contains("arg=--url=" + selected, "arg=--identity=" + identity.toRealPath());
    }

    private OciContainerCommandRunner namedPodmanRunner(Path runtime, Map<String, String> selection)
            throws IOException {
        Path workspace = Files.createDirectory(temporary.resolve("named-workspace"));
        Path home = Files.createDirectory(temporary.resolve("named-home"));
        Path tmp = Files.createDirectory(temporary.resolve("named-tmp"));
        Path control = Files.createDirectory(temporary.resolve("named-control"));
        Map<String, String> environment = new java.util.LinkedHashMap<>(selection);
        environment.put("HOME", home.toString());
        environment.put("PATH", "/usr/bin:/bin");
        return OciContainerCommandRunner.create(runtime, IMAGE, "linux/arm64", "/testbed", workspace, home,
                tmp, control, environment);
    }

    @Test
    void acceptsThePodmanRemoteClientNameUsedByDesktopInstallations() throws Exception {
        Path identity = Files.writeString(temporary.resolve("podman-remote-machine-key"), "fixture identity\n");
        String endpoint = "ssh://core@127.0.0.1:54321/run/user/1000/podman/podman.sock";
        Path runtime = fakePodman("podman-remote", endpoint, identity);
        Path workspaceRoot = Files.createDirectory(temporary.resolve("workspace"));

        try (CodeWorkspace workspace = CodeWorkspace
            .builder(workspaceRoot)
            .artifactDirectory(Files.createDirectory(temporary.resolve("artifacts")))
            .isolateCommandsInContainer(runtime, IMAGE, "linux/arm64")
            .build()) {
            assertThat(workspace.commandRunner().configuredEvidence()).containsEntry("runtimeFamily", "podman");
        }
    }

    @Test
    void missingContainerIdentityIsUnknownEvenWhenTheRuntimeClientAlreadyExited() throws Exception {
        Path runtime = fakeDocker();
        Files.writeString(runtime.resolveSibling("docker.missing-cid"), "missing\n");
        Path workspaceRoot = Files.createDirectory(temporary.resolve("workspace"));
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(workspaceRoot)
            .artifactDirectory(Files.createDirectory(temporary.resolve("artifacts")))
            .isolateCommandsInContainer(runtime, IMAGE, "linux/amd64")
            .build()) {
            assertThatThrownBy(() -> workspace
                .commandRunner()
                .dispatch(List.of("/usr/bin/true"), workspaceRoot, Map.of()))
                .isInstanceOf(CommandRunner.DispatchOutcomeUnknownException.class)
                .hasMessageContaining("not durably confirmed");
            assertThat(Files.readAllLines(runtime.resolveSibling("docker.log"))).contains("arg=rm").doesNotContain(
                    "arg=--force");
        }
    }

    Path fakeDocker() throws IOException {
        Path runtime = temporary.resolve("docker");
        Files.writeString(runtime,
                """
                #!/bin/sh
                set -eu
                log="$0.log"
                {
                    printf 'ambient-openai=%s\\n' "${OPENAI_API_KEY-unset}"
                    printf 'ambient-docker-host=%s\\n' "${DOCKER_HOST-unset}"
                    for argument in "$@"; do
                        printf 'arg=%s\\n' "$argument"
                    done
                } >> "$log"
                if [ "${1-}" = "context" ]; then
                    if [ -f "$0.endpoint" ]; then
                        cat "$0.endpoint"
                    else
                        printf 'unix:///var/run/fake-docker.sock\\n'
                    fi
                    exit 0
                fi
                if [ "${1-}" = "system" ]; then
                    if [ -f "$0.named-connection" ]; then
                        case "${5-}" in
                            *'eq .Name '*) cat "$0.named-connection"; exit 0 ;;
                        esac
                    fi
                    cat "$0.connection"
                    exit 0
                fi
                while :; do
                    case "${1-}" in
                        --host=*|--url=*|--identity=*) shift ;;
                        *) break ;;
                    esac
                done
                control_action=${1-}
                printf 'control-start=%s\\n' "$control_action" >> "$log"
                trap 'control_status=$?; printf "control-exit=%s:%s\\n" "$control_action" "$control_status" >> "$log"' 0
                if [ "${1-}" = "rm" ]; then
                    if [ -f "$0.rm-fails" ]; then
                        exit 42
                    fi
                    touch "$0.removed"
                    exit 0
                fi
                if [ "${1-}" = "kill" ]; then exit 0; fi
                if [ "${1-}" = "wait" ]; then
                    [ ! -f "$0.wait-fails" ]
                    printf '0\\n'
                    exit 0
                fi
                if [ "${1-}" = "ps" ]; then
                    if [ -f "$0.rm-fails" ]; then printf '%064d\\n' 0; fi
                    exit 0
                fi
                if [ "${1-}" = "inspect" ]; then
                    [ ! -f "$0.inspect-fails" ]
                    [ -f "$0.created-id" ] && [ ! -f "$0.removed" ]
                    cat "$0.created-id"
                    exit 0
                fi
                if [ "${1-}" = "start" ]; then
                    if [ -f "$0.proof" ]; then
                        if [ ! -f "$0.no-bind" ]; then
                            input=$(sed -n '1p' "$0.proof")
                            output=$(sed -n '2p' "$0.proof")
                            expected=$(sed -n '3p' "$0.proof")
                            produced=$(sed -n '4p' "$0.proof")
                            [ "$(cat "$input")" = "$expected" ]
                            printf '%s' "$produced" > "$output"
                            for tool in java javac mvn python python3 git; do
                                printf 'compileflow-command\t%s\t/usr/bin/%s\n' "$tool" "$tool"
                            done
                            for tool in gradle node npm bun which; do
                                printf 'compileflow-command\t%s\t-\n' "$tool"
                            done
                        fi
                        exit 0
                    fi
                    while IFS= read -r environment_entry || [ -n "$environment_entry" ]; do
                        export "$environment_entry"
                    done < "$0.created-environment"
                    cd "$(cat "$0.created-cwd")"
                    exec /usr/bin/xargs -0 /bin/sh -c 'exec "$@"' sh < "$0.created-argv"
                fi
                action=${1-}
                [ "$action" = "run" ] || [ "$action" = "create" ]
                shift
                environment_file=
                container_id_file=
                workdir=/workspace
                container_workspace=/workspace
                entrypoint=
                host_workspace=
                while [ "$#" -gt 0 ]; do
                    case "$1" in
                        --env-file=*) environment_file=${1#--env-file=} ;;
                        --cidfile=*) container_id_file=${1#--cidfile=} ;;
                        --workdir=*) workdir=${1#--workdir=} ;;
                        --entrypoint=*) entrypoint=${1#--entrypoint=} ;;
                        --mount)
                            shift
                            mount=$1
                            case "$mount" in
                                *target=/workspace,*|*target=/testbed,*)
                                    host_workspace=${mount#*source=}
                                    host_workspace=${host_workspace%%,target=*}
                                    container_workspace=${mount#*target=}
                                    container_workspace=${container_workspace%%,*}
                                    ;;
                            esac
                            ;;
                        --*) ;;
                        *) shift; break ;;
                    esac
                    shift
                done
                [ -n "$entrypoint" ]
                [ -n "$host_workspace" ]
                rm -f "$0.proof"
                if [ "$entrypoint" = "/bin/sh" ] && [ "$#" -ge 7 ]; then
                    case "$4" in
                        "$container_workspace"/.longo-bind-proof-*.in)
                            printf '%s\\n' "$host_workspace${4#"$container_workspace"}" \
                                "$host_workspace${5#"$container_workspace"}" "$6" "$7" > "$0.proof"
                            ;;
                    esac
                fi
                [ -n "$environment_file" ]
                [ -n "$container_id_file" ]
                if [ -f "$0.proof" ]; then
                    printf '%064d\\n' 0 > "$container_id_file"
                elif [ -f "$0.missing-cid" ]; then
                    :
                elif [ -f "$0.invalid-cid" ]; then
                    printf 'invalid\n' > "$container_id_file"
                else
                    printf '%064d\n' 0 > "$container_id_file"
                fi
                if [ "$action" = "create" ]; then
                    rm -f "$0.removed"
                    printf '%064d\\n' 0 > "$0.created-id"
                    cp "$environment_file" "$0.created-environment"
                    printf '%s' "$host_workspace${workdir#"$container_workspace"}" > "$0.created-cwd"
                    printf '%s\\0' "$entrypoint" "$@" > "$0.created-argv"
                    exit 0
                fi
                while IFS= read -r environment_entry || [ -n "$environment_entry" ]; do
                    environment_name=${environment_entry%%=*}
                    environment_value=${environment_entry#*=}
                    export "$environment_name=$environment_value"
                done < "$environment_file"
                relative=${workdir#"$container_workspace"}
                cd "$host_workspace$relative"
                exec "$entrypoint" "$@"
                """);
        Files.setPosixFilePermissions(runtime, executablePermissions());
        return runtime;
    }

    private Path fakePodman(String endpoint, Path identity) throws IOException {
        return fakePodman("podman", endpoint, identity);
    }

    private Path fakePodman(String name, String endpoint, Path identity) throws IOException {
        Path docker = fakeDocker();
        Path runtime = temporary.resolve(name);
        Files.copy(docker, runtime);
        Files.setPosixFilePermissions(runtime, executablePermissions());
        Files.writeString(runtime.resolveSibling(name + ".connection"), endpoint + "\t" + identity.toRealPath() + "\n");
        return runtime;
    }

    private static Set<PosixFilePermission> executablePermissions() {
        return Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE);
    }

    private static JsonNode invokeCommand(CodeWorkspace workspace) {
        Tool tool = workspace
            .tools()
            .stream()
            .filter(candidate -> candidate.spec().name().equals("run_command"))
            .findFirst()
            .orElseThrow();
        ToolResult result = tool
            .handler()
            .execute(new ToolInvocation(RunId.of("run"), TurnId.of("turn"), ToolCallId.of("call"), "run_command",
                            ToolInput.json(CodeJson.write(Map.of("argv",
                                    List.of("/usr/bin/printf", "isolated")))), Map.of()),
                    new ToolExecutionContext(Instant.now().plusSeconds(30), () -> false))
            .toCompletableFuture()
            .join();
        assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
        return CodeJson.object(result.structuredJson().orElseThrow());
    }
}
