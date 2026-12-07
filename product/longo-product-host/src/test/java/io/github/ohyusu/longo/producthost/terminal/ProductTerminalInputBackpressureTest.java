package io.github.ohyusu.longo.producthost.terminal;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import io.github.ohyusu.longo.producthost.session.ProductSessionStore;
import io.github.ohyusu.longo.producthost.session.WorkspaceRunLeases;
import io.github.ohyusu.longo.producthost.workspace.ProductExecutionEnvironment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProductTerminalInputBackpressureTest {
    @TempDir
    Path temporary;

    @Test
    void terminalCloseRemainsAvailableWhileAcceptedInputCannotDrain() throws Exception {
        assertResponsiveUnderBackpressure(false);
    }

    @Test
    void serviceCloseRemainsAvailableWhileAcceptedInputCannotDrain() throws Exception {
        assertResponsiveUnderBackpressure(true);
    }

    private void assertResponsiveUnderBackpressure(boolean closeService) throws Exception {
        try (Fixture fixture = fixture("blocked", "exec /bin/sleep 30")) {
            String terminal = fixture.terminalId;
            var accepted = fixture.request(() -> fixture.service.write(
                    new AppProtocol.TerminalWriteParams(terminal,
                            "x".repeat(AppProtocolLimits.MAX_TERMINAL_WRITE_CHARACTERS))));
            assertThat(accepted.accepted()).isTrue();
            awaitNativeWrite(terminal);

            // The physical write still occupies the budget after leaving the pending buffer.
            assertThat(fixture.request(() -> fixture.service.write(
                    new AppProtocol.TerminalWriteParams(terminal, "y"))).accepted()).isFalse();
            assertThat(fixture.request(() -> fixture.service.read(
                    new AppProtocol.TerminalReadParams(terminal, 0, 1))).terminal().status())
                    .isEqualTo(AppProtocol.TerminalStatus.RUNNING);
            assertThat(fixture.request(fixture.service::hasActive)).isTrue();
            assertThat(fixture.request(() -> fixture.service.resize(
                    new AppProtocol.TerminalResizeParams(terminal, 100, 30))).accepted()).isTrue();
            assertThat(WorkspaceRunLeases.tryAcquireRunLease(fixture.workspace)).isEmpty();

            fixture.requests.submit(() -> {
                if (closeService) {
                    fixture.service.close();
                } else {
                    assertThat(fixture.service.close(new AppProtocol.TerminalCloseParams(terminal)).closed()).isTrue();
                }
            }).get(6, TimeUnit.SECONDS);
            assertThat(fixture.child.isAlive()).isFalse();
            awaitIoSettlement(terminal);
            WorkspaceRunLeases.acquireRunLease(fixture.workspace).close();
        }
    }

    @Test
    void acceptedInputPreservesOrderUnicodeAndReleasesItsBudgetAfterDelivery() throws Exception {
        try (Fixture fixture = fixture("ordered", "exec /bin/cat")) {
            String[] parts = {"first:", "\ud83d", "\ude42", "é", "尾", ":last\n"};
            for (String part : parts) {
                assertThat(fixture.request(() -> fixture.service.write(
                        new AppProtocol.TerminalWriteParams(fixture.terminalId, part))).accepted()).isTrue();
            }
            fixture.awaitOutput("first:\ud83d\ude42é尾:last\n");
            for (int round = 0; round < 70; round++) {
                String marker = "__ROUND_" + round + "__\n";
                String input = "z".repeat(1_024) + marker;
                assertThat(fixture.request(() -> fixture.service.write(
                        new AppProtocol.TerminalWriteParams(fixture.terminalId, input))).accepted()).isTrue();
                fixture.awaitOutput(marker);
            }
            String expected = "first:\ud83d\ude42é尾:last\n";
            for (int round = 0; round < 70; round++) {
                expected += "z".repeat(1_024) + "__ROUND_" + round + "__\n";
            }
            assertThat(fixture.output.toString()).isEqualTo("__READY__\n" + expected);
        }
    }

    @Test
    void drainingBackpressureDeliversEveryAcceptedCharacterInOrder() throws Exception {
        try (Fixture fixture = fixture("draining", "while [ ! -f .read-input ]; do sleep 0.02; done; exec /bin/cat")) {
            int capacity = AppProtocolLimits.MAX_TERMINAL_WRITE_CHARACTERS;
            String marker = "__DRAIN_\ud83d\ude42é尾__\n";
            String pattern = "0123456789abcdef";
            String input = pattern.repeat((capacity + pattern.length() - 1) / pattern.length())
                    .substring(0, capacity - marker.length()) + marker;
            String terminal = fixture.terminalId;
            assertThat(fixture.request(() -> fixture.service.write(
                    new AppProtocol.TerminalWriteParams(terminal, input))).accepted()).isTrue();
            awaitNativeWrite(terminal);
            assertThat(fixture.request(() -> fixture.service.write(
                    new AppProtocol.TerminalWriteParams(terminal, "rejected"))).accepted()).isFalse();

            Files.createFile(fixture.workspace.resolve(".read-input"));
            fixture.awaitOutput(marker);
            assertThat(fixture.output.toString()).isEqualTo("__READY__\n" + input);

            // The final echo can reach the reader before the writer releases its budget.
            String next = "__NEXT__\n";
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            boolean admitted;
            do {
                admitted = fixture.request(() -> fixture.service.write(
                        new AppProtocol.TerminalWriteParams(terminal, next))).accepted();
                if (!admitted) Thread.sleep(10);
            } while (!admitted && System.nanoTime() < deadline);
            assertThat(admitted).isTrue();
            fixture.awaitOutput(next);
            assertThat(fixture.output.toString()).isEqualTo("__READY__\n" + input + next);
        }
    }

    @Test
    void naturalExitSettlesIdleInputAndOutputWorkers() throws Exception {
        try (Fixture fixture = fixture("natural", "sleep 0.2; printf '__TAIL__\\n'; exit 7")) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            AppProtocol.TerminalReadResult latest;
            do {
                latest = fixture.request(() -> fixture.service.read(
                        new AppProtocol.TerminalReadParams(fixture.terminalId, 0,
                                AppProtocolLimits.MAX_TERMINAL_READ_CHARACTERS)));
                if (latest.terminal().status() == AppProtocol.TerminalStatus.EXITED) {
                    break;
                }
                Thread.sleep(10);
            } while (System.nanoTime() < deadline);
            assertThat(latest.terminal().status()).isEqualTo(AppProtocol.TerminalStatus.EXITED);
            assertThat(latest.terminal().exitCode()).isEqualTo(7);
            assertThat(latest.output()).contains("__TAIL__");
            assertThat(fixture.request(() -> fixture.service.write(
                    new AppProtocol.TerminalWriteParams(fixture.terminalId, "late"))).accepted()).isFalse();
            awaitIoSettlement(fixture.terminalId);
            WorkspaceRunLeases.acquireRunLease(fixture.workspace).close();
        }
    }

    private Fixture fixture(String name, String body) throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"));
        Path base = Files.createDirectory(temporary.resolve(name));
        Path workspace = Files.createDirectory(base.resolve("workspace"));
        Path childPid = base.resolve("owned-child.pid");
        var sessions = new ProductSessionStore(base.resolve("sessions"), workspace,
                new ProductModelProfile(ProductHostConfiguration.Provider.DEEPSEEK, "test-model", "off", 1_024,
                        ProductModelProfile.OutputBudgetMode.FIXED));
        SessionId task = SessionId.of("terminal-" + name);
        sessions.prepare(task);
        String[] command = {"/bin/sh", "-c",
                "stty raw -echo; printf '%s\\n' $$ > \"$1\"; printf '__READY__\\n'; " + body,
                "terminal-input-test", childPid.toString()};
        var service = new ProductInteractiveTerminalService(
                ignored -> ProductExecutionEnvironment.local(workspace), sessions, command);
        var fixture = new Fixture(service, workspace);
        try {
            fixture.terminalId = service.open(new AppProtocol.TerminalOpenParams(task.value(), 80, 24))
                    .terminal().terminalId();
            fixture.awaitOutput("__READY__");
            long pid = Long.parseLong(Files.readString(childPid).trim());
            fixture.child = ProcessHandle.of(pid).orElse(null);
            return fixture;
        } catch (Exception | Error failure) {
            if (Files.exists(childPid)) {
                ProcessHandle.of(Long.parseLong(Files.readString(childPid).trim())).ifPresent(ProcessHandle::destroyForcibly);
            }
            fixture.close();
            throw failure;
        }
    }

    private static void awaitNativeWrite(String terminalId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        do {
            boolean writing = Thread.getAllStackTraces().entrySet().stream()
                    .filter(entry -> entry.getKey().getName().contains(terminalId))
                    .anyMatch(entry -> Arrays.stream(entry.getValue()).anyMatch(frame ->
                            (frame.getClassName().equals("com.pty4j.unix.Pty") && frame.getMethodName().equals("write"))
                                    || (frame.getClassName().startsWith(LinuxTerminalIo.class.getName() + "$")
                                            && frame.getMethodName().equals("awaitWritable"))));
            if (writing) {
                return;
            }
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("The real PTY did not enter a blocked physical write");
    }

    private static void awaitIoSettlement(String terminalId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        do {
            boolean active = Thread.getAllStackTraces().keySet().stream()
                    .anyMatch(thread -> thread.isAlive() && thread.getName().contains(terminalId));
            if (!active) {
                return;
            }
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Terminal I/O workers did not settle");
    }

    private static final class Fixture implements AutoCloseable {
        private final ProductInteractiveTerminalService service;
        private final Path workspace;
        private final ExecutorService requests = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "terminal-test-request-lane");
            thread.setDaemon(true);
            return thread;
        });
        private final StringBuilder output = new StringBuilder();
        private String terminalId;
        private ProcessHandle child;
        private long cursor;

        private Fixture(ProductInteractiveTerminalService service, Path workspace) {
            this.service = service;
            this.workspace = workspace;
        }

        private <T> T request(Callable<T> action) throws Exception {
            return requests.submit(action).get(1, TimeUnit.SECONDS);
        }

        private void awaitOutput(String marker) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            do {
                var result = request(() -> service.read(new AppProtocol.TerminalReadParams(
                        terminalId, cursor, AppProtocolLimits.MAX_TERMINAL_READ_CHARACTERS)));
                assertThat(result.truncated()).isFalse();
                output.append(result.output());
                cursor = result.nextCursor();
                if (output.indexOf(marker) >= 0) {
                    return;
                }
                Thread.sleep(10);
            } while (System.nanoTime() < deadline);
            throw new AssertionError("Missing real PTY output: " + marker);
        }

        @Override
        public void close() throws Exception {
            if (child != null && child.isAlive()) {
                child.destroyForcibly();
            }
            requests.shutdown();
            assertThat(requests.awaitTermination(8, TimeUnit.SECONDS)).isTrue();
            service.close();
            if (terminalId != null) {
                awaitIoSettlement(terminalId);
            }
        }
    }
}
