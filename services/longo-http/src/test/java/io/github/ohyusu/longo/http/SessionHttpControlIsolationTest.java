package io.github.ohyusu.longo.http;

import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Actual HTTP exchanges, including an unfinished body, exercise the transport isolation boundary. */
class SessionHttpControlIsolationTest {
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private static final SessionPrincipal OWNER = new SessionPrincipal("tenant", "app",
            new IntentActor("issuer", "subject", ActorKind.HUMAN), "sha256:" + "a".repeat(64),
            EnumSet.allOf(SessionPrincipal.Permission.class));

    @Test
    void blockedOrdinaryAuthorityCannotStarveCancellationOrInteractionResponse() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var controls = new AtomicInteger();
        try (var server = server((principal, request, current) -> {
            if (request.operation() == SessionEndpoint.Operation.CREATION_SCOPE) {
                entered.countDown();
                await(release);
            } else {
                assertTrue(current.test(request.operation() == SessionEndpoint.Operation.RESPOND
                        ? SessionPrincipal.Permission.RESPOND : SessionPrincipal.Permission.CANCEL_TURN));
                controls.incrementAndGet();
            }
            return response();
        })) {
            try {
                var ordinary = get(server, "/v1/session-scope");
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                var cancel = post(server, "/v1/sessions/session/turns/turn/cancel", "cancel");
                var respond = post(server, "/v1/sessions/session/turns/turn/interactions/interaction/responses", "respond");
                assertEquals(200, cancel.get(3, TimeUnit.SECONDS).statusCode());
                assertEquals(200, respond.get(3, TimeUnit.SECONDS).statusCode());
                assertEquals(2, controls.get());
                assertFalse(ordinary.isDone(), "Control completed while the original observation remained blocked");
                release.countDown();
                assertEquals(200, ordinary.get(3, TimeUnit.SECONDS).statusCode());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void incompleteOrdinaryBodyCannotConsumeControlWorkers() throws Exception {
        var bodyAuthenticated = new CountDownLatch(1);
        var submissions = new AtomicInteger();
        try (var server = new SessionHttpServer((principal, request, current) -> {
            if (request.operation() == SessionEndpoint.Operation.SUBMIT) submissions.incrementAndGet();
            return response();
        }, token -> {
            if (token.equals("body")) bodyAuthenticated.countDown();
            return Optional.of(OWNER);
        }, new InetSocketAddress("127.0.0.1", 0), 1, 1);
                var socket = new Socket("127.0.0.1", server.uri().getPort())) {
            socket.getOutputStream().write(("POST /v1/sessions/session/turns HTTP/1.1\r\n"
                    + "Host: localhost\r\nAuthorization: Bearer body\r\nCFA-Command-Scope: scope\r\n"
                    + "Idempotency-Key: body\r\nContent-Type: application/json\r\nContent-Length: 100\r\n\r\n{")
                    .getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            assertTrue(bodyAuthenticated.await(3, TimeUnit.SECONDS));
            assertEquals(200, post(server, "/v1/sessions/session/turns/turn/cancel", "cancel")
                    .get(3, TimeUnit.SECONDS).statusCode());
            assertEquals(0, submissions.get(), "An incomplete ordinary request never reached its authority");
        }
    }

    @Test
    void saturatedControlWorkersDoNotConsumeOrdinaryObservationWorkers() throws Exception {
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        try (var server = server((principal, request, current) -> {
            if (request.operation() == SessionEndpoint.Operation.CANCEL_TURN) {
                entered.countDown();
                await(release);
            }
            return response();
        })) {
            try {
                var first = post(server, "/v1/sessions/session/turns/turn/cancel", "first");
                var second = post(server, "/v1/sessions/session/turns/turn/cancel", "second");
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                assertEquals(200, get(server, "/v1/session-scope").get(3, TimeUnit.SECONDS).statusCode());
                assertFalse(first.isDone());
                assertFalse(second.isDone());
                release.countDown();
                first.get(3, TimeUnit.SECONDS);
                second.get(3, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void disconnectedObserverDoesNotInterruptOrRepeatTheAuthority() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var invocations = new AtomicInteger();
        var interrupted = new AtomicInteger();
        try (var server = server((principal, request, current) -> {
            if (request.operation() == SessionEndpoint.Operation.CREATION_SCOPE) {
                invocations.incrementAndGet();
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException stop) {
                    interrupted.incrementAndGet();
                    Thread.currentThread().interrupt();
                }
            }
            return response();
        })) {
            try {
                var ordinary = get(server, "/v1/session-scope");
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                assertTrue(ordinary.cancel(true));
                assertEquals(200, post(server, "/v1/sessions/session/turns/turn/cancel", "cancel")
                        .get(3, TimeUnit.SECONDS).statusCode());
                assertEquals(1, invocations.get());
                assertEquals(0, interrupted.get());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void releaseRevocationRetainsIndependentAuthenticationWhileOrdinaryAuthorityIsBlocked() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var revocations = new AtomicInteger();
        var operator = new ManagementPrincipal("tenant", "app", OWNER.actor(),
                Set.of(ManagementPrincipal.Permission.REVOKE_RELEASE_EXECUTION));
        try (var server = new SessionHttpServer((principal, request, current) -> {
            entered.countDown();
            await(release);
            return response();
        }, token -> token.equals("owner") ? Optional.of(OWNER) : Optional.empty(),
                (principal, request, current) -> {
                    assertEquals(ManagementEndpoint.Operation.REVOKE_RELEASE_EXECUTION, request.operation());
                    assertTrue(current.test(ManagementPrincipal.Permission.REVOKE_RELEASE_EXECUTION));
                    revocations.incrementAndGet();
                    return new ManagementEndpoint.Response(200, "{}".getBytes(StandardCharsets.UTF_8));
                }, token -> token.equals("operator") ? Optional.of(operator) : Optional.empty(),
                new InetSocketAddress("127.0.0.1", 0), 1, 1)) {
            try {
                var ordinary = get(server, "/v1/session-scope");
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                assertEquals(401, management(server, "owner").get(3, TimeUnit.SECONDS).statusCode());
                assertEquals(200, management(server, "operator").get(3, TimeUnit.SECONDS).statusCode());
                assertEquals(1, revocations.get());
                release.countDown();
                ordinary.get(3, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        }
    }

    private static SessionHttpServer server(SessionEndpoint endpoint) throws Exception {
        return new SessionHttpServer(endpoint, token -> Optional.of(OWNER),
                new InetSocketAddress("127.0.0.1", 0), 1, 1);
    }

    private static SessionEndpoint.Response response() {
        return new SessionEndpoint.Response(200, "{}".getBytes(StandardCharsets.UTF_8));
    }

    private static CompletableFuture<HttpResponse<String>> get(SessionHttpServer server, String path) {
        return CLIENT.sendAsync(HttpRequest.newBuilder(server.uri().resolve(path))
                .header("Authorization", "Bearer owner").timeout(Duration.ofSeconds(10)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static CompletableFuture<HttpResponse<String>> post(SessionHttpServer server, String path, String key) {
        return CLIENT.sendAsync(HttpRequest.newBuilder(server.uri().resolve(path))
                .header("Authorization", "Bearer owner").header("CFA-Command-Scope", "scope")
                .header("Idempotency-Key", key).header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(10)).POST(HttpRequest.BodyPublishers.ofString("{}")).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static CompletableFuture<HttpResponse<String>> management(SessionHttpServer server, String token) {
        return CLIENT.sendAsync(HttpRequest.newBuilder(server.uri().resolve("/v1/management/release-execution-revocations"))
                .header("Authorization", "Bearer " + token).header("Idempotency-Key", "revoke")
                .header("Content-Type", "application/json").timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void await(CountDownLatch release) {
        try {
            if (!release.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("Fixture was not released");
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Fixture was interrupted", stop);
        }
    }
}
