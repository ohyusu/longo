package io.github.ohyusu.longo.http;

import java.net.InetSocketAddress;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.protocol.decode.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MemoryHttpRouteTest {
    private static final SessionRef SESSION = SessionRef.of("original-scope", "original-session");
    private static final CommandIntentInput.IntentActor ACTOR = new CommandIntentInput.IntentActor("issuer", "owner", CommandIntentInput.ActorKind.HUMAN);
    private static final Set<SessionPrincipal.Permission> ALL = Set.copyOf(EnumSet.allOf(SessionPrincipal.Permission.class));
    private static final byte[] OK = "{\"apiVersion\":\"1\"}".getBytes(StandardCharsets.UTF_8);

    @Test void memoryRoutesRetainExactAuthorityKeyAndBody() throws Exception {
        var requests = new CopyOnWriteArrayList<SessionEndpoint.Request>();
        SessionEndpoint endpoint = (principal, request, current) -> {
            requests.add(request); return new SessionEndpoint.Response(200, OK);
        };
        try (SessionHttpServer server = server(endpoint, new AtomicReference<>(ALL))) {
            var scope = new MemoryScopeRef("shared-memory");
            var source = new MemorySourceRef.SubmissionSource(SESSION, CommandRef.of(SESSION.scope(), "original-submit"));
            var write = new MemoryWriteRequest(scope, Optional.empty(), MemoryWriteRequest.Kind.PREFERENCE,
                    "Keep the original source", Optional.empty(), Optional.empty(), List.of(source));
            var contribute = new CommandIntentInput.ContributeMemory(SESSION, ACTOR, write, Optional.empty());
            var revoke = new CommandIntentInput.RevokeMemorySource(SESSION, ACTOR,
                    new MemoryRevokeRequest(scope, source, 1), Optional.empty());
            assertEquals(200, request(server, "POST", "/memory/claims", "contribute-key", CommandIntentCodec.encodeRequest(contribute).bytes()).statusCode());
            assertEquals(200, request(server, "POST", "/memory/source-revocations", "revoke-key", CommandIntentCodec.encodeRequest(revoke).bytes()).statusCode());
            assertEquals(200, request(server, "GET", "/memory", null, null).statusCode());
            assertEquals(List.of(SessionEndpoint.Operation.CONTRIBUTE_MEMORY,
                    SessionEndpoint.Operation.REVOKE_MEMORY_SOURCE, SessionEndpoint.Operation.MEMORY),
                    requests.stream().map(SessionEndpoint.Request::operation).toList());
            for (var actual : requests) {
                assertEquals(Optional.of(SESSION.scope()), actual.scope());
                assertEquals(Optional.of(SESSION.sessionId()), actual.sessionId());
                assertTrue(actual.turnId().isEmpty());
            }
            assertEquals(Optional.of("contribute-key"), requests.get(0).key());
            assertEquals(Optional.of("revoke-key"), requests.get(1).key());
            assertTrue(requests.get(2).key().isEmpty());
            var reader = SelectedCommandReader.forVersion(CommandIntentCodec.INTENT_VERSION);
            assertArrayEquals(CommandIntentCodec.encode(contribute).bytes(), reader.read(requests.get(0).body().orElseThrow(),
                    new CommandReadContext.ContributeMemory(SESSION, ACTOR, Optional.empty())).canonicalIntent().bytes());
            assertArrayEquals(CommandIntentCodec.encode(revoke).bytes(), reader.read(requests.get(1).body().orElseThrow(),
                    new CommandReadContext.RevokeMemorySource(SESSION, ACTOR, Optional.empty())).canonicalIntent().bytes());
        }
    }

    @Test void independentPermissionsAndInvalidFramesCannotReachAuthority() throws Exception {
        var permissions = new AtomicReference<Set<SessionPrincipal.Permission>>(Set.of(SessionPrincipal.Permission.READ));
        AtomicInteger calls = new AtomicInteger();
        SessionEndpoint endpoint = (principal, request, current) -> {
            calls.incrementAndGet(); return new SessionEndpoint.Response(200, OK);
        };
        try (SessionHttpServer server = server(endpoint, permissions)) {
            assertEquals(200, request(server, "GET", "/memory", null, null).statusCode());
            assertEquals(1, calls.get());
            permissions.set(Set.of(SessionPrincipal.Permission.USE_MEMORY));
            assertEquals(403, request(server, "GET", "/memory", null, null).statusCode());
            permissions.set(Set.of(SessionPrincipal.Permission.READ, SessionPrincipal.Permission.USE_MEMORY));
            assertEquals(403, request(server, "POST", "/memory/claims", "key", OK).statusCode());
            assertEquals(403, request(server, "POST", "/memory/source-revocations", "key", OK).statusCode());
            permissions.set(Set.of(SessionPrincipal.Permission.CONTRIBUTE_MEMORY));
            assertEquals(403, request(server, "POST", "/memory/source-revocations", "key", OK).statusCode());
            assertEquals(400, request(server, "POST", "/memory/claims", null, OK).statusCode());
            assertEquals(400, request(server, "GET", "/memory?cursor=foreign", null, null).statusCode());
            assertEquals(404, request(server, "POST", "/memory/claims/unknown", "key", OK).statusCode());
            assertEquals(1, calls.get());
            permissions.set(Set.of(SessionPrincipal.Permission.READ, SessionPrincipal.Permission.USE_MEMORY));
            assertEquals(200, request(server, "GET", "/memory", null, null).statusCode());
            assertEquals(2, calls.get());
        }
    }

    private static SessionHttpServer server(SessionEndpoint endpoint,
            AtomicReference<Set<SessionPrincipal.Permission>> permissions) throws Exception {
        return new SessionHttpServer(endpoint, token -> Optional.of(new SessionPrincipal("tenant", "app", ACTOR,
                "sha256:" + "a".repeat(64), permissions.get())), new InetSocketAddress("127.0.0.1", 0), 2, 8);
    }
    private static HttpResponse<byte[]> request(SessionHttpServer server, String method, String suffix, String key, byte[] body) throws Exception {
        var builder = HttpRequest.newBuilder(server.uri().resolve("/v1/sessions/" + SESSION.sessionId() + suffix))
                .timeout(Duration.ofSeconds(5)).header("Authorization", "Bearer test-credential")
                .header("CFA-Command-Scope", SESSION.scope());
        if (key != null) builder.header("Idempotency-Key", key);
        if (body != null) builder.header("Content-Type", "application/json");
        return HttpClient.newHttpClient().send(builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(body)).build(), HttpResponse.BodyHandlers.ofByteArray());
    }
}
