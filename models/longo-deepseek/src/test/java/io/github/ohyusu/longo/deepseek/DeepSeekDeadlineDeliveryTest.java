package io.github.ohyusu.longo.deepseek;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(20)
class DeepSeekDeadlineDeliveryTest {
    private static final int WAIT_SECONDS = 3;
    private static final ModelRequest REQUEST = new ModelRequest(
            List.of(AgentMessage.user(MessageId.of("deadline-user"), "inspect")), List.of(), Map.of());

    @Test
    void blockedAbsoluteTimeoutCallbackCannotDelayAnotherDeadlineOrEitherReceiveCleanup() throws Exception {
        assertIndependentDeadlines(Duration.ofSeconds(1), Duration.ofSeconds(20),
                "DEEPSEEK_TIMEOUT_OUTCOME_UNKNOWN");
    }

    @Test
    void blockedIdleTimeoutCallbackCannotDelayAnotherDeadlineOrEitherReceiveCleanup() throws Exception {
        assertIndependentDeadlines(Duration.ofSeconds(20), Duration.ofMillis(500),
                "DEEPSEEK_STREAM_IDLE_TIMEOUT");
    }

    @Test
    void callerCancellationClosesTheOriginalReceiveBeforeItsSynchronousCallbackCanBlock() throws Exception {
        BlockingCallback callback = new BlockingCallback();
        CompletableFuture<Boolean> cancelled = new CompletableFuture<>();
        try (StalledServer server = new StalledServer(1);
                DeepSeekChatCompletionsModel model = model(server, Duration.ofSeconds(20), Duration.ofSeconds(20))) {
            CountDownLatch outputObserved = new CountDownLatch(1);
            CompletableFuture<ModelResponse> result = call(model, "cancel", outputObserved);
            Thread caller = new Thread(() -> {
                try {
                    cancelled.complete(result.cancel(true));
                } catch (Throwable failure) {
                    cancelled.completeExceptionally(failure);
                }
            }, "deepseek-test-cancel-caller");
            caller.setDaemon(true);
            try {
                result.whenComplete((value, failure) -> callback.block());
                Peer peer = server.peer(0);
                peer.awaitPrefix();
                assertThat(outputObserved.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
                caller.start();
                callback.awaitEntered();
                assertThat(result).isCancelled();
                peer.awaitPeerClose();
                assertThat(callback.finished.getCount()).as("cleanup occurs while the consumer is still blocked")
                        .isEqualTo(1L);
            } finally {
                callback.releaseAndAwait();
                caller.join(2000);
                if (caller.isAlive()) {
                    caller.interrupt();
                    caller.join(2000);
                }
                assertThat(caller.isAlive()).as("cancellation caller terminated").isFalse();
            }
            assertThat(await(cancelled)).isTrue();
        }
    }

    private static void assertIndependentDeadlines(Duration absolute, Duration idle, String expectedCode)
            throws Exception {
        BlockingCallback callback = new BlockingCallback();
        try (StalledServer server = new StalledServer(2);
                DeepSeekChatCompletionsModel model = model(server, absolute, idle)) {
            CountDownLatch firstOutput = new CountDownLatch(1);
            CompletableFuture<ModelResponse> first = call(model, "first", firstOutput);
            try {
                first.whenComplete((value, failure) -> callback.block());
                Peer firstPeer = server.peer(0);
                firstPeer.awaitPrefix();
                assertThat(firstOutput.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
                callback.awaitEntered();
                assertFailure(first, expectedCode);

                CountDownLatch secondOutput = new CountDownLatch(1);
                CompletableFuture<ModelResponse> second = call(model, "second", secondOutput);
                Peer secondPeer = server.peer(1);
                secondPeer.awaitPrefix();
                assertThat(secondOutput.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
                assertFailure(second, expectedCode);
                firstPeer.awaitPeerClose();
                secondPeer.awaitPeerClose();
                assertThat(callback.finished.getCount()).as("both receives close before releasing the first callback")
                        .isEqualTo(1L);
            } finally {
                callback.releaseAndAwait();
            }
        }
    }

    private static DeepSeekChatCompletionsModel model(StalledServer server, Duration absolute, Duration idle) {
        return new DeepSeekChatCompletionsModel(server.authority(), "non-secret-test-key", "deepseek-v4-flash",
                4096, false, DeepSeekReasoningEffort.LOW, absolute, idle);
    }

    private static CompletableFuture<ModelResponse> call(DeepSeekChatCompletionsModel model, String turn,
            CountDownLatch outputObserved) {
        return model.generate(REQUEST,
                new ModelCallContext(RunId.of("deadline-run"), TurnId.of(turn), Instant.now().plusSeconds(30),
                        () -> false),
                event -> outputObserved.countDown()).toCompletableFuture();
    }

    private static void assertFailure(CompletableFuture<ModelResponse> result, String code) {
        Throwable failure = assertThrows(ExecutionException.class,
                () -> result.get(WAIT_SECONDS, TimeUnit.SECONDS)).getCause();
        assertThat(failure).isInstanceOfSatisfying(ModelExecutionException.class, value -> {
            assertThat(value.kind()).isEqualTo(ModelFailureKind.UNKNOWN);
            assertThat(value.errorCode()).isEqualTo(code);
        });
    }

    private static <T> T await(CompletableFuture<T> result) throws Exception {
        return result.get(WAIT_SECONDS, TimeUnit.SECONDS);
    }

    private static final class BlockingCallback {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final CountDownLatch finished = new CountDownLatch(1);
        private final AtomicReference<Throwable> failure = new AtomicReference<>();

        private void block() {
            entered.countDown();
            try {
                if (!release.await(12, TimeUnit.SECONDS)) {
                    failure.set(new AssertionError("Completion callback was not released"));
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                failure.set(interrupted);
            } finally {
                finished.countDown();
            }
        }

        private void awaitEntered() throws InterruptedException {
            assertThat(entered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        }

        private void releaseAndAwait() throws InterruptedException {
            release.countDown();
            if (entered.getCount() == 0) {
                assertThat(finished.await(WAIT_SECONDS, TimeUnit.SECONDS)).as("completion callback exited").isTrue();
            }
            assertThat(failure.get()).as("completion callback failure").isNull();
        }
    }

    /** Both requests use one model and authority, hence the same deadline executor. */
    private static final class StalledServer implements AutoCloseable {
        private final ServerSocket listener;
        private final Thread acceptor;
        private final List<CompletableFuture<Peer>> arrivals = new ArrayList<>();
        private final List<Peer> accepted = new CopyOnWriteArrayList<>();
        private final AtomicBoolean closing = new AtomicBoolean();
        private final AtomicReference<Throwable> failure = new AtomicReference<>();

        private StalledServer(int count) throws IOException {
            listener = new ServerSocket();
            listener.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            listener.setSoTimeout(12000);
            for (int index = 0; index < count; index++) {
                arrivals.add(new CompletableFuture<>());
            }
            acceptor = new Thread(() -> {
                try {
                    for (int index = 0; index < count; index++) {
                        Socket socket = listener.accept();
                        Peer peer;
                        try {
                            peer = new Peer(socket, index);
                        } catch (Throwable problem) {
                            socket.close();
                            throw problem;
                        }
                        accepted.add(peer);
                        arrivals.get(index).complete(peer);
                    }
                } catch (Throwable problem) {
                    if (!closing.get()) {
                        failure.compareAndSet(null, problem);
                        arrivals.forEach(arrival -> arrival.completeExceptionally(problem));
                    }
                }
            }, "deepseek-test-acceptor");
            acceptor.setDaemon(true);
            acceptor.start();
        }

        private URI authority() {
            return URI.create("http://127.0.0.1:" + listener.getLocalPort());
        }

        private Peer peer(int index) throws Exception {
            return await(arrivals.get(index));
        }

        @Override
        public void close() throws Exception {
            closing.set(true);
            listener.close();
            acceptor.join(2000);
            Throwable closeFailure = failure.get();
            for (Peer peer : accepted) {
                try {
                    peer.close();
                } catch (Throwable problem) {
                    if (closeFailure == null) {
                        closeFailure = problem;
                    } else if (closeFailure != problem) {
                        closeFailure.addSuppressed(problem);
                    }
                }
            }
            assertThat(acceptor.isAlive()).as("loopback acceptor terminated").isFalse();
            if (closeFailure != null) {
                throw new AssertionError("Loopback server failed", closeFailure);
            }
        }
    }

    /** A complete initial SSE event followed by an unfinished fixed-length HTTP body. */
    private static final class Peer implements AutoCloseable {
        private final Socket socket;
        private final Thread reader;
        private final AtomicBoolean closing = new AtomicBoolean();
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final CompletableFuture<Void> prefix = new CompletableFuture<>();
        private final CompletableFuture<Void> peerClosed = new CompletableFuture<>();

        private Peer(Socket socket, int index) throws IOException {
            this.socket = socket;
            socket.setSoTimeout(12000);
            reader = new Thread(() -> serve(index), "deepseek-test-peer-" + index);
            reader.setDaemon(true);
            reader.start();
        }

        private void serve(int index) {
            try (socket) {
                InputStream input = socket.getInputStream();
                String headers = readHeaders(input);
                int bodyLength = 0;
                for (String line : headers.split("\r\n")) {
                    if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                        bodyLength = Integer.parseInt(line.substring(line.indexOf(':') + 1).trim());
                    }
                    if (line.toLowerCase(Locale.ROOT).startsWith("transfer-encoding:")) {
                        throw new IOException("Fixture expects a fixed-length request");
                    }
                }
                if (bodyLength < 0 || bodyLength > 65536 || input.readNBytes(bodyLength).length != bodyLength) {
                    throw new IOException("Fixture did not receive the complete bounded request");
                }
                byte[] body = ("data: {\"id\":\"deadline-" + index + "\",\"model\":\"deepseek-v4-flash\","
                        + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"pending\"},\"finish_reason\":null}]}\n\n")
                        .getBytes(StandardCharsets.UTF_8);
                String responseHeaders = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n"
                        + "Content-Length: " + (body.length + 100) + "\r\n\r\n";
                socket.getOutputStream().write(responseHeaders.getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().write(body);
                socket.getOutputStream().flush();
                prefix.complete(null);
                try {
                    if (input.read() != -1) {
                        throw new IOException("Unexpected data after the original complete request");
                    }
                } catch (SocketException reset) {
                    if (closing.get()) {
                        throw reset;
                    }
                    // HTTP/1.1 cancellation may reset instead of gracefully closing an unfinished body.
                }
                if (!closing.get()) {
                    peerClosed.complete(null);
                }
            } catch (Throwable problem) {
                if (!closing.get()) {
                    failure.compareAndSet(null, problem);
                    prefix.completeExceptionally(problem);
                    peerClosed.completeExceptionally(problem);
                }
            }
        }

        private static String readHeaders(InputStream input) throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            int tail = 0;
            while (bytes.size() < 65536) {
                int next = input.read();
                if (next < 0) {
                    throw new EOFException("Request ended before its headers");
                }
                bytes.write(next);
                tail = (tail << 8) | next;
                if (tail == 0x0d0a0d0a) {
                    return bytes.toString(StandardCharsets.ISO_8859_1);
                }
            }
            throw new IOException("Request headers exceeded the fixture bound");
        }

        private void awaitPrefix() throws Exception {
            await(prefix);
        }

        private void awaitPeerClose() throws Exception {
            await(peerClosed);
        }

        @Override
        public void close() throws Exception {
            closing.set(true);
            try {
                socket.close();
            } finally {
                reader.join(2000);
            }
            assertThat(reader.isAlive()).as("loopback peer reader terminated").isFalse();
            if (failure.get() != null) {
                throw new AssertionError("Loopback peer failed", failure.get());
            }
        }
    }
}
