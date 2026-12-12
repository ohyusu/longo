package io.github.ohyusu.longo.web;

import io.github.ohyusu.longo.appserver.LongoAppServer;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.channels.WritePendingException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AppWebSocketSendQueueTest {
    @Test
    void aDisconnectDuringHelloLeavesTheControllerActive() throws Exception {
        try (ConnectionProbe probe = new ConnectionProbe()) {
            probe.hello(probe.connection, 0);
            var candidateWire = new ControlledSession();
            Object candidate = probe.newConnection("closing-renderer", candidateWire);
            Method peerClosed = candidate.getClass().getDeclaredMethod("closedByPeer");
            peerClosed.setAccessible(true);
            probe.scheduler.onNextEnqueue = () -> {
                try {
                    peerClosed.invoke(candidate);
                } catch (ReflectiveOperationException failure) {
                    throw new AssertionError(failure);
                }
            };
            probe.hello(candidate, 0);
            assertThat(probe.wire.closeCodes).isEmpty();
            probe.publish("{\"notice\":\"still-active\"}");
            probe.scheduler.runNext();
            probe.scheduler.runNext();
            probe.wire.completeNext(() -> {});
            probe.scheduler.runNext();
            assertThat(candidateWire.delivered).isEmpty();
            assertThat(probe.wire.delivered.get(1)).contains("still-active");
        }
    }

    @Test
    void offlineReplayHasRoomForHelloAndEveryRetainedFrame() throws Exception {
        try (ConnectionProbe probe = new ConnectionProbe()) {
            int retained = WebSocketEnvelopeCodec.MAX_REPLAY_FRAMES;
            for (int index = 0; index < retained; index++) {
                probe.publish("{}");
            }
            probe.hello(probe.connection, 0);
            probe.scheduler.runNext();
            assertThat(probe.wire.delivered.get(0)).contains("server_hello");
            for (int sequence = 1; sequence <= retained; sequence++) {
                probe.wire.completeNext(() -> {});
                probe.scheduler.runNext();
                assertThat(probe.wire.delivered.get(sequence)).contains("\"seq\":" + sequence);
            }
            assertThat(probe.wire.closeCodes).isEmpty();
        }
    }

    @Test
    void aReplacementMustQueueItsReplayBeforeRetiringTheController() throws Exception {
        try (ConnectionProbe probe = new ConnectionProbe()) {
            int retained = 2_048;
            for (int index = 0; index < retained; index++) {
                probe.publish("{}");
            }
            probe.hello(probe.connection, retained);
            probe.scheduler.runNext();
            probe.wire.completeNext(() -> {});
            probe.scheduler.runNext();

            // The candidate has room for its hello but cannot queue the entire replay.
            var lagging = new ControlledSession();
            probe.hello(probe.newConnection("lagging", lagging), 0);
            assertThat(lagging.closeCodes).containsExactly(1_013);
            assertThat(probe.wire.closeCodes).isEmpty();

            probe.publish("{\"notice\":\"still-active\"}");
            probe.scheduler.runNext(); // the closed candidate's pending dispatch
            probe.scheduler.runNext();
            assertThat(probe.wire.delivered).hasSize(2);
            assertThat(probe.wire.delivered.get(1)).contains("still-active");

            var successor = new ControlledSession();
            probe.hello(probe.newConnection("successor", successor), retained);
            assertThat(probe.wire.closeCodes).containsExactly(4_010);
            probe.scheduler.runNext();
            successor.completeNext(() -> {});
            probe.scheduler.runNext();
            assertThat(successor.delivered).hasSize(2);
            assertThat(successor.delivered.get(0)).contains("server_hello");
            assertThat(successor.delivered.get(1)).contains("still-active");
        }
    }

    @Test
    void allTextDispatchesAreOwnedByTheTransportScheduler() throws Exception {
        try (ConnectionProbe probe = new ConnectionProbe()) {
            assertThat(probe.send("first")).isTrue();
            assertThat(probe.wire.attempts).isZero();
            probe.scheduler.runNext();
            assertThat(probe.wire.attempts).isEqualTo(1);
        }
    }

    @Test
    void retriesTheSameFrameWhenJettyHasNotRetiredThePreviousCompletion() throws Exception {
        try (ConnectionProbe probe = new ConnectionProbe()) {
            assertThat(probe.send("first")).isTrue();
            probe.scheduler.runNext();
            assertThat(probe.send("second")).isTrue();
            probe.closeAfterDrain(1_000);

            // Jetty 12.1.8 invokes the application's callback before decrementing its
            // outgoing frame count. Let the transport scheduler run in that interval.
            probe.wire.completeNext(probe.scheduler::runNext);
            assertThat(probe.wire.refused).isEqualTo(1);
            assertThat(probe.wire.delivered).containsExactly("first");
            assertThat(probe.wire.closeCodes).isEmpty();
            assertThat(probe.wire.barriers).isEqualTo(1);
            assertThat(probe.scheduler.pending()).isZero();

            probe.wire.completeBarrier();
            probe.scheduler.runNext();
            assertThat(probe.wire.delivered).containsExactly("first", "second");
            probe.wire.completeNext(() -> {});
            probe.scheduler.runNext();

            assertThat(probe.wire.attempts).isEqualTo(3);
            assertThat(probe.wire.closeCodes).containsExactly(1_000);
            assertThat(probe.scheduler.pending()).isZero();
        }
    }

    @Test
    void aSecondWritePendingAfterTheBarrierClosesWithoutAnotherRetry() throws Exception {
        try (ConnectionProbe probe = new ConnectionProbe()) {
            probe.wire.alwaysBusy = true;
            assertThat(probe.send("first")).isTrue();
            probe.scheduler.runNext();
            assertThat(probe.wire.barriers).isEqualTo(1);
            probe.wire.completeBarrier();
            probe.scheduler.runNext();

            assertThat(probe.wire.attempts).isEqualTo(2);
            assertThat(probe.wire.delivered).isEmpty();
            assertThat(probe.wire.barriers).isEqualTo(1);
            assertThat(probe.wire.closeCodes).containsExactly(1_011);
            assertThat(probe.scheduler.pending()).isZero();
        }
    }

    @Test
    void aLateBarrierCompletionCannotSendAfterClose() throws Exception {
        try (ConnectionProbe probe = new ConnectionProbe()) {
            probe.wire.alwaysBusy = true;
            assertThat(probe.send("first")).isTrue();
            probe.scheduler.runNext();
            assertThat(probe.wire.barriers).isEqualTo(1);
            probe.closeConnection(1_001);
            probe.wire.alwaysBusy = false;
            probe.wire.completeBarrier();
            probe.scheduler.runNext();

            assertThat(probe.wire.attempts).isEqualTo(1);
            assertThat(probe.wire.delivered).isEmpty();
            assertThat(probe.wire.closeCodes).containsExactly(1_001);
            assertThat(probe.scheduler.pending()).isZero();
        }
    }

    @Test
    void aBarrierDoesNotExpandThePendingFrameBudget() throws Exception {
        try (ConnectionProbe probe = new ConnectionProbe()) {
            probe.wire.alwaysBusy = true;
            assertThat(probe.send("frame-0")).isTrue();
            probe.scheduler.runNext();
            for (int index = 1; index < 2_048; index++) {
                assertThat(probe.send("frame-" + index)).isTrue();
            }
            assertThat(probe.send("overflow")).isFalse();
            probe.wire.completeBarrier();
            probe.scheduler.runNext();
            assertThat(probe.wire.attempts).isEqualTo(1);
            assertThat(probe.wire.closeCodes).containsExactly(1_013);
            assertThat(probe.scheduler.pending()).isZero();
        }
    }

    @Test
    void aTerminalWritePendingFailureRejectsTheBarrierWithoutResendingText() throws Exception {
        try (ConnectionProbe probe = new ConnectionProbe()) {
            probe.wire.failure = new WritePendingException();
            assertThat(probe.send("unknown-outcome")).isTrue();
            probe.scheduler.runNext();
            assertThat(probe.wire.attempts).isEqualTo(1);
            assertThat(probe.wire.barriers).isEqualTo(1);
            assertThat(probe.wire.closeCodes).containsExactly(1_011);
            assertThat(probe.scheduler.pending()).isZero();
        }
    }

    @Test
    void otherFailuresIncludingWrappedWritePendingAreNeverRetried() throws Exception {
        for (Throwable failure : List.of(new IOException("write outcome unavailable"),
                new CompletionException(new WritePendingException()))) {
            try (ConnectionProbe probe = new ConnectionProbe()) {
                probe.wire.failure = failure;
                assertThat(probe.send("first")).isTrue();
                probe.scheduler.runNext();
                assertThat(probe.wire.attempts).isEqualTo(1);
                assertThat(probe.wire.barriers).isZero();
                assertThat(probe.wire.closeCodes).containsExactly(1_011);
                assertThat(probe.scheduler.pending()).isZero();
            }
        }
    }

    private static final class ConnectionProbe implements AutoCloseable {
        final ControlledSession wire = new ControlledSession();
        final ManualScheduler scheduler = new ManualScheduler();
        final BrowserSecurity security = new BrowserSecurity();
        final AppWebSocketGateway gateway = new AppWebSocketGateway(security,
                () -> new LongoAppServer("send-queue-test", ignored -> {
                    throw new AssertionError("No task admission expected");
                }), ignored -> {});
        final Object connection;
        final Constructor<?> constructor;
        final Method hello;
        final Method publish;
        final Method send;
        final Method close;
        final Method closeAfterDrain;

        ConnectionProbe() throws ReflectiveOperationException {
            Field schedulerField = AppWebSocketGateway.class.getDeclaredField("scheduler");
            schedulerField.setAccessible(true);
            ((java.util.concurrent.ScheduledExecutorService) schedulerField.get(gateway)).shutdownNow();
            schedulerField.set(gateway, scheduler);
            Class<?> type = Class.forName(AppWebSocketGateway.class.getName() + "$Connection");
            constructor = type.getDeclaredConstructor(AppWebSocketGateway.class, String.class, Session.class);
            constructor.setAccessible(true);
            connection = newConnection("controlled-send", wire);
            hello = AppWebSocketGateway.class.getDeclaredMethod("hello", type, WebSocketEnvelopeCodec.ClientHello.class);
            publish = AppWebSocketGateway.class.getDeclaredMethod("publishAppFrame", String.class);
            hello.setAccessible(true);
            publish.setAccessible(true);
            send = type.getDeclaredMethod("send", String.class);
            close = type.getDeclaredMethod("close", int.class, String.class);
            closeAfterDrain = type.getDeclaredMethod("closeAfterDrain", int.class, String.class);
            send.setAccessible(true);
            close.setAccessible(true);
            closeAfterDrain.setAccessible(true);
        }

        Object newConnection(String id, ControlledSession session) throws ReflectiveOperationException {
            return constructor.newInstance(gateway, id, session.session());
        }

        void hello(Object candidate, long cursor) throws ReflectiveOperationException {
            hello.invoke(gateway, candidate, new WebSocketEnvelopeCodec.ClientHello("", cursor, ""));
        }

        void publish(String frame) throws ReflectiveOperationException {
            publish.invoke(gateway, frame);
        }

        boolean send(String value) throws ReflectiveOperationException {
            return (boolean) send.invoke(connection, value);
        }

        void closeConnection(int code) throws ReflectiveOperationException {
            close.invoke(connection, code, "test close");
        }

        void closeAfterDrain(int code) throws ReflectiveOperationException {
            closeAfterDrain.invoke(connection, code, "test drain");
        }

        @Override
        public void close() throws ReflectiveOperationException {
            closeConnection(1_001);
            gateway.close();
            security.close();
        }
    }

    private static final class ControlledSession {
        final List<String> delivered = new ArrayList<>();
        final List<Integer> closeCodes = new ArrayList<>();
        final ArrayDeque<Callback> completions = new ArrayDeque<>();
        final ArrayDeque<Callback> pingCompletions = new ArrayDeque<>();
        final AtomicInteger outgoing = new AtomicInteger();
        int attempts;
        int refused;
        int barriers;
        boolean alwaysBusy;
        Throwable failure;

        Session session() {
            return (Session) Proxy.newProxyInstance(Session.class.getClassLoader(), new Class<?>[] {Session.class},
                    (proxy, method, arguments) -> {
                        if (method.getName().equals("sendText")) {
                            attempts++;
                            Callback callback = (Callback) arguments[1];
                            if (failure != null) {
                                callback.fail(failure);
                            } else if (outgoing.incrementAndGet() > 1 || alwaysBusy) {
                                refused++;
                                try {
                                    callback.fail(new WritePendingException());
                                } finally {
                                    outgoing.decrementAndGet();
                                }
                            } else {
                                delivered.add((String) arguments[0]);
                                completions.addLast(callback);
                            }
                        } else if (method.getName().equals("sendPing")) {
                            barriers++;
                            assertThat(((ByteBuffer) arguments[0]).remaining()).isZero();
                            Callback callback = (Callback) arguments[1];
                            if (failure != null) {
                                callback.fail(failure);
                            } else {
                                pingCompletions.addLast(callback);
                            }
                        } else if (method.getName().equals("close") && arguments.length == 3) {
                            closeCodes.add((Integer) arguments[0]);
                        } else if (method.getReturnType() == boolean.class) {
                            return false;
                        }
                        return null;
                    });
        }

        void completeNext(Runnable beforeAccountingRelease) {
            Callback callback = completions.removeFirst();
            // Use Jetty's own callback wrapper, including its actual completion ordering.
            org.eclipse.jetty.util.Callback.from(org.eclipse.jetty.util.Callback.from(() -> {
                callback.succeed();
                beforeAccountingRelease.run();
            }, callback::fail), outgoing::decrementAndGet).succeeded();
        }

        void completeBarrier() {
            assertThat(outgoing).hasValue(0);
            pingCompletions.removeFirst().succeed();
        }
    }

    private static final class ManualScheduler extends ScheduledThreadPoolExecutor {
        final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
        Runnable onNextEnqueue;

        ManualScheduler() {
            super(1);
        }

        @Override
        public void execute(Runnable command) {
            tasks.addLast(command);
            if (onNextEnqueue != null) {
                Runnable action = onNextEnqueue;
                onNextEnqueue = null;
                action.run();
            }
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            throw new AssertionError("A completion barrier must not schedule retry timers");
        }

        int pending() {
            return tasks.size();
        }

        void runNext() {
            Runnable task = tasks.pollFirst();
            if (task != null) {
                task.run();
            }
        }
    }
}
