package io.github.ohyusu.longo.appserver.store;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;

/**
 * Host-owned interactive PTY sessions scoped to persisted coding tasks.
 *
 * <p>The app server only transports bounded requests. Implementations own the
 * canonical workspace, process tree, output retention and cleanup.</p>
 */
public interface InteractiveTerminalService extends AutoCloseable {
    boolean hasActive();

    AppProtocol.TerminalListResult list(AppProtocol.TerminalListParams params);

    AppProtocol.TerminalOpenResult open(AppProtocol.TerminalOpenParams params);

    AppProtocol.TerminalReadResult read(AppProtocol.TerminalReadParams params);

    /**
     * Admits the whole request to bounded, ordered Host input without waiting for the child to read it.
     * Acceptance records local admission; process exit or explicit close can discard undelivered input.
     */
    AppProtocol.TerminalWriteResult write(AppProtocol.TerminalWriteParams params);

    AppProtocol.TerminalResizeResult resize(AppProtocol.TerminalResizeParams params);

    AppProtocol.TerminalCloseResult close(AppProtocol.TerminalCloseParams params);

    @Override
    void close();
}
