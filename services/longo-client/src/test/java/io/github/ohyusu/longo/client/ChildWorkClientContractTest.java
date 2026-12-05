package io.github.ohyusu.longo.client;

import static io.github.ohyusu.longo.api.profile.EffectiveProfile.Capability.*;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.protocol.decode.CommandReceiptReader;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ChildWorkClientContractTest {
    private static final SessionRef SESSION = SessionRef.of("parent-scope", "parent-session");
    private static final TurnRef TURN = TurnRef.of(SESSION, "parent-turn");
    private static final CommandRef WORK = CommandRef.of(SESSION.scope(), "original-work");
    private static final CommandIntentInput.IntentActor ACTOR = new CommandIntentInput.IntentActor("issuer", "owner", CommandIntentInput.ActorKind.HUMAN);
    private static final Instant NOW = Instant.parse("2026-10-27T00:00:00.000001Z");
    private static final ChildTargetRef TARGET = new ChildTargetRef("approved-target", "sha256:" + "a".repeat(64));

    @Test void bothClientsPreserveExactCommandIdentityRoutesAndTypedWorkObservation() throws Exception {
        var request = new ChildSubmitRequest(new ChildDestination.NewSession(TARGET), SubmitRequest.text("child task"));
        var input = new CommandIntentInput.SubmitChild(TURN, ACTOR, request, Optional.empty());
        var accepted = receipt(input, CommandReceipt.Kind.SUBMIT_CHILD, WORK, new CommandReceipt.ChildWorkAccepted(TURN, WORK, 1));
        var response = new AtomicReference<>(new Reply(202, CommandReceiptCodec.encodeAccepted(accepted).bytes()));
        var captured = new CopyOnWriteArrayList<Request>();
        HttpServer server = server(response, captured);
        try (AgentClient client = client(server); SessionHandle handle = client.session(SESSION)) {
            var first = await(handle.submitChild(TURN, request, CommandKey.of("same-original-key")));
            assertInstanceOf(CommandReply.Accepted.class, first);
            assertEquals(CommandLookupRef.of(SESSION.scope(), CommandKey.of("same-original-key")), first.lookupRef());
            assertArrayEquals(CommandReceiptCodec.encode(accepted).bytes(), CommandReceiptCodec.encode(((CommandReply.Accepted<?>) first).receipt()).bytes());
            var sync = new SessionClient(uri(server), () -> "credential", ACTOR, Duration.ofSeconds(5));
            assertEquals(accepted, sync.command("same-original-key", input));
            for (Request actual : captured) {
                assertEquals("POST", actual.method()); assertEquals("/v1/sessions/parent-session/turns/parent-turn/child-work", actual.path());
                assertEquals(SESSION.scope(), actual.scope()); assertEquals("same-original-key", actual.key());
                assertArrayEquals(CommandIntentCodec.encodeRequest(input).bytes(), actual.body());
            }
            var work = work(TURN, WORK); response.set(new Reply(200, SessionObservationCodec.encode(work).bytes()));
            assertEquals(work, await(handle.childWork(WORK))); assertEquals(work, sync.childWork(SESSION, WORK));
            for (Request actual : captured.subList(2, 4)) {
                assertEquals("GET", actual.method()); assertEquals("/v1/sessions/parent-session/child-work/original-work", actual.path());
                assertEquals(SESSION.scope(), actual.scope()); assertNull(actual.key()); assertEquals(0, actual.body().length);
            }
            assertEquals(4, captured.size(), "No automatic resend or extra lookup");
        } finally { server.stop(0); }
    }

    @Test void followUpLinkGoalAndSettlementRevisionMustMatchTheOriginalIntent() throws Exception {
        var follow = new ChildSubmitRequest(new ChildDestination.FollowUp(WORK, 7), SubmitRequest.text("follow-up"));
        var followInput = new CommandIntentInput.SubmitChild(TURN, ACTOR, follow, Optional.empty());
        var command = CommandRef.of(SESSION.scope(), "follow-command");
        var response = new AtomicReference<>(reply(followInput, CommandReceipt.Kind.SUBMIT_CHILD, command,
                new CommandReceipt.ChildWorkAccepted(TURN, WORK, 8)));
        var captured = new CopyOnWriteArrayList<Request>(); HttpServer server = server(response, captured);
        try (AgentClient client = client(server); SessionHandle handle = client.session(SESSION)) {
            assertInstanceOf(CommandReply.Accepted.class, await(handle.submitChild(TURN, follow, CommandKey.of("follow"))));
            for (var bad : List.of(new CommandReceipt.ChildWorkAccepted(TURN, WORK, 9),
                    new CommandReceipt.ChildWorkAccepted(TURN, CommandRef.of(SESSION.scope(), "wrong-link"), 8),
                    new CommandReceipt.ChildWorkAccepted(TurnRef.of(SESSION, "wrong-turn"), WORK, 8))) {
                response.set(reply(followInput, CommandReceipt.Kind.SUBMIT_CHILD, command, bad));
                var rejected = await(handle.submitChild(TURN, follow, CommandKey.of("follow")));
                assertEquals(CommandReply.AcceptanceUnconfirmed.Reason.INVALID_REPLY, ((CommandReply.AcceptanceUnconfirmed<?>) rejected).reason());
            }
            var settlement = new ChildSettlementRequest(11, List.of(new ChildSettlementRequest.Item(WORK, Optional.empty(),
                    ChildSettlementRequest.Disposition.NOT_ADOPTED, "OWNER_STOP")));
            var input = new CommandIntentInput.SettleChildWork(TURN, ACTOR, settlement, Optional.empty());
            var settled = CommandRef.of(SESSION.scope(), "settlement");
            response.set(reply(input, CommandReceipt.Kind.SETTLE_CHILD_WORK, settled, new CommandReceipt.ChildWorkTargeted(TURN, 11)));
            assertInstanceOf(CommandReply.Accepted.class, await(handle.settleChildWork(TURN, settlement, CommandKey.of("settle"))));
            assertEquals("/v1/sessions/parent-session/turns/parent-turn/child-work/settlements", captured.get(4).path());
            assertArrayEquals(CommandIntentCodec.encodeRequest(input).bytes(), captured.get(4).body());
            response.set(reply(input, CommandReceipt.Kind.SETTLE_CHILD_WORK, settled, new CommandReceipt.ChildWorkTargeted(TURN, 12)));
            assertInstanceOf(CommandReply.AcceptanceUnconfirmed.class, await(handle.settleChildWork(TURN, settlement, CommandKey.of("settle"))));
            var sync = new SessionClient(uri(server), () -> "credential", ACTOR, Duration.ofSeconds(5));
            assertEquals(SessionClientException.Reason.INVALID_REPLY,
                    assertThrows(SessionClientException.class, () -> sync.command("settle", input)).reason());
            assertEquals(7, captured.size());
        } finally { server.stop(0); }
    }

    @Test void childObservationMustMatchOriginalCommandAndParentSessionAndUnknownShapeIsRejected() throws Exception {
        var response = new AtomicReference<>(new Reply(200, SessionObservationCodec.encode(work(TURN, WORK)).bytes()));
        var captured = new CopyOnWriteArrayList<Request>(); HttpServer server = server(response, captured);
        try (AgentClient client = client(server); SessionHandle handle = client.session(SESSION)) {
            for (var wrong : List.of(work(TURN, CommandRef.of(SESSION.scope(), "other-work")),
                    work(TurnRef.of(SessionRef.of(SESSION.scope(), "other-session"), "turn"), WORK))) {
                response.set(new Reply(200, SessionObservationCodec.encode(wrong).bytes()));
                assertReadFailure(handle.childWork(WORK), ReadFailure.Reason.INVALID_REPLY);
            }
            String malformed = new String(SessionObservationCodec.encode(work(TURN, WORK)).bytes(), StandardCharsets.UTF_8)
                    .replace("\"cfa.child-work/1\"", "\"cfa.child-work/2\"");
            response.set(new Reply(200, malformed.getBytes(StandardCharsets.UTF_8)));
            assertReadFailure(handle.childWork(WORK), ReadFailure.Reason.INVALID_REPLY);
            assertEquals(3, captured.size());
            assertThrows(IllegalArgumentException.class, () -> handle.childWork(CommandRef.of("other-scope", "work")));
            assertThrows(IllegalArgumentException.class, () -> handle.submitChild(TurnRef.of(SessionRef.of("other-scope", "s"), "t"),
                    new ChildSubmitRequest(new ChildDestination.NewSession(TARGET), SubmitRequest.text("task")), CommandKey.of("key")));
            assertEquals(3, captured.size(), "Wrong local target must not send");
        } finally { server.stop(0); }
    }

    @Test void unsupportedCommandsAndRevokedAuthorityRetainOriginalLookupWithoutRetry() throws Exception {
        var response = new AtomicReference<>(new Reply(422, error("REQUIRED_GUARANTEE_UNSUPPORTED", "ADMIT", "NOT_ACCEPTED_THIS_ATTEMPT")));
        var captured = new CopyOnWriteArrayList<Request>(); HttpServer server = server(response, captured);
        try (AgentClient client = client(server); SessionHandle handle = client.session(SESSION)) {
            var request = new ChildSubmitRequest(new ChildDestination.NewSession(TARGET), SubmitRequest.text("task"));
            var key = CommandKey.of("original"); var first = await(handle.submitChild(TURN, request, key));
            assertInstanceOf(CommandReply.Rejected.class, first); assertEquals(CommandLookupRef.of(SESSION.scope(), key), first.lookupRef());
            response.set(new Reply(403, error("FORBIDDEN", "AUTHORIZE", "UNDISCLOSED")));
            var denied = await(handle.submitChild(TURN, request, key)); assertInstanceOf(CommandReply.AcceptanceUnconfirmed.class, denied);
            assertEquals(first.lookupRef(), denied.lookupRef()); assertEquals(2, captured.size());
            response.set(new Reply(422, error("OBSERVATION_UNAVAILABLE", "OBSERVE", "UNDETERMINED")));
            assertReadFailure(handle.childWork(WORK), ReadFailure.Reason.AUTHORITY_ERROR); assertEquals(3, captured.size());
        } finally { server.stop(0); }
    }

    private static ChildWorkResponse work(TurnRef parent, CommandRef command) {
        return new ChildWorkResponse(ReadCut.of(parent.sessionRef().scope(), 4, "view", NOW), parent, command,
                CommandRef.of(parent.sessionRef().scope(), "original-work"), 1, 4, TARGET, NOW.plusSeconds(300),
                CommandLookupRef.of("target-create-scope", CommandKey.of("create-key")), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), false);
    }
    private static Reply reply(CommandIntentInput input, CommandReceipt.Kind kind, CommandRef command, CommandReceipt.Result result) throws Exception {
        return new Reply(202, CommandReceiptCodec.encodeAccepted(receipt(input, kind, command, result)).bytes());
    }
    private static CommandReceipt receipt(CommandIntentInput input, CommandReceipt.Kind kind, CommandRef command, CommandReceipt.Result result) throws Exception {
        EffectiveProfile base;
        try (var resource = ChildWorkClientContractTest.class.getResourceAsStream("/submit-accepted.json")) {
            assertNotNull(resource); base = CommandReceiptReader.readAccepted(resource.readAllBytes()).effectiveProfile();
        }
        if (!base.value().supports(SESSION_UPDATES)) base = EffectiveProfile.withSessionUpdates(base, 3);
        if (!base.value().supports(TURN_PAUSE)) base = EffectiveProfile.withTurnPauseControls(base, 4);
        base = EffectiveProfile.withChildSessions(base, 2, 10);
        return CommandReceipt.of(command, kind, IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, CommandIntentCodec.encode(input).digest()), 2, NOW, base, result);
    }
    private static HttpServer server(AtomicReference<Reply> response, List<Request> captured) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> { try (exchange) {
            captured.add(new Request(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
                    exchange.getRequestHeaders().getFirst("CFA-Command-Scope"), exchange.getRequestHeaders().getFirst("Idempotency-Key"), exchange.getRequestBody().readAllBytes()));
            Reply reply = response.get(); exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(reply.status(), reply.bytes().length); exchange.getResponseBody().write(reply.bytes());
        }}); server.start(); return server;
    }
    private static AgentClient client(HttpServer server) { return AgentClient.open(ClientOptions.of(uri(server), () -> "credential", ACTOR.issuerId(), ACTOR.subjectId(), ClientOptions.ActorKind.HUMAN, Duration.ofSeconds(5), 4_194_304, 1_048_576)); }
    private static URI uri(HttpServer server) { return URI.create("http://127.0.0.1:" + server.getAddress().getPort()); }
    private static byte[] error(String code, String phase, String knowledge) { return ("{\"apiVersion\":\"1\",\"reply\":\"error\",\"error\":{\"code\":\"" + code + "\",\"phase\":\"" + phase + "\",\"admissionKnowledge\":\"" + knowledge + "\",\"recovery\":[]}}").getBytes(StandardCharsets.UTF_8); }
    private static <T> T await(CompletionStage<T> value) throws Exception { return value.toCompletableFuture().get(5, TimeUnit.SECONDS); }
    private static void assertReadFailure(CompletionStage<?> value, ReadFailure.Reason reason) { var failure = assertThrows(ExecutionException.class, () -> await(value)); assertEquals(reason, ((ReadFailure) failure.getCause()).reason()); }
    private record Reply(int status, byte[] bytes) {}
    private record Request(String method, String path, String scope, String key, byte[] body) {}
}
