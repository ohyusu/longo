package io.github.ohyusu.longo.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.ohyusu.longo.api.session.CommandKey;
import io.github.ohyusu.longo.api.session.CommandLookupRef;
import io.github.ohyusu.longo.api.session.CommandReply;
import io.github.ohyusu.longo.api.session.ReadFailure;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.SubmitRequest;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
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
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(15)
class ClientExchangeDeadlineTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(1);
    private static final int WAIT_SECONDS = 4;
    private static final SessionRef SESSION = SessionRef.of("child-scope", "session-1");
    private static final CommandIntentInput.IntentActor ACTOR =
            new CommandIntentInput.IntentActor("issuer", "alice", CommandIntentInput.ActorKind.HUMAN);

    @Test
    void asyncReadDeadlineIncludesTheBodyAndClosesTheOriginalReceive() throws Exception {
        try (StalledResponse server = new StalledResponse(200);
                AgentClient client = client(server)) {
            var read = client.creationScope();
            server.awaitPrefix();
            assertThat(failure(read)).isInstanceOfSatisfying(ReadFailure.class,
                    value -> assertThat(value.reason()).isEqualTo(ReadFailure.Reason.TRANSPORT));
            server.awaitPeerClose();
        }
    }

    @Test
    void commandBodyTimeoutRetainsTheOriginalLookupAndCannotProveRejection() throws Exception {
        try (StalledResponse server = new StalledResponse(202);
                AgentClient client = client(server)) {
            CommandKey key = CommandKey.of("original-key");
            var reply = client.session(SESSION).submit(SubmitRequest.text("hello"), key);
            server.awaitPrefix();
            var unconfirmed = await(reply);
            assertThat(unconfirmed).isInstanceOf(CommandReply.AcceptanceUnconfirmed.class);
            assertThat(((CommandReply.AcceptanceUnconfirmed<?>) unconfirmed).reason())
                    .isEqualTo(CommandReply.AcceptanceUnconfirmed.Reason.TRANSPORT);
            assertThat(unconfirmed.lookupRef()).isEqualTo(CommandLookupRef.of(SESSION.scope(), key));
            assertThat(server.requestHeaders()).startsWith("POST /v1/sessions/session-1/turns ")
                    .containsIgnoringCase("Idempotency-Key: original-key")
                    .containsIgnoringCase("CFA-Command-Scope: child-scope");
            server.awaitPeerClose();
        }
    }

    @Test
    void managementReadUsesTheSameBodyDeadlineAndReleasesItsReceive() throws Exception {
        try (StalledResponse server = new StalledResponse(200);
                ManagementClient client = ManagementClient.open(new ManagementClient.Options(
                        server.authority(), () -> "credential", "domain-1", ACTOR, TIMEOUT, 4096))) {
            var read = client.policy();
            server.awaitPrefix();
            assertThat(failure(read)).isInstanceOfSatisfying(ManagementClient.ReadFailure.class,
                    value -> assertThat(value.reason()).isEqualTo(ManagementClient.ReadFailure.Reason.TRANSPORT));
            server.awaitPeerClose();
        }
    }

    @Test
    void synchronousReadDeadlineIncludesTheBodyAndClosesTheOriginalReceive() throws Exception {
        try (StalledResponse server = new StalledResponse(200);
                BlockingRead read = new BlockingRead(() -> synchronousClient(server, TIMEOUT).creationScope())) {
            server.awaitPrefix();
            assertThat(read.awaitFailure()).isInstanceOfSatisfying(SessionClientException.class,
                    value -> assertThat(value.reason()).isEqualTo(SessionClientException.Reason.TRANSPORT));
            server.awaitPeerClose();
        }
    }

    @Test
    void cancelledConsumerAndClosedHandlesLeaveTheOriginalDeadlineResponsibleForCleanup() throws Exception {
        try (StalledResponse server = new StalledResponse(202);
                AgentClient client = client(server)) {
            var handle = client.session(SESSION);
            long started = System.nanoTime();
            var consumer = handle.submit(SubmitRequest.text("hello"), CommandKey.of("original-key"))
                    .toCompletableFuture();
            server.awaitPrefix();
            assertThat(consumer.cancel(true)).isTrue();
            handle.close();
            client.close();
            long peerClosedAt = server.awaitPeerClose();
            assertThat(consumer).isCancelled();
            assertThat(peerClosedAt - started).as("detach must not cancel the original receive before its deadline")
                    .isGreaterThanOrEqualTo(TIMEOUT.toNanos());
        }
    }

    @Test
    void interruptingASynchronousReadClosesItsOriginalReceiveBeforeTheDeadline() throws Exception {
        Duration longDeadline = Duration.ofSeconds(30);
        try (StalledResponse server = new StalledResponse(200);
                BlockingRead read = new BlockingRead(() -> synchronousClient(server, longDeadline).creationScope())) {
            server.awaitPrefix();
            read.interrupt();
            assertThat(read.awaitFailure()).isInstanceOf(InterruptedException.class);
            server.awaitPeerClose();
        }
    }

    @Test
    void alreadyInterruptedSynchronousCallerDoesNotDispatchARequest() throws Exception {
        try (StalledResponse server = new StalledResponse(200);
                BlockingRead read = new BlockingRead(() -> synchronousClient(server, TIMEOUT).creationScope(), true)) {
            assertThat(read.awaitFailure()).isInstanceOf(InterruptedException.class);
            server.assertNoRequest();
        }
    }

    @Test
    void blockedConsumerCallbackDoesNotDelayAnotherExchangeDeadlineOrSocketCleanup() throws Exception {
        CountDownLatch callbackEntered = new CountDownLatch(1);
        CountDownLatch releaseCallback = new CountDownLatch(1);
        CountDownLatch callbackFinished = new CountDownLatch(1);
        AtomicReference<Throwable> callbackFailure = new AtomicReference<>();
        try (StalledResponse first = new StalledResponse(200);
                StalledResponse second = new StalledResponse(200);
                AgentClient firstClient = client(first);
                AgentClient secondClient = client(second)) {
            var firstRead = firstClient.creationScope();
            firstRead.whenComplete((value, failure) -> {
                callbackEntered.countDown();
                try {
                    if (!releaseCallback.await(8, TimeUnit.SECONDS)) {
                        callbackFailure.set(new AssertionError("Consumer callback was not released"));
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    callbackFailure.set(interrupted);
                } finally {
                    callbackFinished.countDown();
                }
            });
            try {
                first.awaitPrefix();
                assertThat(callbackEntered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
                first.awaitPeerClose();
                var secondRead = secondClient.creationScope();
                second.awaitPrefix();
                second.awaitPeerClose();
                assertThat(failure(secondRead)).isInstanceOfSatisfying(ReadFailure.class,
                        value -> assertThat(value.reason()).isEqualTo(ReadFailure.Reason.TRANSPORT));
            } finally {
                releaseCallback.countDown();
                if (callbackEntered.getCount() == 0) {
                    assertThat(callbackFinished.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
                }
            }
            assertThat(callbackFailure.get()).isNull();
        }
    }

    private static AgentClient client(StalledResponse server) {
        return AgentClient.open(ClientOptions.of(server.authority(), () -> "credential", "issuer", "alice",
                ClientOptions.ActorKind.HUMAN, TIMEOUT, 4096, 4096));
    }

    private static SessionClient synchronousClient(StalledResponse server, Duration timeout) {
        return new SessionClient(server.authority(), () -> "credential", ACTOR, timeout);
    }

    private static Throwable failure(CompletionStage<?> stage) {
        return assertThrows(ExecutionException.class,
                () -> stage.toCompletableFuture().get(WAIT_SECONDS, TimeUnit.SECONDS)).getCause();
    }

    private static <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(WAIT_SECONDS, TimeUnit.SECONDS);
    }

    @FunctionalInterface
    private interface ReadCall {
        void run() throws Exception;
    }

    private static final class BlockingRead implements AutoCloseable {
        private final CompletableFuture<Throwable> failure = new CompletableFuture<>();
        private final Thread thread;

        private BlockingRead(ReadCall call) {
            this(call, false);
        }

        private BlockingRead(ReadCall call, boolean initiallyInterrupted) {
            thread = new Thread(() -> {
                if (initiallyInterrupted) {
                    Thread.currentThread().interrupt();
                }
                try {
                    call.run();
                    failure.complete(null);
                } catch (Throwable problem) {
                    failure.complete(problem);
                } finally {
                    Thread.interrupted();
                }
            }, "cfa-client-blocking-read");
            thread.setDaemon(true);
            thread.start();
        }

        private Throwable awaitFailure() throws Exception {
            return await(failure);
        }

        private void interrupt() {
            thread.interrupt();
        }

        @Override
        public void close() throws Exception {
            thread.interrupt();
            thread.join(2000);
            assertThat(thread.isAlive()).as("synchronous caller terminated").isFalse();
        }
    }

    /**
     * One loopback HTTP/1.1 response whose declared body never completes.
     * Only a peer EOF/reset counts as transport cleanup; fixture timeout/close never does.
     */
    private static final class StalledResponse implements AutoCloseable {
        private static final byte[] PREFIX = "{\"apiVersion\":\"1\",".getBytes(StandardCharsets.UTF_8);
        private final ServerSocket listener;
        private final Thread thread;
        private final AtomicReference<Socket> accepted = new AtomicReference<>();
        private final AtomicReference<Throwable> fixtureFailure = new AtomicReference<>();
        private final AtomicBoolean closing = new AtomicBoolean();
        private final CompletableFuture<Void> prefixFlushed = new CompletableFuture<>();
        private final CompletableFuture<String> requestHeaders = new CompletableFuture<>();
        private final CompletableFuture<Long> peerClosed = new CompletableFuture<>();

        private StalledResponse(int status) throws IOException {
            listener = new ServerSocket();
            listener.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            listener.setSoTimeout((WAIT_SECONDS + 1) * 1000);
            thread = new Thread(() -> serve(status), "cfa-client-stalled-response");
            thread.setDaemon(true);
            thread.start();
        }

        private URI authority() {
            return URI.create("http://127.0.0.1:" + listener.getLocalPort());
        }

        private void serve(int status) {
            try (Socket peer = listener.accept()) {
                accepted.set(peer);
                peer.setSoTimeout((WAIT_SECONDS + 1) * 1000);
                InputStream input = peer.getInputStream();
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
                requestHeaders.complete(headers);
                String responseHeaders = "HTTP/1.1 " + status + " Response\r\nContent-Type: application/json\r\n"
                        + "Content-Length: " + (PREFIX.length + 100) + "\r\n\r\n";
                peer.getOutputStream().write(responseHeaders.getBytes(StandardCharsets.US_ASCII));
                peer.getOutputStream().write(PREFIX);
                peer.getOutputStream().flush();
                prefixFlushed.complete(null);
                try {
                    if (input.read() != -1) {
                        throw new IOException("Unexpected data after the original complete request");
                    }
                } catch (SocketException peerReset) {
                    if (closing.get()) {
                        throw peerReset;
                    }
                    // An abort may reset rather than gracefully close an unfinished HTTP/1.1 response.
                }
                if (!closing.get()) {
                    peerClosed.complete(System.nanoTime());
                }
            } catch (Throwable problem) {
                if (!closing.get()) {
                    fixtureFailure.compareAndSet(null, problem);
                    prefixFlushed.completeExceptionally(problem);
                    requestHeaders.completeExceptionally(problem);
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
            await(prefixFlushed);
        }

        private void assertNoRequest() {
            assertThrows(TimeoutException.class, () -> requestHeaders.get(200, TimeUnit.MILLISECONDS));
        }

        private String requestHeaders() throws Exception {
            return await(requestHeaders);
        }

        private long awaitPeerClose() throws Exception {
            return await(peerClosed);
        }

        @Override
        public void close() throws Exception {
            closing.set(true);
            try {
                Socket peer = accepted.get();
                if (peer != null) {
                    peer.close();
                }
            } finally {
                listener.close();
                thread.join(2000);
            }
            assertThat(thread.isAlive()).as("loopback fixture terminated").isFalse();
            if (fixtureFailure.get() != null) {
                throw new AssertionError("Loopback fixture failed", fixtureFailure.get());
            }
        }
    }
}
