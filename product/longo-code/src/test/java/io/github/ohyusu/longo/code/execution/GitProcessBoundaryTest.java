package io.github.ohyusu.longo.code.execution;

import java.nio.charset.StandardCharsets;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class GitProcessBoundaryTest {
    @TempDir
    Path temporary;

    @Test
    void isolatesAutomaticGitFromCredentialsAndConfigurationInjection() {
        ProcessBuilder builder = new ProcessBuilder("git", "--version");
        builder.environment().put("OPENAI_API_KEY", "secret");
        builder.environment().put("SSH_AUTH_SOCK", "/private/agent.sock");
        builder.environment().put("GIT_CONFIG_PARAMETERS", "'filter.hostile.smudge=run-me'");

        GitProcessBoundary.isolate(builder);

        assertThat(builder.environment())
            .doesNotContainKeys("OPENAI_API_KEY", "SSH_AUTH_SOCK", "GIT_CONFIG_PARAMETERS")
            .containsEntry("GIT_TERMINAL_PROMPT", "0")
            .containsEntry("GIT_CONFIG_COUNT", "4")
            .containsEntry("GIT_CONFIG_KEY_0", "core.fsmonitor")
            .containsEntry("GIT_LFS_SKIP_SMUDGE", "1");
    }

    @Test
    void rejectsRepositoryLocalExecutableFilters() throws IOException {
        Path repository = Files.createDirectory(temporary.resolve("repository"));
        runGit(repository, "init", "--quiet");
        runGit(repository, "config", "filter.hostile.smudge", "run-hostile-command");

        assertThatThrownBy(() -> GitProcessBoundary.requireNoExecutableFilters(repository))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("does not support repository-configured Git filters");
    }

    @Test
    void acceptsARepositoryWithoutLocalExecutableFilters() throws IOException {
        Path repository = Files.createDirectory(temporary.resolve("plain-repository"));
        runGit(repository, "init", "--quiet");

        GitProcessBoundary.requireNoExecutableFilters(repository);
    }

    @Test
    void drainsConfigurationOutputAfterTheRetainedInspectionLimit() throws IOException {
        Path repository = Files.createDirectory(temporary.resolve("large-configuration-repository"));
        runGit(repository, "init", "--quiet");
        StringBuilder configuration = new StringBuilder();
        for (int index = 0; index < 5_000; index++) {
            configuration.append("[filter \"generated-").append(index).append("\"]\n").append(
                    "\tsmudge = run-" + "filter\n");
        }
        Files.writeString(repository.resolve(".git/config"), configuration, StandardOpenOption.APPEND);

        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertThatThrownBy(() -> GitProcessBoundary.requireNoExecutableFilters(
                repository))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("exceeded the inspection bound"));
    }

    private static void runGit(Path directory, String... arguments) {
        try {
            List<String> command = new ArrayList<>(List.of("git", "-C", directory.toString()));
            command.addAll(List.of(arguments));
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(process.waitFor()).as("git output: %s", output).isZero();
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }
}
