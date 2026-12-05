package io.github.ohyusu.longo.code.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GitWorktreeFilterBoundaryTest {
    @TempDir
    Path temporary;

    @Test
    void rejectsMainWorktreeExecutableFilter() throws IOException, InterruptedException {
        Path repository = repository("main-worktree");
        git(repository, "config", "extensions.worktreeConfig", "true");
        git(repository, "config", "--worktree", "filter.review.clean", "cat");

        assertRejected(repository);
    }

    @Test
    void rejectsLinkedWorktreeExecutableFilter() throws IOException, InterruptedException {
        Path repository = repository("linked-source");
        Path linked = linkedWorktree(repository, "linked", true);
        git(linked, "config", "--worktree", "filter.review.smudge", "cat");

        assertRejected(linked);
    }

    @Test
    void rejectsFilterIncludedFromWorktreeConfiguration() throws IOException, InterruptedException {
        Path repository = repository("included-worktree");
        git(repository, "config", "extensions.worktreeConfig", "true");
        Files.writeString(repository.resolve(".git/included-filter.conf"),
                "[filter \"review\"]\n\tprocess = cat\n", StandardCharsets.UTF_8);
        git(repository, "config", "--worktree", "include.path", "included-filter.conf");

        assertRejected(repository);
    }

    @Test
    void acceptsFilterFreeWorktreeConfiguration() throws IOException, InterruptedException {
        Path repository = repository("plain-worktree");
        git(repository, "config", "extensions.worktreeConfig", "true");
        git(repository, "config", "--worktree", "core.autocrlf", "false");

        GitProcessBoundary.requireNoExecutableFilters(repository);
    }

    @Test
    void acceptsLinkedWorktreeWithoutWorktreeConfigurationExtension() throws IOException, InterruptedException {
        Path repository = repository("shared-source");
        Path linked = linkedWorktree(repository, "shared-linked", false);

        GitProcessBoundary.requireNoExecutableFilters(linked);
    }

    private Path repository(String name) throws IOException, InterruptedException {
        Path repository = Files.createDirectory(temporary.resolve(name));
        git(repository, "init", "--quiet");
        return repository;
    }

    private Path linkedWorktree(Path repository, String name, boolean worktreeConfiguration)
            throws IOException, InterruptedException {
        git(repository, "-c", "user.name=Review Fixture", "-c", "user.email=review@example.invalid",
                "-c", "commit.gpgSign=false", "commit", "--allow-empty", "--no-verify", "--quiet", "-m", "fixture");
        if (worktreeConfiguration) {
            git(repository, "config", "extensions.worktreeConfig", "true");
        }
        Path linked = temporary.resolve(name);
        git(repository, "worktree", "add", "--quiet", "--detach", linked.toString(), "HEAD");
        return linked;
    }

    private static void assertRejected(Path repository) {
        assertThatThrownBy(() -> GitProcessBoundary.requireNoExecutableFilters(repository))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("does not support repository-configured Git filters");
    }

    private static void git(Path repository, String... arguments) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("git", "-C", repository.toString()));
        command.addAll(List.of(arguments));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        GitProcessBoundary.isolate(builder);
        Process process = builder.start();
        process.getOutputStream().close();
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("Private Git fixture command timed out");
        }
        String output = new String(process.getInputStream().readNBytes(65_537), StandardCharsets.UTF_8);
        assertThat(process.exitValue()).as("Private Git fixture output: %s", output).isZero();
    }
}
