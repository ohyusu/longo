package io.github.ohyusu.longo.http;

import static org.junit.jupiter.api.Assertions.*;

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
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ModelProgressHttpTest {
    @Test void exactGetRouteRetainsReadAuthorizationAndNeverAdmitsWork() throws Exception {
        var called = new AtomicInteger();
        var owner = new SessionPrincipal("tenant", "app", new IntentActor("issuer", "subject", ActorKind.HUMAN),
                "sha256:" + "a".repeat(64), Set.of(SessionPrincipal.Permission.READ));
        try (var server = new SessionHttpServer((principal, request, current) -> {
            assertEquals(SessionEndpoint.Operation.MODEL_PROGRESS, request.operation());
            assertTrue(current.test(SessionPrincipal.Permission.READ));
            called.incrementAndGet();
            return new SessionEndpoint.Response(200, "{}".getBytes(StandardCharsets.UTF_8));
        }, token -> token.equals("owner") ? Optional.of(owner) : Optional.empty(),
                new InetSocketAddress("127.0.0.1", 0), 1, 1)) {
            var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
            var target = server.uri().resolve("/v1/sessions/session/turns/turn/model-progress");
            var request = HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(3))
                    .header("Authorization", "Bearer owner").header("CFA-Command-Scope", "scope").GET().build();
            assertEquals(200, client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
            var unauthenticated = HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(3))
                    .header("CFA-Command-Scope", "scope").GET().build();
            assertEquals(401, client.send(unauthenticated, HttpResponse.BodyHandlers.ofString()).statusCode());
            var unsupported = HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(3))
                    .header("Authorization", "Bearer owner").header("CFA-Command-Scope", "scope")
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{}")).build();
            assertNotEquals(200, client.send(unsupported, HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(1, called.get());
        }
    }

    @Test void aCurrentPrincipalWithoutReadCannotReachThePreviewOwner() throws Exception {
        var called = new AtomicInteger();
        var owner = new SessionPrincipal("tenant", "app", new IntentActor("issuer", "subject", ActorKind.HUMAN),
                "sha256:" + "a".repeat(64), Set.of(SessionPrincipal.Permission.SUBMIT));
        try (var server = new SessionHttpServer((principal, request, current) -> {
            called.incrementAndGet();
            return new SessionEndpoint.Response(200, "{}".getBytes(StandardCharsets.UTF_8));
        }, token -> Optional.of(owner), new InetSocketAddress("127.0.0.1", 0), 1, 1)) {
            var request = HttpRequest.newBuilder(server.uri().resolve("/v1/sessions/session/turns/turn/model-progress"))
                    .timeout(Duration.ofSeconds(3)).header("Authorization", "Bearer owner")
                    .header("CFA-Command-Scope", "scope").GET().build();
            assertEquals(403, HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(0, called.get());
        }
    }
}
