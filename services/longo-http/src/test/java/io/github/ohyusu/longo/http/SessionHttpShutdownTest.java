package io.github.ohyusu.longo.http;

import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Actual HTTP handlers deliberately keep borrowing resources after their interruption request.
 */
class SessionHttpShutdownTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void closeWaitsForBusinessAndManagementHandlers(boolean management) throws Exception {
        try (BlockedServer fixture = new BlockedServer(management)) {
            var closer = Executors.newSingleThreadExecutor();
            try {
                var closed = closer.submit(fixture.server::close);
                assertTrue(fixture.interrupted.await(5, TimeUnit.SECONDS));
                assertFalse(closed.isDone());
                assertEquals(1, fixture.completed.getCount());
                fixture.release.countDown();
                closed.get(5, TimeUnit.SECONDS);
                assertEquals(0, fixture.completed.getCount());
                fixture.server.close();
            } finally {
                fixture.release.countDown();
                closer.shutdownNow();
                assertTrue(closer.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void timeoutReportsUnconfirmedClosureAndRetainsTheOwnerForRetry() throws Exception {
        try (BlockedServer fixture = new BlockedServer(true)) {
            var failure = assertThrows(IllegalStateException.class, fixture.server::close);
            assertEquals("HTTP handler shutdown unconfirmed", failure.getMessage());
            assertEquals(1, fixture.completed.getCount());
            fixture.release.countDown();
            assertTrue(fixture.completed.await(5, TimeUnit.SECONDS));
            fixture.server.close();
            fixture.server.close();
        }
    }

    @Test
    void interruptedClosePreservesTheInterruptWithoutClaimingTermination() throws Exception {
        try (BlockedServer fixture = new BlockedServer(false)) {
            try {
                Thread.currentThread().interrupt();
                assertThrows(IllegalStateException.class, fixture.server::close);
                assertTrue(Thread.currentThread().isInterrupted());
                assertEquals(1, fixture.completed.getCount());
            } finally {
                Thread.interrupted();
            }
            fixture.release.countDown();
            assertTrue(fixture.completed.await(5, TimeUnit.SECONDS));
            fixture.server.close();
            try {
                Thread.currentThread().interrupt();
                fixture.server.close();
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        }
    }

    @Test
    void concurrentCloseCannotTreatAnotherClosersRequestAsTermination() throws Exception {
        try (BlockedServer fixture = new BlockedServer(true)) {
            var closers = Executors.newFixedThreadPool(2);
            try {
                var first = closers.submit(fixture.server::close);
                assertTrue(fixture.interrupted.await(5, TimeUnit.SECONDS));
                var secondEntered = new CountDownLatch(1);
                var second = closers.submit(() -> {
                    secondEntered.countDown();
                    fixture.server.close();
                });
                assertTrue(secondEntered.await(5, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> second.get(100, TimeUnit.MILLISECONDS));
                assertFalse(first.isDone());
                fixture.release.countDown();
                first.get(5, TimeUnit.SECONDS);
                second.get(5, TimeUnit.SECONDS);
                assertEquals(0, fixture.completed.getCount());
            } finally {
                fixture.release.countDown();
                closers.shutdownNow();
                assertTrue(closers.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }

    private static final class BlockedServer implements AutoCloseable {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch interrupted = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final CountDownLatch completed = new CountDownLatch(1);
        private final SessionHttpServer server;
        private final CompletableFuture<HttpResponse<Void>> request;

        private BlockedServer(boolean management) throws Exception {
            var actor = new IntentActor("issuer", "subject", ActorKind.HUMAN);
            var business = new SessionPrincipal("tenant", "app", actor, "sha256:" + "a".repeat(64),
                    Set.of(SessionPrincipal.Permission.READ));
            var operator =
                    new ManagementPrincipal("tenant", "app", actor,
                            Set.of(ManagementPrincipal.Permission.READ_OPERATIONS));
            server = new SessionHttpServer((principal, request, authority) -> new SessionEndpoint.Response(200,
                            borrowUntilReleased()), token -> Optional.of(business),
                    (principal, request, authority) -> new ManagementEndpoint.Response(200, borrowUntilReleased()),
                    token -> Optional.of(operator), new InetSocketAddress("127.0.0.1", 0), 1, 1);
            String path = management ? "/v1/management/release-admission-policy" : "/v1/session-scope";
            request = HttpClient
                .newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .build()
                .sendAsync(HttpRequest
                            .newBuilder(server.uri().resolve(path))
                            .header("Authorization", "Bearer owner")
                            .timeout(Duration.ofSeconds(20))
                            .GET()
                            .build(), HttpResponse.BodyHandlers.discarding());
            if (!entered.await(5, TimeUnit.SECONDS)) {
                release.countDown();
                server.close();
                throw new AssertionError("Actual HTTP handler was not reached");
            }
        }

        private byte[] borrowUntilReleased() {
            entered.countDown();
            boolean released = false;
            while (!released) {
                try {
                    release.await();
                    released = true;
                } catch (InterruptedException ignored) {
                    interrupted.countDown();
                }
            }
            completed.countDown();
            return "{}".getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public void close() throws Exception {
            release.countDown();
            server.close();
            request
                .handle((response, failure) -> null)
                .get(5, TimeUnit.SECONDS);
        }
    }
}
