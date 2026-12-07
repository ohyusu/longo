package io.github.ohyusu.longo.producthost.terminal;

import io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import io.github.ohyusu.longo.producthost.session.ProductSessionStore;
import io.github.ohyusu.longo.producthost.session.WorkspaceRunLeases;
import io.github.ohyusu.longo.producthost.session.ProductWorkspaceOccupancy;
import io.github.ohyusu.longo.producthost.workspace.ProductExecutionEnvironment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.UUID;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProductInteractiveTerminalServiceTest {
    @TempDir
    Path temporary;

    @Test
    void doesNotForwardAnyConfiguredProviderCredentialToThePtyEnvironment() {
        var inherited = java.util.Map.of(
                "OPENAI_API_KEY", "private-openai",
                "OPENAI_COMPATIBLE_API_KEY", "private-compatible",
                "ZHIPU_API_KEY", "private-zhipu",
                "DEEPSEEK_API_KEY", "private-deepseek",
                "ANTHROPIC_API_KEY", "private-anthropic",
                "LONGO_SESSION_DIRECTORY", "/private/sessions",
                "LONGO_DESKTOP_SMOKE_API_KEY", "private-smoke",
                "PATH", "/tools",
                "PROJECT_FLAG", "retained");

        assertThat(ProductInteractiveTerminalService.terminalEnvironment(inherited))
                .containsExactlyInAnyOrderEntriesOf(java.util.Map.of(
                        "PATH", "/tools", "PROJECT_FLAG", "retained",
                        "TERM", "xterm-256color", "COLORTERM", "truecolor"));
        assertThat(inherited).containsEntry("OPENAI_COMPATIBLE_API_KEY", "private-compatible");
    }

    @Test
    void multipleTerminalsShareTheGlobalLeaseUntilTheLastPtySettles() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("shared-workspace"));
        ProductSessionStore sessions = store("shared-sessions", workspace);
        ProductSessionStore otherCatalog = store("other-catalog", workspace);
        SessionId firstTask = SessionId.of("terminal-first");
        SessionId secondTask = SessionId.of("terminal-second");
        sessions.prepare(firstTask);
        sessions.prepare(secondTask);
        try (ProductInteractiveTerminalService terminals = new ProductInteractiveTerminalService(ignored -> ProductExecutionEnvironment.local(
                        workspace), sessions, testShellCommand())) {
            var first = terminals.open(new AppProtocol.TerminalOpenParams(firstTask.value(), 80, 24));
            var second = terminals.open(new AppProtocol.TerminalOpenParams(secondTask.value(), 80, 24));
            assertThat(WorkspaceRunLeases.tryAcquireRunLease(workspace)).isEmpty();
            terminals.close(new AppProtocol.TerminalCloseParams(first.terminal().terminalId()));
            assertThat(WorkspaceRunLeases.tryAcquireRunLease(workspace)).isEmpty();
            terminals.close(new AppProtocol.TerminalCloseParams(second.terminal().terminalId()));
            WorkspaceRunLeases.acquireRunLease(workspace).close();
        }
    }

    @Test
    void anOfflineAdmissionBlocksPtyLaunchAcrossCatalogs() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("offline-workspace")).toRealPath();
        ProductSessionStore sessions = store("terminal-catalog", workspace);
        ProductSessionStore owner = store("offline-owner", workspace);
        SessionId task = SessionId.of("terminal-offline");
        sessions.prepare(task);
        UUID occurrence = UUID.randomUUID();
        try (var lease = WorkspaceRunLeases.acquireRunLease(workspace)) {
            lease.retainAdmission(
                    new ProductWorkspaceOccupancy.Admission(occurrence, workspace, temporary.resolve("offline-owner"),
                            temporary.resolve("control"), "generation", "{}"));
        }
        try (ProductInteractiveTerminalService terminals = new ProductInteractiveTerminalService(ignored -> ProductExecutionEnvironment.local(
                        workspace), sessions, testShellCommand())) {
            assertThatThrownBy(() -> terminals.open(new AppProtocol.TerminalOpenParams(task.value(), 80, 24)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("active in this workspace");
            assertThat(terminals.list(new AppProtocol.TerminalListParams(task.value())).terminals()).isEmpty();
        } finally {
            try (var lease = WorkspaceRunLeases.resumeRunLease(workspace, occurrence)) {
                lease.releaseAdmission(occurrence);
            }
        }
    }

    @Test
    void failedPtyStartDoesNotLeakItsWorkspaceLease() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("failed-workspace"));
        ProductSessionStore sessions = store("failed-catalog", workspace);
        SessionId task = SessionId.of("terminal-failed");
        sessions.prepare(task);
        try (ProductInteractiveTerminalService terminals = new ProductInteractiveTerminalService(ignored -> ProductExecutionEnvironment.local(
                        workspace), sessions, new String[] {temporary.resolve("missing-executable").toString()})) {
            assertThatThrownBy(() -> terminals.open(new AppProtocol.TerminalOpenParams(task.value(), 80, 24)))
                .isInstanceOf(IllegalStateException.class);
            WorkspaceRunLeases.acquireRunLease(workspace).close();
        }
    }

    @Test
    void opensARealTaskScopedPtyAndProjectsBoundedIncrementalOutput() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        ProductSessionStore sessions = new ProductSessionStore(temporary.resolve("sessions"), workspace,
                new ProductModelProfile(ProductHostConfiguration.Provider.DEEPSEEK, "test-model", "off", 1_024, ProductModelProfile.OutputBudgetMode.FIXED));
        SessionId task = SessionId.of("task-terminal-test");
        sessions.prepare(task);

        try (ProductInteractiveTerminalService terminals = new ProductInteractiveTerminalService(ignored -> ProductExecutionEnvironment.local(
                        workspace), sessions, testShellCommand())) {
            assertThat(terminals.hasActive()).isFalse();
            AppProtocol.TerminalOpenResult opened =
                    terminals.open(new AppProtocol.TerminalOpenParams(task.value(), 80, 24));
            assertThat(terminals.hasActive()).isTrue();
            assertThat(opened.terminal().sessionId()).isEqualTo(task.value());
            assertThat(opened.terminal().status()).isEqualTo(AppProtocol.TerminalStatus.RUNNING);
            assertThat(terminals.list(new AppProtocol.TerminalListParams(task.value())).terminals())
                .extracting(AppProtocol.TerminalSnapshot::terminalId)
                .containsExactly(opened.terminal().terminalId());

            boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
            String command = windows ? "echo __CF_PTY_OK__\r" : "printf '__CF_PTY_OK__\\n'\n";
            assertThat(terminals
                .write(new AppProtocol.TerminalWriteParams(opened.terminal().terminalId(), command))
                .accepted())
                .isTrue();
            assertThat(terminals
                .resize(new AppProtocol.TerminalResizeParams(opened.terminal().terminalId(), 100, 30))
                .accepted())
                .isTrue();

            AppProtocol.TerminalReadResult output =
                    awaitOutput(terminals, opened.terminal().terminalId(), "__CF_PTY_OK__", Duration.ofSeconds(5));
            assertThat(output.output()).contains("__CF_PTY_OK__");
            assertThat(output.nextCursor()).isPositive();
            assertThat(output.output().length()).isLessThanOrEqualTo(AppProtocolLimits.MAX_TERMINAL_READ_CHARACTERS);
            assertThatThrownBy(() -> terminals.read(
                    new AppProtocol.TerminalReadParams(opened.terminal().terminalId(), Long.MAX_VALUE,
                            AppProtocolLimits.MAX_TERMINAL_READ_CHARACTERS)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cannot exceed");

            assertThat(terminals.close(new AppProtocol.TerminalCloseParams(opened.terminal().terminalId())).closed()).isTrue();
            assertThat(terminals.list(new AppProtocol.TerminalListParams(task.value())).terminals()).isEmpty();
            assertThat(terminals.hasActive()).isFalse();
        }
    }

    @Test
    void continuesFromOpenWithoutLosingImmediateChildOutput() throws Exception {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        String marker = "__STARTUP_OUTPUT__";
        String[] command = windows ? new String[] {"cmd.exe", "/d", "/c", "echo " + marker}
                : new String[] {"/bin/sh", "-c", "printf " + marker};
        Path workspace = Files.createDirectory(temporary.resolve("startup-workspace"));
        ProductSessionStore sessions = store("startup-sessions", workspace);
        SessionId task = SessionId.of("terminal-startup");
        sessions.prepare(task);
        try (var terminals = new ProductInteractiveTerminalService(
                ignored -> ProductExecutionEnvironment.local(workspace), sessions, command)) {
            var opened = terminals.open(new AppProtocol.TerminalOpenParams(task.value(), 80, 24));
            var displayed = new StringBuilder(opened.output());
            long cursor = opened.nextCursor();
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            do {
                var page = terminals.read(new AppProtocol.TerminalReadParams(opened.terminal().terminalId(), cursor, 4));
                assertThat(page.truncated()).isFalse();
                displayed.append(page.output());
                cursor = page.nextCursor();
                if (page.terminal().status() == AppProtocol.TerminalStatus.EXITED
                        && cursor == page.terminal().outputCursor()) {
                    assertThat(displayed.toString()).containsOnlyOnce(marker);
                    return;
                }
                if (page.output().isEmpty()) Thread.sleep(10);
            } while (System.nanoTime() < deadline);
            throw new AssertionError("Terminal did not finish its startup output");
        }
    }

    @Test
    void publishesExitedOnlyAfterThePtyReaderDrainsTrailingOutput() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"));
        Path workspace = Files.createDirectory(temporary.resolve("exit-boundary-workspace"));
        ProductSessionStore sessions = new ProductSessionStore(temporary.resolve("exit-boundary-sessions"), workspace,
                new ProductModelProfile(ProductHostConfiguration.Provider.DEEPSEEK, "test-model", "off", 1_024, ProductModelProfile.OutputBudgetMode.FIXED));
        SessionId task = SessionId.of("task-terminal-exit-boundary");
        sessions.prepare(task);

        String[] command = {"/bin/sh", "-c", "sleep 0.25; printf '__CF_TRAILING_OUTPUT__\\n'; exit 7"};
        try (ProductInteractiveTerminalService terminals = new ProductInteractiveTerminalService(ignored -> ProductExecutionEnvironment.local(
                        workspace), sessions, command)) {
            AppProtocol.TerminalOpenResult opened =
                    terminals.open(new AppProtocol.TerminalOpenParams(task.value(), 80, 24));
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            AppProtocol.TerminalReadResult latest;
            do {
                latest = terminals.read(
                        new AppProtocol.TerminalReadParams(opened.terminal().terminalId(), 0,
                                AppProtocolLimits.MAX_TERMINAL_READ_CHARACTERS));
                if (latest.terminal().status() == AppProtocol.TerminalStatus.EXITED) {
                    assertThat(latest.output()).contains("__CF_TRAILING_OUTPUT__");
                    assertThat(latest.nextCursor()).isEqualTo(latest.terminal().outputCursor());
                    assertThat(latest.terminal().exitCode()).isEqualTo(7);
                    // EXITED must not leave an otherwise idle workspace fenced.
                    try (var lease = WorkspaceRunLeases.acquireRunLease(workspace)) {
                        assertThat(lease).isNotNull();
                    }
                    return;
                }
                Thread.sleep(10);
            } while (System.nanoTime() < deadline);
            throw new AssertionError("terminal did not publish the drained EXITED boundary");
        }
    }

    private ProductSessionStore store(String name, Path workspace) {
        return new ProductSessionStore(temporary.resolve(name), workspace,
                new ProductModelProfile(ProductHostConfiguration.Provider.DEEPSEEK, "test-model", "off", 1_024, ProductModelProfile.OutputBudgetMode.FIXED));
    }

    @Test
    void launchesTheTerminalInsideTheSessionsBoundWorktree() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"));
        Path workspace = Files.createDirectory(temporary.resolve("local-workspace"));
        Path worktree = Files.createDirectory(temporary.resolve("task-worktree"));
        ProductSessionStore sessions = new ProductSessionStore(temporary.resolve("worktree-sessions"), workspace,
                new ProductModelProfile(ProductHostConfiguration.Provider.DEEPSEEK, "test-model", "off", 1_024, ProductModelProfile.OutputBudgetMode.FIXED));
        SessionId task = SessionId.of("task-worktree-terminal-test");
        ProductExecutionEnvironment environment = ProductExecutionEnvironment.worktree(worktree, task);
        sessions.bindExecutionEnvironment(task, environment);

        try (ProductInteractiveTerminalService terminals =
                new ProductInteractiveTerminalService(ignored -> environment, sessions, testShellCommand())) {
            AppProtocol.TerminalOpenResult opened =
                    terminals.open(new AppProtocol.TerminalOpenParams(task.value(), 80, 24));
            terminals.write(new AppProtocol.TerminalWriteParams(opened.terminal().terminalId(), "pwd\n"));
            AppProtocol.TerminalReadResult output = awaitOutput(terminals, opened.terminal().terminalId(),
                    worktree.toRealPath().toString(), Duration.ofSeconds(5));
            assertThat(output.output()).contains(worktree.toRealPath().toString());
        }
    }

    private static AppProtocol.TerminalReadResult awaitOutput(ProductInteractiveTerminalService terminals,
            String terminalId, String marker, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        AppProtocol.TerminalReadResult latest;
        do {
            latest = terminals.read(
                    new AppProtocol.TerminalReadParams(terminalId, 0, AppProtocolLimits.MAX_TERMINAL_READ_CHARACTERS));
            if (latest.output().contains(marker)) {
                return latest;
            }
            Thread.sleep(20);
        } while (System.nanoTime() < deadline);
        return latest;
    }

    private static String[] testShellCommand() {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        return windows ? new String[] {"cmd.exe"} : new String[] {"/bin/sh", "-i"};
    }
}
