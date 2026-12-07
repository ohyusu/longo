package io.github.ohyusu.longo.producthost.terminal;

import io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits;

import java.util.Arrays;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.store.InteractiveTerminalService;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.session.ProductSessionStore;
import io.github.ohyusu.longo.producthost.session.WorkspaceRunLeases;
import io.github.ohyusu.longo.producthost.workspace.ProductExecutionEnvironment;
import com.pty4j.PtyProcess;
import com.pty4j.PtyProcessBuilder;
import com.pty4j.unix.UnixPtyProcess;
import com.sun.jna.Platform;
import com.pty4j.WinSize;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * Product Host implementation of task-scoped interactive PTY sessions.
 * A workspace lease spans the live terminal group, including asynchronous exit
 * settlement. This local PTY boundary is not a recoverable execution domain;
 * Durable Hosts must disable it.
 */
public final class ProductInteractiveTerminalService implements InteractiveTerminalService {
    private static final Duration TERMINATION_GRACE = Duration.ofSeconds(2);
    private static final Set<WorkspaceLease> RETAINED_LEASES = ConcurrentHashMap.newKeySet();
    private final Function<SessionId, ProductExecutionEnvironment> environments;
    private final ProductSessionStore sessions;
    private final String[] command;
    private final LinkedHashMap<String, Session> terminals = new LinkedHashMap<>();
    private final Map<Path, WorkspaceLease> workspaceLeases = new HashMap<>();
    private boolean closed;
    private RuntimeException cleanupFailure;

    public ProductInteractiveTerminalService(Function<SessionId, ProductExecutionEnvironment> environments,
            ProductSessionStore sessions) {
        this(environments, sessions, shellCommand());
    }

    ProductInteractiveTerminalService(Function<SessionId, ProductExecutionEnvironment> environments,
            ProductSessionStore sessions, String[] command) {
        this.environments = Objects.requireNonNull(environments, "environments");
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.command = Objects.requireNonNull(command, "command").clone();
        if (this.command.length == 0 || Arrays.stream(this.command).anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("Terminal command must be a non-empty exact argv vector");
        }
    }

    @Override
    public synchronized boolean hasActive() {
        return terminals
            .values()
            .stream()
            .anyMatch(terminal -> terminal.process.isAlive());
    }

    @Override
    public synchronized AppProtocol.TerminalListResult list(AppProtocol.TerminalListParams params) {
        requireOpen();
        return new AppProtocol.TerminalListResult(terminals
            .values()
            .stream()
            .filter(terminal -> terminal.sessionId.equals(params.sessionId()))
            .map(Session::snapshot)
            .toList());
    }

    @Override
    public synchronized AppProtocol.TerminalOpenResult open(AppProtocol.TerminalOpenParams params) {
        requireOpen();
        SessionId sessionId = SessionId.of(params.sessionId());
        if (!sessions.containsActive(sessionId)) {
            throw new IllegalArgumentException("Terminal task Session does not exist or is archived");
        }
        ProductExecutionEnvironment executionEnvironment = environments.apply(sessionId);
        Path workspace;
        try {
            workspace = executionEnvironment.workspace().toRealPath();
        } catch (IOException failure) {
            throw new IllegalStateException("Interactive terminal workspace is unavailable", failure);
        }
        if (terminals.size() >= AppProtocolLimits.MAX_TERMINAL_SESSIONS) {
            throw new IllegalStateException("Interactive terminal capacity is exhausted");
        }
        String[] command = this.command.clone();
        Map<String, String> environment = terminalEnvironment(System.getenv());
        WorkspaceLease lease = acquireWorkspace(workspace);
        AtomicBoolean released = new AtomicBoolean();
        Runnable release =
                () -> {
            if (released.compareAndSet(false, true)) {
                releaseWorkspace(lease);
            }
        };
        PtyProcess process = null;
        try {
            // Deletion owns this same lease. Revalidate after acquisition, before any child starts.
            lease.lease.requireHeld(workspace);
            ProductExecutionEnvironment current = sessions.executionEnvironmentIfPresent(sessionId)
                .orElseThrow(() -> new IllegalArgumentException("Terminal task Session does not exist or is archived"));
            if (!current.equals(executionEnvironment) || !current.workspace().toRealPath().equals(workspace)) {
                throw new IllegalStateException("Terminal task Session workspace binding changed before admission");
            }
            process = new PtyProcessBuilder(command)
                .setDirectory(workspace.toString())
                .setEnvironment(environment)
                .setInitialColumns(params.columns())
                .setInitialRows(params.rows())
                .setRedirectErrorStream(true)
                .start();
            String id = UUID.randomUUID().toString();
            Session session =
                    new Session(id, params.sessionId(), Path.of(command[0]).getFileName().toString(), process, release);
            session.startIo();
            terminals.put(id, session);
            return new AppProtocol.TerminalOpenResult(session.snapshot(), "", session.outputCursor(), false);
        } catch (IOException failure) {
            release.run();
            throw new IllegalStateException("Interactive terminal could not be opened", failure);
        } catch (RuntimeException | Error failure) {
            if (process == null) {
                release.run();
            } else {
                // A created child still owns the lease if either I/O worker fails to start.
                PtyProcess created = process;
                created.destroyForcibly();
                Thread settlement = new Thread(() -> {
                    try {
                        created.waitFor();
                        release.run();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }, "longo-terminal-start-failure");
                settlement.setDaemon(true);
                settlement.start();
            }
            throw failure;
        }
    }

    @Override
    public synchronized AppProtocol.TerminalReadResult read(AppProtocol.TerminalReadParams params) {
        requireOpen();
        return requireTerminal(params.terminalId()).read(params.cursor(), params.maxCharacters());
    }

    @Override
    public synchronized AppProtocol.TerminalWriteResult write(AppProtocol.TerminalWriteParams params) {
        requireOpen();
        Session terminal = requireTerminal(params.terminalId());
        return new AppProtocol.TerminalWriteResult(params.terminalId(), terminal.write(params.input()));
    }

    @Override
    public synchronized AppProtocol.TerminalResizeResult resize(AppProtocol.TerminalResizeParams params) {
        requireOpen();
        boolean accepted = requireTerminal(params.terminalId()).resize(params.columns(), params.rows());
        return new AppProtocol.TerminalResizeResult(params.terminalId(), params.columns(), params.rows(), accepted);
    }

    @Override
    public AppProtocol.TerminalCloseResult close(AppProtocol.TerminalCloseParams params) {
        Session removed;
        synchronized (this) {
            requireOpen();
            removed = terminals.remove(params.terminalId());
        }
        if (removed != null) {
            removed.close();
        }
        checkCleanupFailure();
        return new AppProtocol.TerminalCloseResult(params.terminalId(), removed != null);
    }

    @Override
    public void close() {
        List<Session> closing;
        synchronized (this) {
            if (closed) {
                checkCleanupFailure();
                return;
            }
            closed = true;
            closing = new ArrayList<>(terminals.values());
            terminals.clear();
        }
        closing.forEach(Session::close);
        checkCleanupFailure();
    }

    private WorkspaceLease acquireWorkspace(Path workspace) {
        WorkspaceLease lease = workspaceLeases.get(workspace);
        if (lease == null) {
            lease = new WorkspaceLease(workspace, WorkspaceRunLeases.acquireRunLease(workspace));
            workspaceLeases.put(workspace, lease);
            RETAINED_LEASES.add(lease);
        } else if (lease.references == 0) {
            throw new IllegalStateException("Interactive terminal workspace lease cleanup is unresolved");
        }
        lease.references++;
        return lease;
    }

    private synchronized void releaseWorkspace(WorkspaceLease lease) {
        if (--lease.references != 0) {
            return;
        }
        try {
            lease.lease.close();
            workspaceLeases.remove(lease.workspace, lease);
            RETAINED_LEASES.remove(lease);
        } catch (RuntimeException failure) {
            if (cleanupFailure == null) {
                cleanupFailure = failure;
            }
        }
    }

    private synchronized void checkCleanupFailure() {
        if (cleanupFailure != null) {
            throw new IllegalStateException("Interactive terminal workspace lease cleanup failed", cleanupFailure);
        }
    }

    private static final class WorkspaceLease {
        private final Path workspace;
        private final WorkspaceRunLeases.RunLease lease;
        private int references;

        private WorkspaceLease(Path workspace, WorkspaceRunLeases.RunLease lease) {
            this.workspace = workspace;
            this.lease = lease;
        }
    }

    private synchronized Session requireTerminal(String terminalId) {
        Session session = terminals.get(terminalId);
        if (session == null) {
            throw new IllegalArgumentException("Interactive terminal was not found");
        }
        return session;
    }

    private void requireOpen() {
        if (closed) {
            throw new IllegalStateException("Interactive terminal service is closed");
        }
    }

    private static String[] shellCommand() {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        if (windows) {
            String shell = System.getenv().getOrDefault("COMSPEC", "cmd.exe");
            return new String[] {shell};
        }
        String configured = System.getenv("SHELL");
        Path shell = configured == null || configured.isBlank() ? defaultUnixShell() : Path.of(configured);
        if (!shell.isAbsolute() || !Files.isRegularFile(shell) || !Files.isExecutable(shell)) {
            shell = defaultUnixShell();
        }
        return new String[] {shell.toString(), "-il"};
    }

    private static Path defaultUnixShell() {
        Path zsh = Path.of("/bin/zsh");
        return Files.isExecutable(zsh) ? zsh : Path.of("/bin/sh");
    }

    static Map<String, String> terminalEnvironment(Map<String, String> inheritedEnvironment) {
        Map<String, String> environment = new HashMap<>(Objects.requireNonNull(inheritedEnvironment, "inheritedEnvironment"));
        for (ProductHostConfiguration.Provider provider : ProductHostConfiguration.Provider.values()) {
            environment.remove(provider.apiKeyEnvironment());
        }
        environment
            .keySet()
            .removeIf(key -> key.startsWith("LONGO_")
                    || key.equals("LONGO_DESKTOP_SMOKE_API_KEY"));
        environment.put("TERM", "xterm-256color");
        environment.put("COLORTERM", "truecolor");
        return Map.copyOf(environment);
    }

    private static final class Session {
        private final String terminalId;
        private final String sessionId;
        private final String title;
        private final PtyProcess process;
        private final Reader reader;
        private final OutputStream physicalInput;
        private final Writer writer;
        private final Runnable releaseWorkspace;
        private final CompletableFuture<Void> exitSettlement = new CompletableFuture<>();
        private final StringBuilder output = new StringBuilder();
        private final StringBuilder pendingInput = new StringBuilder();
        private int inFlightInputCharacters;
        private volatile boolean inputClosed;
        private long baseCursor;
        private long outputCursor;
        private int exitCode = -1;
        private boolean closing;
        private boolean leaseReleased;

        private Session(String terminalId, String sessionId, String title, PtyProcess process,
                Runnable releaseWorkspace) {
            this.terminalId = terminalId;
            this.sessionId = sessionId;
            this.title = title;
            this.process = process;
            InputStream output;
            if (Platform.isLinux() && process instanceof UnixPtyProcess unix) {
                LinuxTerminalIo streams = LinuxTerminalIo.open(unix, () -> inputClosed);
                output = streams.output();
                this.physicalInput = streams.input();
            } else {
                output = process.getInputStream();
                this.physicalInput = process.getOutputStream();
            }
            this.reader = new InputStreamReader(output, StandardCharsets.UTF_8);
            this.writer = new OutputStreamWriter(physicalInput, StandardCharsets.UTF_8);
            this.releaseWorkspace = releaseWorkspace;
        }

        private void startIo() {
            boolean readerStarted = false;
            try {
                Thread readerThread = new Thread(this::readLoop, "longo-terminal-" + terminalId);
                readerThread.setDaemon(true);
                readerThread.start();
                readerStarted = true;
                Thread writerThread = new Thread(this::writeLoop, "longo-terminal-input-" + terminalId);
                writerThread.setDaemon(true);
                writerThread.start();
            } catch (RuntimeException | Error failure) {
                stopInput();
                closeInputWriter();
                if (!readerStarted) {
                    closeOutputReader();
                }
                throw failure;
            }
        }

        private void readLoop() {
            char[] buffer = new char[8_192];
            try {
                int count;
                while ((count = reader.read(buffer)) >= 0) {
                    if (count > 0) {
                        append(buffer, count);
                    }
                }
            } catch (IOException ignored) {
                // Process exit closes the PTY stream. Lifecycle is settled below.
            } finally {
                stopInput();
                closeOutputReader();
                settleExit();
            }
        }

        private void writeLoop() {
            try {
                while (true) {
                    String input;
                    synchronized (this) {
                        while (pendingInput.isEmpty() && !inputClosed) {
                            wait();
                        }
                        if (inputClosed) {
                            return;
                        }
                        input = pendingInput.toString();
                        pendingInput.setLength(0);
                        inFlightInputCharacters = input.length();
                    }
                    try {
                        // A non-reading child may block here. No Session or service lock is held.
                        writer.write(input);
                        writer.flush();
                    } finally {
                        synchronized (this) {
                            inFlightInputCharacters = 0;
                        }
                    }
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (IOException ignored) {
                // Admission is permanently closed below if physical input delivery fails.
            } finally {
                stopInput();
                closeInputWriter();
            }
        }

        private void closeOutputReader() {
            try {
                reader.close();
            } catch (IOException ignored) {
                // The reader owns its stream; control requests never wait on its monitor.
            }
        }

        private void closeInputWriter() {
            try (physicalInput) {
                writer.close();
            } catch (IOException ignored) {
                // Closing a terminal can discard undelivered input.
            }
        }

        private synchronized void stopInput() {
            inputClosed = true;
            pendingInput.setLength(0);
            notifyAll();
        }

        private synchronized void append(char[] value, int count) {
            output.append(value, 0, count);
            outputCursor += count;
            int excess = output.length() - AppProtocolLimits.MAX_TERMINAL_RETAINED_CHARACTERS;
            if (excess > 0) {
                output.delete(0, excess);
                baseCursor += excess;
            }
        }

        private synchronized AppProtocol.TerminalReadResult read(long requestedCursor, int maxCharacters) {
            if (requestedCursor > outputCursor) {
                throw new IllegalArgumentException("Terminal cursor cannot exceed the current output cursor");
            }
            boolean truncated = requestedCursor < baseCursor;
            long admittedCursor = Math.max(requestedCursor, baseCursor);
            int begin = Math.toIntExact(admittedCursor - baseCursor);
            int end = Math.min(output.length(), begin + maxCharacters);
            String page = output.substring(begin, end);
            long next = baseCursor + end;
            return new AppProtocol.TerminalReadResult(snapshot(), page, next, truncated);
        }

        private synchronized boolean write(String input) {
            if (!process.isAlive() || closing || inputClosed
                    || input.length() > AppProtocolLimits.MAX_TERMINAL_WRITE_CHARACTERS
                            - pendingInput.length() - inFlightInputCharacters) {
                return false;
            }
            // Accept the whole request in order. In-flight input retains its budget until flush returns.
            pendingInput.append(input);
            notifyAll();
            return true;
        }

        private synchronized boolean resize(int columns, int rows) {
            if (!process.isAlive() || closing) {
                return false;
            }
            try {
                process.setWinSize(new WinSize(columns, rows));
                return true;
            } catch (RuntimeException failure) {
                return false;
            }
        }

        private synchronized long outputCursor() {
            return outputCursor;
        }

        private synchronized AppProtocol.TerminalSnapshot snapshot() {
            // For a readable session EXITED is also the output-cursor boundary:
            // only the reader publishes natural exit. Explicit close removes
            // the session before it can settle independently of the reader.
            int settled = exitCode;
            boolean running = settled < 0;
            return new AppProtocol.TerminalSnapshot(terminalId, sessionId, title,
                    running ? AppProtocol.TerminalStatus.RUNNING : AppProtocol.TerminalStatus.EXITED, outputCursor,
                    settled);
        }

        private void settleExit() {
            int settled;
            try {
                settled = process.waitFor();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
            boolean release;
            synchronized (this) {
                release = !leaseReleased;
                leaseReleased = true;
            }
            if (release) {
                try {
                    releaseWorkspace.run();
                    synchronized (this) {
                        exitCode = Math.max(settled, 0);
                    }
                } finally {
                    exitSettlement.complete(null);
                }
            } else {
                exitSettlement.join();
            }
        }

        private void close() {
            synchronized (this) {
                if (closing) {
                    return;
                }
                closing = true;
                stopInput();
            }
            process.destroy();
            try {
                if (!process.waitFor(TERMINATION_GRACE.toMillis(), TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(TERMINATION_GRACE.toMillis(), TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
            }
            if (!process.isAlive()) {
                settleExit();
            }
        }
    }
}
