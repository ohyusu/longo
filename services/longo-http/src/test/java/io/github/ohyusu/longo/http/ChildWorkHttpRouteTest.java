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
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ChildWorkHttpRouteTest {
    private static final SessionRef SESSION = SessionRef.of("scope-original", "session-original");
    private static final TurnRef TURN = TurnRef.of(SESSION, "turn-original");
    private static final CommandIntentInput.IntentActor ACTOR = new CommandIntentInput.IntentActor("issuer", "owner", CommandIntentInput.ActorKind.HUMAN);
    private static final Set<SessionPrincipal.Permission> ALL = Set.copyOf(EnumSet.allOf(SessionPrincipal.Permission.class));
    private static final byte[] OK = "{\"apiVersion\":\"1\"}".getBytes(StandardCharsets.UTF_8);

    @Test void exactRoutesCarryOriginalScopeKeyParentAndReadCommandIdentityWithoutSynthesis() throws Exception {
        var requests = new CopyOnWriteArrayList<SessionEndpoint.Request>();
        SessionEndpoint endpoint = (principal, request, current) -> { requests.add(request); return new SessionEndpoint.Response(200, OK); };
        try (SessionHttpServer server = new SessionHttpServer(endpoint, token -> Optional.of(principal(ALL, "a")), new InetSocketAddress("127.0.0.1", 0), 2, 8)) {
            var child = new ChildSubmitRequest(new ChildDestination.NewSession(new ChildTargetRef("target", "sha256:" + "b".repeat(64))), SubmitRequest.text("exact input"));
            var submit = new CommandIntentInput.SubmitChild(TURN, ACTOR, child, Optional.empty());
            var settled = new ChildSettlementRequest(3, List.of(new ChildSettlementRequest.Item(CommandRef.of(SESSION.scope(), "work-original"), Optional.empty(), ChildSettlementRequest.Disposition.NOT_ADOPTED, "OWNER_DECLINED")));
            var settlement = new CommandIntentInput.SettleChildWork(TURN, ACTOR, settled, Optional.empty());
            assertEquals(200, request(server, "POST", "/v1/sessions/session-original/turns/turn-original/child-work", "submit-key", CommandIntentCodec.encodeRequest(submit).bytes()).statusCode());
            assertEquals(200, request(server, "POST", "/v1/sessions/session-original/turns/turn-original/child-work/settlements", "settle-key", CommandIntentCodec.encodeRequest(settlement).bytes()).statusCode());
            assertEquals(200, request(server, "GET", "/v1/sessions/session-original/child-work/work-original", null, null).statusCode());
            assertEquals(3, requests.size());
            assertEquals(SessionEndpoint.Operation.SUBMIT_CHILD, requests.get(0).operation());
            assertEquals(SessionEndpoint.Operation.SETTLE_CHILD_WORK, requests.get(1).operation());
            assertEquals(SessionEndpoint.Operation.CHILD_WORK, requests.get(2).operation());
            for (var routed : requests) { assertEquals(Optional.of(SESSION.scope()), routed.scope()); assertEquals(Optional.of(SESSION.sessionId()), routed.sessionId()); }
            assertEquals(Optional.of("submit-key"), requests.get(0).key()); assertEquals(Optional.of("settle-key"), requests.get(1).key());
            assertEquals(Optional.of(TURN.turnId()), requests.get(0).turnId()); assertEquals(Optional.of(TURN.turnId()), requests.get(1).turnId());
            assertEquals(Optional.empty(), requests.get(2).key()); assertEquals(Optional.empty(), requests.get(2).turnId());
            assertEquals(Optional.of("work-original"), requests.get(2).childCommandId());
            var submitRead = SelectedCommandReader.forVersion(CommandIntentCodec.INTENT_VERSION).read(requests.get(0).body().orElseThrow(), new CommandReadContext.SubmitChild(TURN, ACTOR, Optional.empty()));
            var settlementRead = SelectedCommandReader.forVersion(CommandIntentCodec.INTENT_VERSION).read(requests.get(1).body().orElseThrow(), new CommandReadContext.SettleChildWork(TURN, ACTOR, Optional.empty()));
            assertArrayEquals(CommandIntentCodec.encode(submit).bytes(), submitRead.canonicalIntent().bytes());
            assertArrayEquals(CommandIntentCodec.encode(settlement).bytes(), settlementRead.canonicalIntent().bytes());
        }
    }

    @Test void missingPermissionMalformedFramesAndMissingOriginalKeyNeverInvokeEndpoint() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        SessionEndpoint endpoint = (principal, request, current) -> { calls.incrementAndGet(); return new SessionEndpoint.Response(200, OK); };
        try (SessionHttpServer server = new SessionHttpServer(endpoint, token -> Optional.of(principal(Set.of(SessionPrincipal.Permission.READ), "a")), new InetSocketAddress("127.0.0.1", 0), 2, 8)) {
            String base = "/v1/sessions/session-original/turns/turn-original/child-work";
            assertEquals(403, request(server, "POST", base, "original", "{}".getBytes(StandardCharsets.UTF_8)).statusCode());
            assertEquals(403, request(server, "POST", base + "/settlements", "original", "{}".getBytes(StandardCharsets.UTF_8)).statusCode());
            assertEquals(400, request(server, "POST", base, null, "{}".getBytes(StandardCharsets.UTF_8)).statusCode());
            assertEquals(400, request(server, "POST", base, "key", "{".getBytes(StandardCharsets.UTF_8)).statusCode());
            assertEquals(400, request(server, "GET", "/v1/sessions/session-original/child-work/work-original?cursor=other", null, null).statusCode());
            assertEquals(404, request(server, "POST", base + "/unknown", "key", "{}".getBytes(StandardCharsets.UTF_8)).statusCode());
            assertEquals(0, calls.get());
        }
    }

    @Test void currentAuthorityRechecksRevocationAndStableOwnerBeforeAnyEndpointAction() throws Exception {
        for (boolean changedOwner : List.of(false, true)) {
            AtomicInteger authentication = new AtomicInteger(), actions = new AtomicInteger();
            SessionEndpoint endpoint = (principal, request, current) -> {
                if (current.test(SessionPrincipal.Permission.SUBMIT_CHILD)) { actions.incrementAndGet(); return new SessionEndpoint.Response(200, OK); }
                return new SessionEndpoint.Response(403, OK);
            };
            try (SessionHttpServer server = new SessionHttpServer(endpoint, token -> {
                if (authentication.incrementAndGet() == 1) return Optional.of(principal(ALL, "a"));
                return Optional.of(principal(changedOwner ? ALL : Set.of(SessionPrincipal.Permission.READ), changedOwner ? "c" : "a"));
            }, new InetSocketAddress("127.0.0.1", 0), 2, 8)) {
                assertEquals(403, request(server, "POST", "/v1/sessions/session-original/turns/turn-original/child-work", "key", "{}".getBytes(StandardCharsets.UTF_8)).statusCode());
                assertEquals(2, authentication.get()); assertEquals(0, actions.get());
            }
        }
    }

    private static SessionPrincipal principal(Set<SessionPrincipal.Permission> permissions, String owner) {
        return new SessionPrincipal("tenant", "app", ACTOR, "sha256:" + owner.repeat(64), permissions);
    }
    private static HttpResponse<byte[]> request(SessionHttpServer server, String method, String path, String key, byte[] body) throws Exception {
        var builder = HttpRequest.newBuilder(server.uri().resolve(path)).timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer original-credential").header("CFA-Command-Scope", SESSION.scope());
        if (key != null) builder.header("Idempotency-Key", key);
        if (body != null) builder.header("Content-Type", "application/json");
        builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
        return HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
    }
}
