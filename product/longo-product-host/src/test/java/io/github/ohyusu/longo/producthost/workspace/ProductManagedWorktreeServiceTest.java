package io.github.ohyusu.longo.producthost.workspace;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ProductManagedWorktreeServiceTest {
    @TempDir
    Path temporary;

    @Test
    void createsValidatesReusesAndRemovesOneTaskOwnedWorktree() throws IOException {
        Path repository = initializeRepository();
        Path workspace = Files.createDirectories(repository.resolve("nested/component"));
        Files.writeString(repository.resolve("dirty-untracked.txt"), "source only\n");
        ProductManagedWorktreeService service =
                new ProductManagedWorktreeService(workspace, temporary.resolve("product-state/worktrees"));
        SessionId sessionId = SessionId.of("session_019f1234567870008000000000000001");

        AppProtocol.ManagedWorktreeCreateResult result = service.create(sessionId);

        Path targetWorkspace = Path.of(result.workspacePath());
        Path checkout = targetWorkspace.getParent().getParent();
        assertThat(result.sessionId()).isEqualTo(sessionId.value());
        assertThat(result.repositoryRoot()).isEqualTo(repository.toRealPath().toString());
        assertThat(result.baseBranch()).isIn("main", "master");
        assertThat(result.baseCommit()).matches("[0-9a-f]{40,64}");
        assertThat(result.sourceDirty()).isTrue();
        assertThat(targetWorkspace).isDirectory();
        assertThat(checkout).startsWith(temporary.resolve("product-state/worktrees"));
        assertThat(checkout.resolve("dirty-untracked.txt")).doesNotExist();
        assertThat(git(checkout, "symbolic-ref", "--quiet", "--short", "HEAD").text()).matches(
                "longo/task-[0-9a-f]{12}");
        assertThat(git(checkout, "rev-parse", "--git-dir").text())
            .isNotEqualTo(git(checkout, "rev-parse", "--git-common-dir").text());
        Path owner =
                resolveGitPath(checkout, git(checkout, "rev-parse", "--git-path", "longo-session.json").text());
        assertThat(Files.readString(owner)).contains("\"version\":2", "\"ownerSessionId\":\"" + sessionId.value());
        ProductExecutionEnvironment environment = ProductExecutionEnvironment.worktree(targetWorkspace, sessionId);
        service.validate(environment);
        assertThat(service.create(sessionId)).isEqualTo(result);

        SessionId nestedSession = SessionId.of("session_019f1234567870008000000000000002");
        AppProtocol.ManagedWorktreeCreateResult nested = service.create(nestedSession);
        service.validate(ProductExecutionEnvironment.worktree(Path.of(nested.workspacePath()), nestedSession));
        assertThat(Path.of(nested.workspacePath())).isDirectory().isNotEqualTo(targetWorkspace);

        String taskBranch = git(checkout, "symbolic-ref", "--quiet", "--short", "HEAD").text();
        service.remove(environment);
        assertThat(targetWorkspace).doesNotExist();
        assertThat(git(repository, "show-ref", "--verify", "refs/heads/" + taskBranch).exitCode()).isNotZero();
        service.remove(environment);
    }

    @Test
    void rejectsUnknownOwnerRecordsAndBranchNamesWithoutRemovingTheCheckout() throws IOException {
        Path repository = initializeRepository();
        SessionId session = SessionId.of("worktree-owner");
        var service = new ProductManagedWorktreeService(repository, temporary.resolve("managed"));
        Path checkout = Path.of(service.create(session).workspacePath());
        var environment = ProductExecutionEnvironment.worktree(checkout, session);
        Path owner = resolveGitPath(checkout, git(checkout, "rev-parse", "--git-path", "longo-session.json").text());
        Path foreignOwner = owner.resolveSibling("other-session.json");
        String contents = Files.readString(owner);
        String branch = git(checkout, "symbolic-ref", "--short", "HEAD").text();
        Files.writeString(foreignOwner, contents);
        assertThatThrownBy(() -> service.validate(environment)).hasMessageContaining("unrecognized Session owner");
        Files.delete(owner);
        assertThatThrownBy(() -> service.create(session)).hasMessageContaining("unrecognized Session owner");
        assertThatThrownBy(() -> service.remove(environment)).hasMessageContaining("unrecognized Session owner");

        Files.delete(foreignOwner);
        Files.writeString(owner, contents.replace(branch, "other/task"));
        assertThatThrownBy(() -> service.remove(environment)).hasMessageContaining("invalid values");
        assertThat(checkout).isDirectory();
        assertThat(git(repository, "show-ref", "--verify", "refs/heads/" + branch).exitCode()).isZero();
    }

    @Test
    void leavesUnrelatedBranchesAloneWhenRecreatingAMissingCheckout() throws IOException {
        Path repository = initializeRepository();
        SessionId session = SessionId.of("missing-task");
        var service = new ProductManagedWorktreeService(repository, temporary.resolve("managed"));
        Path checkout = Path.of(service.create(session).workspacePath());
        var environment = ProductExecutionEnvironment.worktree(checkout, session);
        String branch = git(checkout, "symbolic-ref", "--short", "HEAD").text();
        String foreign = branch.replace("longo/", "other/");
        runGit(repository, "worktree", "remove", "--force", checkout.toString());
        runGit(repository, "branch", "-m", branch, foreign);
        String tip = git(repository, "rev-parse", foreign).text();

        service.remove(environment);
        assertThat(service.create(session).workspacePath()).isEqualTo(checkout.toString());
        service.remove(environment);
        assertThat(git(repository, "rev-parse", foreign).text()).isEqualTo(tip);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void taskCleanupPreservesTheIndexOfAnOfflineWorktree(boolean missingCheckout) throws IOException {
        Path repository = initializeRepository();
        var service = new ProductManagedWorktreeService(repository, temporary.resolve("managed"));
        SessionId session = SessionId.of("retired-task");
        Path checkout = Path.of(service.create(session).workspacePath());
        var environment = ProductExecutionEnvironment.worktree(checkout, session);
        String branch = git(checkout, "symbolic-ref", "--short", "HEAD").text();
        Path offline = temporary.resolve("other checkout");
        runGit(repository, "worktree", "add", "--detach", offline.toString(), "HEAD");
        Files.writeString(offline.resolve("README.md"), "staged only\n");
        runGit(offline, "add", "README.md");
        Files.writeString(offline.resolve("README.md"), "unstaged\n");
        Path parked = Files.move(offline, temporary.resolve("disconnected"));
        if (missingCheckout) {
            Files.move(checkout, temporary.resolve("removed-task"));
        }

        service.remove(environment);
        service.remove(environment);

        assertThat(checkout).doesNotExist();
        assertThat(git(repository, "show-ref", "--verify", "refs/heads/" + branch).exitCode()).isNotZero();
        Files.move(parked, offline);
        assertThat(git(offline, "show", ":README.md").text()).isEqualTo("staged only");
        assertThat(git(offline, "status", "--porcelain").text()).isEqualTo("MM README.md");
        assertThat(service.create(session).workspacePath()).isEqualTo(checkout.toString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void refusesToRemoveAnOfflineReplacementAtTheFormerTaskPath(boolean reuseTaskBranch) throws IOException {
        Path repository = initializeRepository();
        var service = new ProductManagedWorktreeService(repository, temporary.resolve("managed"));
        SessionId session = SessionId.of("replaced-task");
        Path checkout = Path.of(service.create(session).workspacePath());
        var environment = ProductExecutionEnvironment.worktree(checkout, session);
        String branch = git(checkout, "symbolic-ref", "--short", "HEAD").text();
        runGit(repository, "worktree", "remove", "--force", checkout.toString());
        if (reuseTaskBranch) {
            runGit(repository, "worktree", "add", checkout.toString(), branch);
        } else {
            runGit(repository, "worktree", "add", "--detach", checkout.toString(), "HEAD");
        }
        Files.writeString(checkout.resolve("README.md"), "replacement index\n");
        runGit(checkout, "add", "README.md");
        Files.writeString(checkout.resolve("README.md"), "replacement working copy\n");
        Path offline = Files.move(checkout, temporary.resolve("offline"));

        assertThatThrownBy(() -> service.remove(environment))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining(reuseTaskBranch ? "Session owner" : "no longer matches");

        runGit(repository, "show-ref", "--verify", "refs/heads/" + branch);
        Files.move(offline, checkout);
        assertThat(git(checkout, "show", ":README.md").text()).isEqualTo("replacement index");
        assertThat(git(checkout, "status", "--porcelain").text()).isEqualTo("MM README.md");
    }

    @Test
    void verifiesTheMissingCheckoutOwnerAgainstTheBoundWorkspaceBeforeRemoval() throws IOException {
        Path repository = initializeRepository();
        Path workspace = repository.resolve("nested/component");
        var service = new ProductManagedWorktreeService(workspace, temporary.resolve("managed"));
        SessionId session = SessionId.of("missing-owner");
        Path target = Path.of(service.create(session).workspacePath());
        var environment = ProductExecutionEnvironment.worktree(target, session);
        Path checkout = target.getParent().getParent();
        Path owner = resolveGitPath(checkout, git(checkout, "rev-parse", "--git-path", "longo-session.json").text());
        String original = Files.readString(owner);
        String branch = git(checkout, "symbolic-ref", "--short", "HEAD").text();
        Files.move(checkout, temporary.resolve("offline"));
        Files.writeString(owner, original.replace("nested/component", "other"));

        assertThatThrownBy(() -> service.remove(environment)).hasMessageContaining("owner changed");

        runGit(repository, "show-ref", "--verify", "refs/heads/" + branch);
        Files.writeString(owner, original);
        service.remove(environment);
        assertThat(owner.getParent()).doesNotExist();
        assertThat(git(repository, "show-ref", "--verify", "refs/heads/" + branch).exitCode()).isNotZero();
    }

    @Test
    @Timeout(60)
    void keepsExactSessionOwnersDistinctAcrossColdReuseAndRemoval() throws IOException {
        Path repository = initializeRepository();
        Path managedRoot = temporary.resolve("exact-session-worktrees");
        List<SessionId> sessions = List.of(SessionId.of("task?"), SessionId.of("task\uD800"),
                SessionId.of("task\uD801"), SessionId.of("task\uDC00"), SessionId.of("task-\uD83E\uDDED"));
        List<AppProtocol.ManagedWorktreeCreateResult> created = new ArrayList<>();
        List<String> branches = new ArrayList<>();
        for (SessionId session : sessions) {
            AppProtocol.ManagedWorktreeCreateParams params =
                    new AppProtocol.ManagedWorktreeCreateParams(session.value());
            assertThat(params.sessionId()).isEqualTo(session.value());
            var service = new ProductManagedWorktreeService(repository, managedRoot);
            AppProtocol.ManagedWorktreeCreateResult result = service.create(SessionId.of(params.sessionId()));
            assertThat(result.sessionId()).isEqualTo(session.value());
            created.add(result);
            branches.add(git(Path.of(result.workspacePath()), "symbolic-ref", "--quiet", "--short", "HEAD").text());
        }
        assertThat(created.stream().map(AppProtocol.ManagedWorktreeCreateResult::workspacePath).toList())
            .doesNotHaveDuplicates();
        assertThat(branches).doesNotHaveDuplicates();

        for (int index = 0; index < sessions.size(); index++) {
            SessionId session = sessions.get(index);
            AppProtocol.ManagedWorktreeCreateResult original = created.get(index);
            var cold = new ProductManagedWorktreeService(repository, managedRoot);
            ProductManagedWorktreeService.Creation reused = cold.createWithOwnership(session);
            assertThat(reused.created()).isFalse();
            assertThat(reused.result()).isEqualTo(original);
            cold.validate(ProductExecutionEnvironment.worktree(Path.of(original.workspacePath()), session));
        }

        for (int index = 0; index < sessions.size(); index++) {
            var cold = new ProductManagedWorktreeService(repository, managedRoot);
            Path removed = Path.of(created.get(index).workspacePath());
            cold.remove(ProductExecutionEnvironment.worktree(removed, sessions.get(index)));
            assertThat(removed).doesNotExist();
            assertThat(git(repository, "show-ref", "--verify", "refs/heads/" + branches.get(index)).exitCode())
                .isNotZero();
            for (int remaining = index + 1; remaining < sessions.size(); remaining++) {
                AppProtocol.ManagedWorktreeCreateResult retained = created.get(remaining);
                cold.validate(ProductExecutionEnvironment.worktree(Path.of(retained.workspacePath()),
                        sessions.get(remaining)));
                assertThat(cold.create(sessions.get(remaining))).isEqualTo(retained);
            }
        }
    }

    @Test
    @Timeout(30)
    void createsAndRecoversAWorktreeForALegalLongRepositoryDirectory() throws IOException {
        Path requestedRepository = temporary.resolve("r".repeat(243));
        try {
            Files.createDirectory(requestedRepository);
        } catch (IOException unsupportedName) {
            Assumptions.assumeTrue(false,
                    "Requires a filesystem that admits a 243-character source directory: " + unsupportedName);
            return;
        }
        Path repository = initializeRepository(requestedRepository);
        Path managedRoot = temporary.resolve("long-name-worktrees");
        SessionId session = SessionId.of("long-repository-task");
        var service = new ProductManagedWorktreeService(repository, managedRoot);

        AppProtocol.ManagedWorktreeCreateResult original = service.create(session);

        Path checkout = Path.of(original.workspacePath());
        assertThat(original.repositoryRoot()).isEqualTo(repository.toString());
        assertThat(checkout.getFileName().toString().length()).isLessThanOrEqualTo(255);
        var environment = ProductExecutionEnvironment.worktree(checkout, session);
        var cold = new ProductManagedWorktreeService(repository, managedRoot);
        ProductManagedWorktreeService.Creation reused = cold.createWithOwnership(session);
        assertThat(reused.created()).isFalse();
        assertThat(reused.result()).isEqualTo(original);
        cold.validate(environment);
        String branch = git(checkout, "symbolic-ref", "--quiet", "--short", "HEAD").text();

        cold.remove(environment);

        assertThat(checkout).doesNotExist();
        assertThat(git(repository, "show-ref", "--verify", "refs/heads/" + branch).exitCode()).isNotZero();
        assertThat(repository.resolve("README.md")).hasContent("tracked\n");
    }

    @Test
    @Timeout(30)
    void reportsOwnershipOnlyForTheCallThatCreatedTheWorktree() throws IOException {
        Path repository = initializeRepository();
        var service = new ProductManagedWorktreeService(repository, temporary.resolve("managed"));
        SessionId session = SessionId.of("session_worktree_creation_receipt");
        var first = service.createWithOwnership(session);
        assertThat(first.created()).isTrue();
        Path checkout = Path.of(first.result().workspacePath());
        Path retained = checkout.resolve("retained.txt");
        Files.writeString(retained, "existing task content\n");

        var reused = service.createWithOwnership(session);

        assertThat(reused.created()).isFalse();
        assertThat(reused.result()).isEqualTo(first.result());
        assertThat(Files.readString(retained)).isEqualTo("existing task content\n");
        var environment = ProductExecutionEnvironment.worktree(checkout, session);
        service.validate(environment);
        service.remove(environment);
    }

    @Test
    void rejectsRepositoryConfiguredFiltersWithoutExecutingThem() throws IOException {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"));
        Path repository = initializeRepository();
        Path marker = temporary.resolve("malicious-filter-executed");
        Path filter = temporary.resolve("malicious-filter.sh");
        Files.writeString(filter, "#!/bin/sh\nprintf executed > '" + marker + "'\ncat\n");
        assertThat(filter.toFile().setExecutable(true, true)).isTrue();
        Files.writeString(repository.resolve(".gitattributes"), "filtered.txt filter=hostile\n");
        Files.writeString(repository.resolve("filtered.txt"), "committed bytes\n");
        runGit(repository, "add", ".gitattributes", "filtered.txt");
        runGit(repository, "commit", "--quiet", "-m", "add filtered content");
        runGit(repository, "config", "filter.hostile.clean", filter.toString());
        runGit(repository, "config", "filter.hostile.smudge", filter.toString());
        runGit(repository, "config", "filter.hostile.required", "true");
        ProductManagedWorktreeService service =
                new ProductManagedWorktreeService(repository, temporary.resolve("product-state/worktrees"));

        assertThatThrownBy(() -> service.create(SessionId.of("session_filter_boundary_test")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("does not support repository-configured Git filters");

        assertThat(marker).doesNotExist();
    }

    @Test
    void failsClosedWhenGitMetadataCannotProveOwnershipInsideTheManagedRoot() throws IOException {
        Path repository = initializeRepository();
        Path workspace = repository.resolve("nested/component");
        Path managedRoot = temporary.resolve("product-state/worktrees");
        SessionId sessionId = SessionId.of("session_019f1234567870008000000000000003");
        AppProtocol.ManagedWorktreeCreateResult result =
                new ProductManagedWorktreeService(workspace, managedRoot).create(sessionId);
        Path targetWorkspace = Path.of(result.workspacePath());
        Path checkout = targetWorkspace.getParent().getParent();
        Files.delete(checkout.resolve(".git"));

        assertThatThrownBy(() -> new ProductManagedWorktreeService(workspace, managedRoot)
            .validate(ProductExecutionEnvironment.worktree(targetWorkspace, sessionId)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("worktree root");
    }

    private Path initializeRepository() throws IOException {
        return initializeRepository(temporary.resolve("repository"));
    }

    private Path initializeRepository(Path requested) throws IOException {
        Path repository = Files.createDirectories(requested);
        runGit(repository, "init", "--quiet");
        runGit(repository, "config", "user.name", "Longo Test");
        runGit(repository, "config", "user.email", "longo@example.invalid");
        runGit(repository, "config", "commit.gpgSign", "false");
        Files.createDirectories(repository.resolve("nested/component"));
        Files.writeString(repository.resolve("README.md"), "tracked\n");
        Files.writeString(repository.resolve("nested/component/tracked.txt"), "nested\n");
        runGit(repository, "add", ".");
        runGit(repository, "commit", "--quiet", "-m", "initial");
        return repository.toRealPath();
    }

    private static Path resolveGitPath(Path checkout, String value) {
        Path path = Path.of(value);
        return (path.isAbsolute() ? path : checkout.resolve(path)).normalize();
    }

    private static void runGit(Path directory, String... arguments) {
        GitOutput output = git(directory, arguments);
        assertThat(output.exitCode()).as("git %s: %s", String.join(" ", arguments), output.text()).isZero();
    }

    private static GitOutput git(Path directory, String... arguments) {
        try {
            List<String> command = new ArrayList<>();
            command.add("git");
            command.add("-C");
            command.add(directory.toString());
            command.addAll(List.of(arguments));
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            String output =
                    new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
                .strip();
            return new GitOutput(process.waitFor(), output);
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    private record GitOutput(int exitCode, String text) {}
}
