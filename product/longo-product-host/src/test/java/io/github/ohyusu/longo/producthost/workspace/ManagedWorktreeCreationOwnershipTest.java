package io.github.ohyusu.longo.producthost.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohyusu.longo.harness.session.SessionId;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(30)
class ManagedWorktreeCreationOwnershipTest {
    @TempDir
    Path temporary;

    @Test
    void failedCreationCannotDeleteAPreexistingBranch() throws Exception {
        Path repository = initializeRepository();
        SessionId session = SessionId.of("session_preexisting_branch");
        String branch = taskBranch(session);
        runGit(repository, "branch", branch);
        String original = runGit(repository, "rev-parse", "refs/heads/" + branch);
        var service = new ProductManagedWorktreeService(repository, temporary.resolve("managed"));

        assertThatThrownBy(() -> service.create(session))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("linked worktree creation");

        GitOutput retained = git(repository, "show-ref", "--verify", "--hash", "refs/heads/" + branch);
        assertThat(retained.exitCode()).as("The failed create never owned this branch").isZero();
        assertThat(retained.text()).isEqualTo(original);
        assertThat(runGit(repository, "rev-parse", "HEAD")).isEqualTo(original);
    }

    @Test
    void failureAfterAcquiringTheWorktreeStillRemovesItsOwnedResources() throws Exception {
        Path repository = initializeRepository();
        Path uncommittedWorkspace = Files.createDirectories(repository.resolve("uncommitted/component"));
        Path managed = temporary.resolve("managed");
        SessionId session = SessionId.of("session_owned_creation_failure");
        var service = new ProductManagedWorktreeService(uncommittedWorkspace, managed);

        assertThatThrownBy(() -> service.create(session))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Could not create the managed worktree");

        assertThat(git(repository, "show-ref", "--verify", "refs/heads/" + taskBranch(session)).exitCode()).isNotZero();
        assertThat(runGit(repository, "worktree", "list", "--porcelain").lines()
            .filter(line -> line.startsWith("worktree ")).toList()).containsExactly("worktree " + repository);
        try (var entries = Files.walk(managed)) {
            assertThat(entries.filter(Files::isRegularFile).toList()).isEmpty();
        }
    }

    private Path initializeRepository() throws Exception {
        Path repository = Files.createDirectories(temporary.resolve("repository")).toRealPath();
        runGit(repository, "init", "--quiet");
        runGit(repository, "config", "user.name", "CompileFlow Test");
        runGit(repository, "config", "user.email", "compileflow@example.invalid");
        runGit(repository, "config", "commit.gpgSign", "false");
        Files.writeString(repository.resolve("tracked.txt"), "fixture\n");
        runGit(repository, "add", "tracked.txt");
        runGit(repository, "commit", "--quiet", "-m", "initial fixture");
        return repository;
    }

    private static String taskBranch(SessionId session) throws Exception {
        return "longo/task-" + HexFormat.of()
            .formatHex(MessageDigest.getInstance("SHA-256").digest(session.value().getBytes(StandardCharsets.UTF_8)))
            .substring(0, 12);
    }

    private String runGit(Path directory, String... arguments) throws Exception {
        GitOutput result = git(directory, arguments);
        assertThat(result.exitCode()).as("git %s: %s", String.join(" ", arguments), result.text()).isZero();
        return result.text();
    }

    private GitOutput git(Path directory, String... arguments) throws Exception {
        Path hooks = Files.createDirectories(temporary.resolve("empty-hooks"));
        Path output = Files.createTempFile(temporary, "git-output-", ".log");
        List<String> command = new ArrayList<>(List.of("git", "-c", "core.hooksPath=" + hooks,
                "-C", directory.toString()));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertThat(process.waitFor(5, TimeUnit.SECONDS)).as("Bounded local Git fixture").isTrue();
            return new GitOutput(process.exitValue(), Files.readString(output).strip());
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertThat(process.waitFor(2, TimeUnit.SECONDS)).isTrue();
            }
            process.getInputStream().close();
            process.getErrorStream().close();
            process.getOutputStream().close();
            Files.deleteIfExists(output);
        }
    }

    private record GitOutput(int exitCode, String text) {}
}
