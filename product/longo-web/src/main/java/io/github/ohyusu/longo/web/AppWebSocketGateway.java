package io.github.ohyusu.longo.web;

import java.io.IOException;
import io.github.ohyusu.longo.appserver.LongoAppServer;
import io.javalin.websocket.WsBinaryMessageContext;
import io.javalin.websocket.WsCloseContext;
import io.javalin.websocket.WsConfig;
import io.javalin.websocket.WsConnectContext;
import io.javalin.websocket.WsErrorContext;
import io.javalin.websocket.WsMessageContext;
import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import java.nio.ByteBuffer;
import java.nio.channels.WritePendingException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceConfigurationError;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Secure reconnectable WebSocket transport around the existing Java App
 * Protocol server. It owns bytes, ordering and replay only; semantic state
 * stays inside {@link LongoAppServer}.
 */
final class AppWebSocketGateway implements AutoCloseable {
    private static final int MAX_REPLAY_FRAMES = WebSocketEnvelopeCodec.MAX_REPLAY_FRAMES;
    private static final long MAX_REPLAY_BYTES = 8L * 1_024 * 1_024;
    private static final int MAX_VOLATILE_BATCH_FRAMES = 32;
    private static final long MAX_VOLATILE_BATCH_BYTES = 64L * 1_024;
    private static final long VOLATILE_WINDOW_MILLIS = 24;
    private static final int CLOSE_UNAUTHORIZED = 4_003;
    private static final int CLOSE_RESYNC = 4_009;
    private static final int CLOSE_REPLACED = 4_010;
    private final Object lock = new Object();
    private final BrowserSecurity security;
    private final String epoch;
    private final Supplier<LongoAppServer> servers;
    private final Consumer<Throwable> appProtocolFailures;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "compileflow-websocket-transport");
        thread.setDaemon(true);
        return thread;
    });
    private final Map<String, Connection> connections = new ConcurrentHashMap<>();
    private final ArrayDeque<ReplayFrame> replay = new ArrayDeque<>();
    private final List<String> pendingVolatile = new ArrayList<>();
    private long replayBytes;
    private long pendingVolatileBytes;
    private long sequence;
    private boolean volatileFlushScheduled;
    private boolean closed;
    private boolean protocolEnded;
    private boolean protocolCompletedNormally;
    private boolean protocolStopping;
    private Connection active;
    private AppProtocolPump pump;

    AppWebSocketGateway(BrowserSecurity security, Supplier<LongoAppServer> servers,
            Consumer<Throwable> appProtocolFailures) {
        this.security = Objects.requireNonNull(security, "security");
        this.epoch = security.epoch();
        this.servers = Objects.requireNonNull(servers, "servers");
        this.appProtocolFailures = Objects.requireNonNull(appProtocolFailures, "appProtocolFailures");
    }

    void configure(WsConfig websocket) {
        websocket.onConnect(this::connected);
        websocket.onMessage(this::message);
        websocket.onBinaryMessage(this::binary);
        websocket.onClose(this::closed);
        websocket.onError(this::failed);
    }

    private void connected(WsConnectContext context) {
        context.session.setMaxTextMessageSize(WebSocketEnvelopeCodec.MAX_MESSAGE_BYTES);
        context.session.setMaxBinaryMessageSize(0);
        context.session.setIdleTimeout(Duration.ofSeconds(60));
        context.session.setMaxOutgoingFrames(1);
        context.enableAutomaticPings(15, TimeUnit.SECONDS);
        Connection connection = new Connection(context.sessionId, context.session);
        connections.put(context.sessionId, connection);
        scheduler.schedule(connection::expireUnauthenticated, 5, TimeUnit.SECONDS);
    }

    private void message(WsMessageContext context) {
        Connection connection = connections.get(context.sessionId);
        if (connection == null) {
            context.closeSession(CLOSE_UNAUTHORIZED, "Unknown connection");
            return;
        }
        final WebSocketEnvelopeCodec.ClientMessage incoming;
        try {
            incoming = WebSocketEnvelopeCodec.decode(context.message());
        } catch (IllegalArgumentException invalid) {
            connection.close(1_007, "Invalid transport message");
            return;
        }
        if (incoming instanceof WebSocketEnvelopeCodec.ClientHello hello) {
            hello(connection, hello);
        } else if (incoming instanceof WebSocketEnvelopeCodec.AppFrame frame) {
            appFrame(connection, frame.clientFrameId(), frame.payload());
        }
    }

    private void binary(WsBinaryMessageContext context) {
        context.closeSession(1_003, "Binary messages are not supported");
    }

    private void closed(WsCloseContext context) {
        detach(context.sessionId);
    }

    private void failed(WsErrorContext context) {
        detach(context.sessionId);
    }

    private void detach(String sessionId) {
        Connection connection = connections.remove(sessionId);
        if (connection == null) {
            return;
        }
        connection.closedByPeer();
        synchronized (lock) {
            if (active == connection) {
                active = null;
            }
        }
    }

    private void hello(Connection connection, WebSocketEnvelopeCodec.ClientHello hello) {
        if (connection.authenticated() || !security.authenticateWebSocketHello(hello.capability())) {
            connection.close(CLOSE_UNAUTHORIZED, "client_hello authentication failed");
            return;
        }
        if (!hello.epoch().isEmpty() && !hello.epoch().equals(epoch)) {
            sendResyncAndClose(connection, "epoch_changed");
            return;
        }

        Connection replaced;
        synchronized (lock) {
            if (protocolEnded || protocolStopping) {
                connection.close(1_000, "App Protocol ended");
                return;
            }
            if (closed) {
                connection.close(1_001, "Java Host is shutting down");
                return;
            }
            flushVolatileLocked();
            Long cursor = hello.cursor();
            String resyncReason = cursor == null && sequence != 0
                    ? "cursor_required"
                    : cursor != null && cursor > sequence
                    ? "cursor_ahead"
                    : cursor != null && cursorExpiredLocked(cursor) ? "cursor_expired" : null;
            if (resyncReason != null) {
                // A renderer's observation cursor never owns the Agent lifecycle
                // or accepted request identities. Repair every replay gap against
                // the same Java authority, including a fresh renderer with no cursor.
                if (!connection.tryAuthenticate()) {
                    return;
                }
                connection.send(WebSocketEnvelopeCodec.resync(epoch, sequence, resyncReason));
                connection.closeAfterDrain(CLOSE_RESYNC, "Reconnect from resync cursor");
                return;
            }
            long acceptedCursor = cursor == null ? 0 : cursor;
            List<ReplayFrame> missed = replay
                .stream()
                .filter(frame -> frame.sequence() > acceptedCursor)
                .toList();
            if (!connection.tryAuthenticate()) {
                return;
            }
            if (!connection.send(WebSocketEnvelopeCodec.serverHello(epoch, connection.id(), sequence + 1))) {
                return;
            }
            for (ReplayFrame frame : missed) {
                // Reserve one hello slot for a disconnected client's bounded replay.
                // Handover candidates must still fit alongside the live controller.
                if (!connection.send(frame.message(), active == null ? MAX_REPLAY_FRAMES + 1 : MAX_REPLAY_FRAMES)) {
                    return;
                }
            }
            // A peer close can retire the queue before detach acquires the gateway lock.
            // Commit the handover only while the admitted hello and replay still belong to a live connection.
            synchronized (connection) {
                if (connection.connectionClosed) {
                    return;
                }
                replaced = active;
                active = connection;
            }
        }
        if (replaced != null && replaced != connection) {
            replaced.close(CLOSE_REPLACED, "Another local product renderer took control");
        }
    }

    private void sendResyncAndClose(Connection connection, String reason) {
        synchronized (lock) {
            if (!connection.tryAuthenticate()) {
                return;
            }
            connection.send(WebSocketEnvelopeCodec.resync(epoch, sequence, reason));
            connection.closeAfterDrain(CLOSE_RESYNC, "Reconnect from resync cursor");
        }
    }

    private void appFrame(Connection connection, String clientFrameId, String payload) {
        if (!connection.authenticated()) {
            connection.close(CLOSE_UNAUTHORIZED, "client_hello must be the first message");
            return;
        }
        synchronized (lock) {
            if (protocolEnded) {
                connection.closeAfterDrain(1_000, "App Protocol ended");
                return;
            }
            if (protocolStopping) {
                return;
            }
            if (closed || active != connection) {
                connection.close(CLOSE_REPLACED, "Connection is not the active controller");
                return;
            }
            if (pump == null) {
                try {
                    pump = new AppProtocolPump(servers.get(), this::publishAppFrame, this::protocolFailed,
                            this::protocolCompleted);
                } catch (RuntimeException | ServiceConfigurationError startupFailure) {
                    protocolFailed(startupFailure);
                    return;
                }
            }
            // The Java dispatcher and original command authorities own identity and replay.
            // Transport acceptance never retires that authority after cumulative observations.
            if (!pump.submit(payload,
                    () -> addReplayLocked(WebSocketEnvelopeCodec.clientAck(epoch, ++sequence, clientFrameId)))) {
                connection.close(1_013, "App Protocol input queue is saturated");
            }
        }
    }

    private void publishAppFrame(String payload) {
        synchronized (lock) {
            if (closed) {
                return;
            }
            long bytes = payload.getBytes(StandardCharsets.UTF_8).length;
            if (WebSocketEnvelopeCodec.volatileAppFrame(payload) && pendingVolatile.size() < MAX_VOLATILE_BATCH_FRAMES
                    && pendingVolatileBytes + bytes <= MAX_VOLATILE_BATCH_BYTES) {
                pendingVolatile.add(payload);
                pendingVolatileBytes += bytes;
                if (!volatileFlushScheduled) {
                    volatileFlushScheduled = true;
                    scheduler.schedule(this::flushVolatile, VOLATILE_WINDOW_MILLIS, TimeUnit.MILLISECONDS);
                }
                return;
            }
            flushVolatileLocked();
            String responseTarget = WebSocketEnvelopeCodec.responseTarget(payload);
            addReplayLocked(
                    responseTarget == null
                    ? WebSocketEnvelopeCodec.appFrame(epoch, ++sequence, payload)
                    : WebSocketEnvelopeCodec.appFrame(epoch, ++sequence, payload, responseTarget));
        }
    }

    private void flushVolatile() {
        synchronized (lock) {
            flushVolatileLocked();
        }
    }

    private void flushVolatileLocked() {
        volatileFlushScheduled = false;
        if (pendingVolatile.isEmpty()) {
            return;
        }
        String message = WebSocketEnvelopeCodec.appFrames(epoch, ++sequence, pendingVolatile);
        pendingVolatile.clear();
        pendingVolatileBytes = 0;
        addReplayLocked(message);
    }

    private void addReplayLocked(String message) {
        long bytes = message.getBytes(StandardCharsets.UTF_8).length;
        ReplayFrame frame = new ReplayFrame(sequence, message, bytes);
        replay.addLast(frame);
        replayBytes += bytes;
        while (replay.size() > MAX_REPLAY_FRAMES || replayBytes > MAX_REPLAY_BYTES) {
            ReplayFrame evicted = replay.removeFirst();
            replayBytes -= evicted.bytes();
        }
        Connection controller = active;
        if (controller != null && !controller.send(message)) {
            active = null;
        }
    }

    private boolean cursorExpiredLocked(long cursor) {
        if (cursor == sequence) {
            return false;
        }
        ReplayFrame first = replay.peekFirst();
        return first == null || cursor < first.sequence() - 1;
    }

    boolean shutdownIfIdle() throws IOException, InterruptedException {
        AppProtocolPump owned;
        synchronized (lock) {
            if (closed) {
                return false;
            }
            owned = pump;
            if (owned == null) {
                protocolStopping = true;
                protocolCompleted();
                return true;
            }
        }
        // Never hold the transport lock while waiting for request admission:
        // the protocol writer may need that lock to drain its bounded queue.
        if (!owned.shutdownIfIdle()) {
            return false;
        }
        synchronized (lock) {
            if (closed) {
                return false;
            }
            protocolStopping = true;
        }
        owned.awaitStopped();
        synchronized (lock) {
            return !closed && protocolEnded;
        }
    }

    /** Observation only. A failed protocol cannot prove a clean idle shutdown. */
    int idleShutdownStatus() {
        synchronized (lock) {
            if (closed || !protocolStopping) {
                return 409;
            }
            if (!protocolEnded) {
                return 202;
            }
            return protocolCompletedNormally ? 204 : 503;
        }
    }

    private void protocolCompleted() {
        synchronized (lock) {
            if (closed) {
                return;
            }
            // Completion is terminal for this Host, not a cursor reset. A new
            // renderer must not silently create a second protocol authority.
            protocolEnded = true;
            protocolCompletedNormally = true;
            flushVolatileLocked();
            for (Connection connection : connections.values()) {
                connection.closeAfterDrain(1_000, "App Protocol ended");
            }
        }
    }

    private void protocolFailed(Throwable failure) {
        Connection controller;
        synchronized (lock) {
            if (closed) {
                return;
            }
            // A failed authority is terminal for this Host. Keep its original pump and request
            // identities; another renderer cannot replace it under the same process epoch.
            protocolEnded = true;
            flushVolatileLocked();
            String message = WebSocketEnvelopeCodec.fault(epoch, ++sequence, "java_app_protocol_unavailable");
            addReplayLocked(message);
            controller = active;
        }
        if (controller != null) {
            controller.send(WebSocketEnvelopeCodec.resync(epoch, sequence, "java_app_protocol_unavailable"));
            controller.closeAfterDrain(CLOSE_RESYNC, "Java App Protocol ended");
        }
        appProtocolFailures.accept(failure);
    }

    @Override
    public void close() {
        List<Connection> ownedConnections;
        AppProtocolPump ownedPump;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            ownedPump = pump;
            pump = null;
            ownedConnections = List.copyOf(connections.values());
            connections.clear();
            active = null;
            replay.clear();
            pendingVolatile.clear();
        }
        for (Connection connection : ownedConnections) {
            connection.close(1_001, "Java Host is shutting down");
        }
        if (ownedPump != null) {
            ownedPump.close();
        }
        scheduler.shutdownNow();
    }

    private record ReplayFrame(long sequence, String message, long bytes) {}

    private final class Connection {
        private static final int MAX_PENDING_FRAMES = MAX_REPLAY_FRAMES;
        private static final long MAX_PENDING_BYTES = 12L * 1_024 * 1_024;
        private final String id;
        private final Session session;
        private final ArrayDeque<PendingSend> outbound = new ArrayDeque<>();
        private long outboundBytes;
        private boolean authenticated;
        private boolean sending;
        private boolean completionBarrierUsed;
        private boolean connectionClosed;
        private CloseRequest closeAfterDrain;

        private Connection(String id, Session session) {
            this.id = id;
            this.session = session;
        }

        String id() {
            return id;
        }

        synchronized boolean authenticated() {
            return authenticated;
        }

        synchronized boolean tryAuthenticate() {
            if (connectionClosed || authenticated) {
                return false;
            }
            authenticated = true;
            return true;
        }

        boolean send(String message) {
            return send(message, MAX_PENDING_FRAMES);
        }

        private boolean send(String message, int frameLimit) {
            boolean start;
            int bytes = message.getBytes(StandardCharsets.UTF_8).length;
            synchronized (this) {
                if (connectionClosed || outbound.size() >= frameLimit
                        || outboundBytes + bytes > MAX_PENDING_BYTES) {
                    close(1_013, "WebSocket output queue is saturated");
                    return false;
                }
                outbound.addLast(new PendingSend(message, bytes));
                outboundBytes += bytes;
                start = !sending;
                if (start) {
                    sending = true;
                }
            }
            if (start) {
                enqueueSend(this::dispatch);
            }
            return true;
        }

        synchronized void closeAfterDrain(int code, String reason) {
            if (connectionClosed) {
                return;
            }
            closeAfterDrain = new CloseRequest(code, reason);
            if (!sending && outbound.isEmpty()) {
                close(code, reason);
            }
        }

        void expireUnauthenticated() {
            if (beginClose(true)) {
                session.close(CLOSE_UNAUTHORIZED, "client_hello timeout", Callback.NOOP);
            }
        }

        void close(int code, String reason) {
            if (beginClose(false)) {
                session.close(code, reason, Callback.NOOP);
            }
        }

        void closedByPeer() {
            beginClose(false);
        }

        private synchronized boolean beginClose(boolean onlyIfUnauthenticated) {
            if (connectionClosed || (onlyIfUnauthenticated && authenticated)) {
                return false;
            }
            connectionClosed = true;
            outbound.clear();
            outboundBytes = 0;
            return true;
        }

        private void enqueueSend(Runnable continuation) {
            synchronized (this) {
                if (connectionClosed) {
                    return;
                }
            }
            try {
                scheduler.execute(continuation);
            } catch (RejectedExecutionException stopped) {
                close(1_001, "Java Host is shutting down");
            }
        }

        private void dispatch() {
            PendingSend next;
            synchronized (this) {
                if (connectionClosed) {
                    return;
                }
                next = outbound.peekFirst();
                if (next == null) {
                    sending = false;
                    CloseRequest close = closeAfterDrain;
                    if (close != null) {
                        close(close.code(), close.reason());
                    }
                    return;
                }
            }
            session.sendText(next.message(),
                    Callback.from(() -> enqueueSend(() -> sent(next)), failure -> sendFailed(next, failure)));
        }

        private void sendFailed(PendingSend pending, Throwable failure) {
            boolean barrierAllowed;
            synchronized (this) {
                if (connectionClosed) {
                    return;
                }
                barrierAllowed = failure.getClass() == WritePendingException.class
                        && !completionBarrierUsed && outbound.peekFirst() == pending;
                if (barrierAllowed) {
                    completionBarrierUsed = true;
                }
            }
            if (!barrierAllowed) {
                close(1_011, "WebSocket send failed");
                return;
            }
            // Jetty releases its data-frame count after the application callback returns.
            // A ping uses the same serialized flusher without taking a data-frame slot.
            // Success waits for the previous completion; a terminal flusher rejects it.
            // Text dispatches share our scheduler, so this rejected callback also returns
            // before the pending text can be submitted again.
            session.sendPing(ByteBuffer.allocate(0),
                    Callback.from(() -> enqueueSend(() -> afterCompletionBarrier(pending)),
                            ignored -> close(1_011, "WebSocket send failed")));
        }

        private void afterCompletionBarrier(PendingSend pending) {
            synchronized (this) {
                if (connectionClosed || outbound.peekFirst() != pending) {
                    return;
                }
            }
            dispatch();
        }

        private void sent(PendingSend delivered) {
            synchronized (this) {
                if (connectionClosed) {
                    return;
                }
                PendingSend current = outbound.pollFirst();
                if (current == null || current != delivered) {
                    close(1_011, "WebSocket send ordering failed");
                    return;
                }
                outboundBytes -= current.bytes();
                completionBarrierUsed = false;
            }
            dispatch();
        }
    }

    private record PendingSend(String message, int bytes) {}

    private record CloseRequest(int code, String reason) {}
}
