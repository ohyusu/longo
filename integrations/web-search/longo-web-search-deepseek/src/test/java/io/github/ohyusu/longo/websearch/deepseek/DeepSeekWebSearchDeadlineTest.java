package io.github.ohyusu.longo.websearch.deepseek;

import io.github.ohyusu.longo.websearch.WebSearchContext;
import io.github.ohyusu.longo.websearch.WebSearchException;
import io.github.ohyusu.longo.websearch.WebSearchFailureKind;
import io.github.ohyusu.longo.websearch.WebSearchRequest;
import io.github.ohyusu.longo.websearch.WebSearchResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;

@Timeout(20)
class DeepSeekWebSearchDeadlineTest {
    private static final int WAIT_SECONDS = 3;

    @Test
    void absoluteDeadlineClosesAnIncompleteBodyAndPreservesUnknownOutcome() throws Exception {
        try (StalledServer server = new StalledServer()) {
            DeepSeekWebSearchBackend backend = backend(server);
            CompletableFuture<WebSearchResponse> result = backend
                .search(WebSearchRequest.of("bounded search", 1),
                        new WebSearchContext(Instant.now().plusSeconds(1), () -> false))
                .toCompletableFuture();
            try {
                server.awaitPrefix();
                Throwable failure = result.handle((ignored, problem) -> problem).get(WAIT_SECONDS, TimeUnit.SECONDS);
                assertThat(failure).isInstanceOf(WebSearchException.class);
                WebSearchException unknown = (WebSearchException) failure;
                assertThat(unknown.kind()).isEqualTo(WebSearchFailureKind.UNKNOWN);
                assertThat(unknown.providerRequestId()).isEmpty();
                server.awaitPeerClosed();
            } finally {
                result.cancel(true);
            }
        }
    }

    @Test
    void callerCancellationClosesTheReceiveBeforeItsSynchronousCallbackCanBlock() throws Exception {
        try (StalledServer server = new StalledServer()) {
            CompletableFuture<WebSearchResponse> result = backend(server)
                .search(WebSearchRequest.of("cancelled search", 1),
                        new WebSearchContext(Instant.now().plusSeconds(20), () -> false))
                .toCompletableFuture();
            CountDownLatch callbackEntered = new CountDownLatch(1);
            CountDownLatch callbackRelease = new CountDownLatch(1);
            CountDownLatch callbackFinished = new CountDownLatch(1);
            AtomicReference<Throwable> callbackFailure = new AtomicReference<>();
            AtomicReference<Throwable> cancellationFailure = new AtomicReference<>();
            AtomicReference<Boolean> cancelled = new AtomicReference<>();
            Thread cancellation = new Thread(() -> {
                try {
                    cancelled.set(result.cancel(true));
                } catch (Throwable failure) {
                    cancellationFailure.set(failure);
                }
            }, "web-search-test-cancel");
            cancellation.setDaemon(true);
            try {
                server.awaitPrefix();
                result.whenComplete((ignored, failure) -> {
                    callbackEntered.countDown();
                    try {
                        if (!callbackRelease.await(12, TimeUnit.SECONDS)) {
                            callbackFailure.set(new AssertionError("Cancellation callback was not released"));
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        callbackFailure.set(interrupted);
                    } finally {
                        callbackFinished.countDown();
                    }
                });
                cancellation.start();
                assertThat(callbackEntered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
                assertThat(result.isCancelled()).isTrue();
                server.awaitPeerClosed();
            } finally {
                callbackRelease.countDown();
                cancellation.join(2000);
                if (cancellation.isAlive()) {
                    cancellation.interrupt();
                    cancellation.join(2000);
                }
                result.cancel(true);
                assertThat(cancellation.isAlive()).as("cancellation caller exited").isFalse();
                if (callbackEntered.getCount() == 0) {
                    assertThat(callbackFinished.await(WAIT_SECONDS, TimeUnit.SECONDS))
                        .as("cancellation callback exited")
                        .isTrue();
                }
                assertThat(callbackFailure.get()).as("callback failure").isNull();
                assertThat(cancellationFailure.get()).as("cancellation failure").isNull();
            }
            assertThat(cancelled.get()).isTrue();
        }
    }

    private static DeepSeekWebSearchBackend backend(StalledServer server) {
        return DeepSeekWebSearchBackend.builder("test-key").endpoint(server.endpoint()).build();
    }

    /** Flushes a valid JSON prefix, then observes physical peer closure before fixture shutdown. */
    private static final class StalledServer implements AutoCloseable {
        private final ServerSocket listener;
        private final Thread worker;
        private final AtomicReference<Socket> accepted = new AtomicReference<>();
        private final AtomicBoolean closing = new AtomicBoolean();
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final CompletableFuture<Void> prefix = new CompletableFuture<>();
        private final CompletableFuture<Void> peerClosed = new CompletableFuture<>();

        private StalledServer() throws IOException {
            listener = new ServerSocket();
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            listener.setSoTimeout(12000);
            worker = new Thread(this::serve, "web-search-test-peer");
            worker.setDaemon(true);
            worker.start();
        }

        private URI endpoint() {
            return URI.create("http://127.0.0.1:" + listener.getLocalPort() + "/anthropic/v1/messages");
        }

        private void awaitPrefix() throws Exception {
            prefix.get(WAIT_SECONDS, TimeUnit.SECONDS);
        }

        private void awaitPeerClosed() throws Exception {
            assertThat(closing.get()).as("fixture is still open").isFalse();
            peerClosed.get(WAIT_SECONDS, TimeUnit.SECONDS);
        }

        private void serve() {
            try (Socket socket = listener.accept()) {
                accepted.set(socket);
                if (closing.get()) {
                    return;
                }
                socket.setSoTimeout(12000);
                InputStream input = socket.getInputStream();
                String headers = readHeaders(input);
                int bodyLength = 0;
                for (String line : headers.split("\r\n")) {
                    String lower = line.toLowerCase(Locale.ROOT);
                    if (lower.startsWith("content-length:")) {
                        bodyLength = Integer.parseInt(line.substring(line.indexOf(':') + 1).trim());
                    }
                    if (lower.startsWith("transfer-encoding:")) {
                        throw new IOException("Fixture expects a fixed-length request");
                    }
                }
                if (bodyLength < 0 || bodyLength > 65536 || input.readNBytes(bodyLength).length != bodyLength) {
                    throw new IOException("Fixture did not receive the complete bounded request");
                }
                byte[] body = "{\"content\":[".getBytes(StandardCharsets.UTF_8);
                String responseHeaders = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                        + "Content-Length: " + (body.length + 100) + "\r\nConnection: close\r\n\r\n";
                socket.getOutputStream().write(responseHeaders.getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().write(body);
                socket.getOutputStream().flush();
                prefix.complete(null);
                try {
                    if (input.read() != -1) {
                        throw new IOException("Unexpected request bytes after the completed request");
                    }
                } catch (SocketException reset) {
                    // A TCP reset also proves the original receive has been abandoned.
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
            int matched = 0;
            byte[] delimiter = {'\r', '\n', '\r', '\n'};
            while (bytes.size() < 65536) {
                int value = input.read();
                if (value < 0) {
                    throw new IOException("Peer closed before completing request headers");
                }
                bytes.write(value);
                if (value == delimiter[matched]) {
                    matched++;
                    if (matched == delimiter.length) {
                        return bytes.toString(StandardCharsets.US_ASCII);
                    }
                } else {
                    matched = value == delimiter[0] ? 1 : 0;
                }
            }
            throw new IOException("Request headers exceeded fixture bound");
        }

        @Override
        public void close() throws Exception {
            closing.set(true);
            listener.close();
            Socket socket = accepted.get();
            if (socket != null) {
                socket.close();
            }
            worker.join(2000);
            assertThat(worker.isAlive()).as("loopback peer exited").isFalse();
            if (failure.get() != null) {
                throw new AssertionError("Loopback fixture failed", failure.get());
            }
        }
    }
}
