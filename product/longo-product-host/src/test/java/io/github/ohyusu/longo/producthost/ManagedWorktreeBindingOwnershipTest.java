package io.github.ohyusu.longo.producthost;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(30)
class ManagedWorktreeBindingOwnershipTest {
    @TempDir
    Path temporary;

    @Test
    void failedBindingCannotDeleteAReusedWorktree() throws Exception {
        Fixture fixture = fixture();
        SessionId session = SessionId.of("session_reused_binding_failure");
        var created = fixture.host().createManagedWorktree(session).orElseThrow();
        Path checkout = Path.of(created.workspacePath());
        Path retained = checkout.resolve("retained.txt");
        Files.writeString(retained, "This belongs to the existing task.\n");
        String original = runGit(checkout, "rev-parse", "HEAD");
        String branch = runGit(checkout, "symbolic-ref", "--short", "HEAD");
        corruptMetadata(fixture.sessions(), session);

        assertThatThrownBy(() -> fixture.host().createManagedWorktree(session))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Session package metadata has an invalid shape");

        assertThat(checkout).as("A repeated create borrowed this existing checkout").isDirectory();
        assertThat(Files.readString(retained)).isEqualTo("This belongs to the existing task.\n");
        assertThat(runGit(fixture.repository(), "show-ref", "--verify", "--hash", "refs/heads/" + branch))
            .isEqualTo(original);
        assertThat(runGit(fixture.repository(), "worktree", "list", "--porcelain"))
            .contains("worktree " + checkout);
    }

    @Test
    void failedBindingStillRemovesAWorktreeCreatedByThisCall() throws Exception {
        Fixture fixture = fixture();
        SessionId session = SessionId.of("session_created_binding_failure");
        fixture.host().prepareSession(session);
        corruptMetadata(fixture.sessions(), session);

        assertThatThrownBy(() -> fixture.host().createManagedWorktree(session))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Session package metadata has an invalid shape");

        assertThat(runGit(fixture.repository(), "branch", "--list", "longo/task-*")).isEmpty();
        assertThat(runGit(fixture.repository(), "worktree", "list", "--porcelain").lines()
            .filter(line -> line.startsWith("worktree ")).toList())
            .containsExactly("worktree " + fixture.repository());
        try (var entries = Files.walk(fixture.sessions().resolveSibling("worktrees"))) {
            assertThat(entries.filter(Files::isRegularFile).toList()).isEmpty();
        }
    }

    private Fixture fixture() throws Exception {
        Path repository = Files.createDirectories(temporary.resolve("repository")).toRealPath();
        runGit(repository, "init", "--quiet");
        runGit(repository, "config", "user.name", "CompileFlow Test");
        runGit(repository, "config", "user.email", "compileflow@example.invalid");
        runGit(repository, "config", "commit.gpgSign", "false");
        Files.writeString(repository.resolve("tracked.txt"), "fixture\n");
        runGit(repository, "add", "tracked.txt");
        runGit(repository, "commit", "--quiet", "-m", "initial fixture");
        Path sessions = temporary.resolve("state/sessions");
        var configuration = ProductHostConfiguration.fromEnvironment(Map.of(
                "LONGO_PROVIDER", "openai", "LONGO_MODEL", "fixture-model",
                "OPENAI_API_KEY", "fixture-secret", "LONGO_WORKSPACE", repository.toString(),
                "LONGO_SESSION_DIRECTORY", sessions.toString(),
                "LONGO_PRODUCT_STATE_FILE", temporary.resolve("state/ui.json").toString()), repository);
        var host = new LongoCodeProductHost(configuration, () -> {
            throw new AssertionError("Worktree management must not open a Provider");
        });
        return new Fixture(repository, sessions, host);
    }

    private static void corruptMetadata(Path sessions, SessionId session) throws Exception {
        String key = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest(session.value().getBytes(StandardCharsets.UTF_8)));
        Path metadata = sessions.resolve("catalog-v11/sessions").resolve(key).resolve("metadata.json");
        assertThat(metadata).isRegularFile();
        Files.writeString(metadata, "{\"formatVersion\":1}");
    }

    private String runGit(Path directory, String... arguments) throws Exception {
        Path hooks = Files.createDirectories(temporary.resolve("empty-hooks"));
        Path output = Files.createTempFile(temporary, "git-output-", ".log");
        List<String> command = new ArrayList<>(List.of("git", "-c", "core.hooksPath=" + hooks,
                "-C", directory.toString()));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertThat(process.waitFor(5, TimeUnit.SECONDS)).as("Bounded local Git fixture").isTrue();
            String text = Files.readString(output).strip();
            assertThat(process.exitValue()).as("git %s: %s", String.join(" ", arguments), text).isZero();
            return text;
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

    private record Fixture(Path repository, Path sessions, LongoCodeProductHost host) {}
}
