package io.github.ohyusu.longo.producthost.terminal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.LongoCodeProductHost;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.provider.ProductModelCapabilityProfile;
import io.github.ohyusu.longo.producthost.session.ProductSessionStore;
import io.github.ohyusu.longo.producthost.session.WorkspaceRunLeases;
import io.github.ohyusu.longo.producthost.workspace.ProductExecutionEnvironment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ProductTerminalAdmissionRaceTest {
    @TempDir
    Path temporary;

    @ParameterizedTest(name = "reboundToWorktree={0}")
    @ValueSource(booleans = {false, true})
    void taskRetiredAfterEnvironmentResolutionCannotStartAnOldTerminal(boolean reboundToWorktree) throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace")).toRealPath();
        if (reboundToWorktree) {
            git(workspace, "init", "-b", "main");
            git(workspace, "config", "user.name", "Fixture");
            git(workspace, "config", "user.email", "fixture@example.invalid");
            Files.writeString(workspace.resolve("README.md"), "fixture\n");
            git(workspace, "add", "README.md");
            git(workspace, "commit", "--no-gpg-sign", "-m", "Fixture");
        }
        ProductHostConfiguration configuration = configuration(workspace);
        ProductSessionStore sessions = new ProductSessionStore(configuration.sessionDirectory(), workspace,
                configuration.modelProfile());
        SessionId task = SessionId.of("terminal-admission-race");
        sessions.prepare(task);
        CountDownLatch environmentResolved = new CountDownLatch(1);
        CountDownLatch resumeOpen = new CountDownLatch(1);
        var opener = Executors.newSingleThreadExecutor(action -> {
            Thread thread = new Thread(action, "terminal-admission-race");
            thread.setDaemon(true);
            return thread;
        });
        try (DeletingHost host = new DeletingHost(configuration);
                ProductInteractiveTerminalService terminals = new ProductInteractiveTerminalService(id -> {
                    ProductExecutionEnvironment original = sessions.executionEnvironment(id);
                    environmentResolved.countDown();
                    await(resumeOpen);
                    return original;
                }, sessions, shell())) {
            var opening = opener.submit(() -> {
                try {
                    return new Attempt(terminals.open(new AppProtocol.TerminalOpenParams(task.value(), 80, 24)), null);
                } catch (RuntimeException failure) {
                    return new Attempt(null, failure);
                }
            });
            Path reboundWorkspace = null;
            try {
                assertThat(environmentResolved.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(host.deleteSession(task).deleted()).isTrue();
                assertThat(sessions.containsActive(task)).isFalse();
                assertThat(workspace).isDirectory();
                if (reboundToWorktree) {
                    reboundWorkspace = Path.of(host.createManagedWorktree(task).orElseThrow().workspacePath());
                    assertThat(reboundWorkspace).isDirectory().isNotEqualTo(workspace);
                    assertThat(sessions.executionEnvironment(task).workspace()).isEqualTo(reboundWorkspace);
                }
            } finally {
                resumeOpen.countDown();
            }
            Attempt attempt = opening.get(10, TimeUnit.SECONDS);
            assertThat(attempt.opened()).as("a retired or rebound task must not publish a PTY").isNull();
            assertThat(attempt.failure()).isInstanceOfAny(IllegalArgumentException.class, IllegalStateException.class);
            assertThat(terminals.list(new AppProtocol.TerminalListParams(task.value())).terminals()).isEmpty();
            try (var released = WorkspaceRunLeases.acquireRunLease(workspace)) {
                assertThat(released).isNotNull();
            }
            if (reboundWorkspace != null) {
                assertThat(sessions.containsActive(task)).isTrue();
                assertThat(sessions.executionEnvironment(task).workspace()).isEqualTo(reboundWorkspace);
                try (var unused = WorkspaceRunLeases.acquireRunLease(reboundWorkspace)) {
                    assertThat(unused).isNotNull();
                }
                assertThat(host.deleteSession(task).deleted()).isTrue();
            }
        } finally {
            resumeOpen.countDown();
            opener.shutdownNow();
            assertThat(opener.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void aStillBoundTaskOpensAndKeepsDeletionExcludedUntilItsTerminalCloses() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("live-workspace")).toRealPath();
        ProductHostConfiguration configuration = configuration(workspace);
        ProductSessionStore sessions = new ProductSessionStore(configuration.sessionDirectory(), workspace,
                configuration.modelProfile());
        SessionId task = SessionId.of("terminal-live");
        sessions.prepare(task);
        try (DeletingHost host = new DeletingHost(configuration)) {
            try (ProductInteractiveTerminalService terminals = new ProductInteractiveTerminalService(
                    sessions::executionEnvironment, sessions, shell())) {
                var opened = terminals.open(new AppProtocol.TerminalOpenParams(task.value(), 80, 24));
                assertThat(opened.terminal().sessionId()).isEqualTo(task.value());
                assertThat(opened.terminal().status()).isEqualTo(AppProtocol.TerminalStatus.RUNNING);
                assertThat(WorkspaceRunLeases.tryAcquireRunLease(workspace)).isEmpty();
                assertThatThrownBy(() -> host.deleteSession(task)).isInstanceOf(IllegalStateException.class);
                assertThat(sessions.containsActive(task)).isTrue();
                assertThat(sessions.pendingTaskDeletions().sessionIds()).isEmpty();
            }
            try (var released = WorkspaceRunLeases.acquireRunLease(workspace)) {
                assertThat(released).isNotNull();
            }
            assertThat(host.deleteSession(task).deleted()).isTrue();
        }
    }

    private ProductHostConfiguration configuration(Path workspace) {
        return ProductHostConfiguration.fromEnvironment(
                Map.of("LONGO_PROVIDER", "openai", "LONGO_MODEL", "fixture-model",
                        "OPENAI_API_KEY", "fixture-secret", "LONGO_WORKSPACE", workspace.toString(),
                        "LONGO_SESSION_DIRECTORY", temporary.resolve("sessions").toString()), workspace);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("Terminal admission interleaving was not released");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static String[] shell() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")
                ? new String[] {"cmd.exe"} : new String[] {"/bin/sh", "-i"};
    }

    private static void git(Path directory, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "-c", "core.hooksPath=/dev/null",
                "-c", "core.attributesFile=/dev/null", "-C", directory.toString()));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        try {
            assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(process.exitValue()).as("%s: %s", command, output).isZero();
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    private record Attempt(AppProtocol.TerminalOpenResult opened, RuntimeException failure) {}

    private static final class DeletingHost extends LongoCodeProductHost {
        private DeletingHost(ProductHostConfiguration configuration) {
            super(configuration, selected -> {
                throw new AssertionError("Terminal admission must not call a Provider");
            }, selected -> ProductModelCapabilityProfile.unknown(), Optional.empty());
        }
    }
}
