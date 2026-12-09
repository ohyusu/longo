package io.github.ohyusu.longo.code.execution;

import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DisabledCommandRunnerTest {
    @TempDir
    Path temporary;

    @Test
    void rejectsDirectDispatchBeforeObservingACommandOrWorkingDirectory() {
        CommandRunner runner = CommandRunner.disabled();
        assertThatThrownBy(() -> runner.dispatch(List.of("must-never-run"),
                temporary.resolve("absent"), Map.of("PRIVATE_VALUE", "must-not-forward")))
            .isInstanceOf(IOException.class)
            .hasMessage("Command execution is disabled for this workspace");
        assertThat(runner.fingerprint()).isEqualTo("command-dispatch-disabled-v1");
        assertThat(runner.configuredEvidence()).containsEntry("mechanism", "DISABLED")
            .containsEntry("boundary", "NO_COMMANDS");
        assertThatThrownBy(runner::requireRecoverableExecutionDomain)
            .isInstanceOf(IOException.class).hasMessageContaining("configure OCI");
        assertThatThrownBy(runner::recoverExecutionDomains)
            .isInstanceOf(IOException.class).hasMessageContaining("configure OCI");
    }

    @Test
    void workspaceDisablesItsExposedRunnerWithoutChangingFileAuthority() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        try (CodeWorkspace workspace = CodeWorkspace.builder(root)
                .artifactDirectory(temporary.resolve("artifacts")).disableCommands().build()) {
            assertThat(workspace.readOnly()).isFalse();
            assertThat(workspace.commandRunner().fingerprint()).isEqualTo("command-dispatch-disabled-v1");
            assertThatThrownBy(() -> workspace.commandRunner().dispatch(List.of("must-never-run"), root, Map.of()))
                .isInstanceOf(IOException.class)
                .hasMessage("Command execution is disabled for this workspace");
            assertThat(root).isEmptyDirectory();
        }
    }

    @Test
    void disabledCommandsCannotReplaceAPersistentExecutionDomain() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        assertThatThrownBy(() -> CodeWorkspace.builder(root)
                .artifactDirectory(temporary.resolve("artifacts")).disableCommands().recoverableExecution().build())
            .isInstanceOf(IOException.class)
            .hasMessageContaining("configure OCI");
        assertThat(root).isEmptyDirectory();
    }
}
