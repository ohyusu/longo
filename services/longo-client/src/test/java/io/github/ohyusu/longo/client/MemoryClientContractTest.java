package io.github.ohyusu.longo.client;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.protocol.decode.CommandReceiptReader;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MemoryClientContractTest {
    private static final SessionRef SESSION = SessionRef.of("original-scope", "original-session");
    private static final MemoryScopeRef MEMORY = new MemoryScopeRef("shared-memory");
    private static final CommandRef COMMAND = CommandRef.of(SESSION.scope(), "original-contribution");
    private static final MemorySourceRef SOURCE = new MemorySourceRef.SubmissionSource(SESSION, CommandRef.of(SESSION.scope(), "original-submit"));
    private static final CommandIntentInput.IntentActor ACTOR = new CommandIntentInput.IntentActor("issuer", "owner", CommandIntentInput.ActorKind.HUMAN);
    private static final Instant NOW = Instant.parse("2026-10-27T00:00:00.000001Z");

    @Test void bothClientsRetainOriginalKeyIntentAndExactMemoryObservation() throws Exception {
        var write = write("original preference");
        var input = new CommandIntentInput.ContributeMemory(SESSION, ACTOR, write, Optional.empty());
        var claim = claim(write, COMMAND, new MemoryClaimRef(MEMORY, COMMAND), 1);
        var original = receipt(input, CommandReceipt.Kind.CONTRIBUTE_MEMORY, COMMAND,
                new CommandReceipt.MemoryClaimCommitted(SESSION, claim, 1));
        var response = new AtomicReference<>(new Reply(202, CommandReceiptCodec.encodeAccepted(original).bytes()));
        var captured = new CopyOnWriteArrayList<Request>(); HttpServer server = server(response, captured);
        try (var client = client(server); var handle = client.session(SESSION)) {
            var key = CommandKey.of("original-key");
            assertEquals(original, ((CommandReply.Accepted<?>) await(handle.contributeMemory(write, key))).receipt());
            var sync = new SessionClient(uri(server), () -> "credential", ACTOR, Duration.ofSeconds(5));
            assertEquals(original, sync.command(key.value(), input));
            for (var request : captured) {
                assertEquals("POST", request.method()); assertEquals("/v1/sessions/original-session/memory/claims", request.path());
                assertEquals(SESSION.scope(), request.scope()); assertEquals(key.value(), request.key());
                assertArrayEquals(CommandIntentCodec.encodeRequest(input).bytes(), request.body());
            }
            var read = observation(SESSION, claim); response.set(new Reply(200, SessionObservationCodec.encode(read).bytes()));
            assertEquals(read, await(handle.memory())); assertEquals(read, sync.memory(SESSION));
            for (var request : captured.subList(2, 4)) {
                assertEquals("GET", request.method()); assertEquals("/v1/sessions/original-session/memory", request.path());
                assertNull(request.key()); assertEquals(0, request.body().length);
            }
            assertEquals(4, captured.size(), "No automatic resubmission or scope lookup");
        } finally { server.stop(0); }
    }

    @Test void matchingFingerprintDoesNotMakeAnUnrelatedOrAlteredReceiptValid() throws Exception {
        var write = write("required preference");
        var input = new CommandIntentInput.ContributeMemory(SESSION, ACTOR, write, Optional.empty());
        var good = claim(write, COMMAND, new MemoryClaimRef(MEMORY, COMMAND), 1);
        var response = new AtomicReference<>(new Reply(200, new byte[0]));
        var captured = new CopyOnWriteArrayList<Request>(); HttpServer server = server(response, captured);
        try (var client = client(server); var handle = client.session(SESSION)) {
            var sync = new SessionClient(uri(server), () -> "credential", ACTOR, Duration.ofSeconds(5));
            for (var bad : List.of(
                    new CommandReceipt.MemoryClaimCommitted(SessionRef.of(SESSION.scope(), "other-session"), good, 1),
                    new CommandReceipt.MemoryClaimCommitted(SESSION, claim(write("altered preference"), COMMAND, good.version().claim(), 1), 1),
                    new CommandReceipt.MemoryClaimCommitted(SESSION, claim(write, COMMAND, good.version().claim(), 2), 1))) {
                response.set(new Reply(202, CommandReceiptCodec.encodeAccepted(receipt(input,
                        CommandReceipt.Kind.CONTRIBUTE_MEMORY, COMMAND, bad)).bytes()));
                var invalid = (CommandReply.AcceptanceUnconfirmed<?>) await(handle.contributeMemory(write, CommandKey.of("original-key")));
                assertEquals(CommandReply.AcceptanceUnconfirmed.Reason.INVALID_REPLY, invalid.reason());
                assertEquals(CommandLookupRef.of(SESSION.scope(), CommandKey.of("original-key")), invalid.lookupRef());
                assertEquals(SessionClientException.Reason.INVALID_REPLY,
                        assertThrows(SessionClientException.class, () -> sync.command("original-key", input)).reason());
            }
            response.set(new Reply(200, SessionObservationCodec.encode(observation(SessionRef.of(SESSION.scope(), "other-session"), good)).bytes()));
            var failure = assertThrows(ExecutionException.class, () -> await(handle.memory()));
            assertEquals(ReadFailure.Reason.INVALID_REPLY, ((ReadFailure) failure.getCause()).reason());
            assertEquals(SessionClientException.Reason.INVALID_REPLY,
                    assertThrows(SessionClientException.class, () -> sync.memory(SESSION)).reason());
            assertEquals(8, captured.size(), "Invalid replies never trigger a hidden retry");
        } finally { server.stop(0); }
    }

    @Test void sourceRevocationRequiresOriginalSourceAndNextRevision() throws Exception {
        var request = new MemoryRevokeRequest(MEMORY, SOURCE, 7);
        var input = new CommandIntentInput.RevokeMemorySource(SESSION, ACTOR, request, Optional.empty());
        var command = CommandRef.of(SESSION.scope(), "original-revocation");
        var result = new CommandReceipt.MemorySourceRevoked(SESSION, MEMORY, SOURCE, "sha256:" + "a".repeat(64), 8, 9);
        var response = new AtomicReference<>(new Reply(202, CommandReceiptCodec.encodeAccepted(receipt(input,
                CommandReceipt.Kind.REVOKE_MEMORY_SOURCE, command, result)).bytes()));
        var captured = new CopyOnWriteArrayList<Request>(); HttpServer server = server(response, captured);
        try (var client = client(server); var handle = client.session(SESSION)) {
            assertInstanceOf(CommandReply.Accepted.class, await(handle.revokeMemorySource(request, CommandKey.of("original-key"))));
            assertEquals("/v1/sessions/original-session/memory/source-revocations", captured.get(0).path());
            var bad = new CommandReceipt.MemorySourceRevoked(SESSION, MEMORY, SOURCE, result.sourceMaterial(), 9, 10);
            response.set(new Reply(202, CommandReceiptCodec.encodeAccepted(receipt(input,
                    CommandReceipt.Kind.REVOKE_MEMORY_SOURCE, command, bad)).bytes()));
            assertEquals(CommandReply.AcceptanceUnconfirmed.Reason.INVALID_REPLY,
                    ((CommandReply.AcceptanceUnconfirmed<?>) await(handle.revokeMemorySource(request, CommandKey.of("original-key")))).reason());
            assertEquals(2, captured.size());
        } finally { server.stop(0); }
    }

    @Test void typedSubmitKeepsMemoryInTheOriginalIntentAndDetachedHandleNeverSends() throws Exception {
        var claim = claim(write("preference"), COMMAND, new MemoryClaimRef(MEMORY, COMMAND), 1);
        var use = new MemoryUse(MEMORY, List.of(claim.version()));
        var request = SubmitRequest.text("use exact version").withMemory(use);
        var raw = new CommandIntentInput.SubmitRequest(new CommandIntentInput.UserInput(request.content(), request.metadata()),
                Optional.empty(), request.expectedConfigRevision(), request.deadline(), request.memory());
        var input = new CommandIntentInput.Submit(SESSION, ACTOR, raw, Optional.empty());
        var response = new AtomicReference<>(new Reply(202, CommandReceiptCodec.encodeAccepted(receipt(input,
                CommandReceipt.Kind.SUBMIT, CommandRef.of(SESSION.scope(), "turn-command"),
                CommandReceipt.TurnAccepted.of(TurnRef.of(SESSION, "turn-original")))).bytes()));
        var captured = new CopyOnWriteArrayList<Request>(); HttpServer server = server(response, captured);
        try (var client = client(server); var handle = client.session(SESSION)) {
            assertInstanceOf(CommandReply.Accepted.class, await(handle.submit(request, CommandKey.of("turn-key"))));
            assertArrayEquals(CommandIntentCodec.encodeRequest(input).bytes(), captured.get(0).body());
            handle.close();
            assertThrows(ReadFailure.class, handle::memory);
            assertThrows(ReadFailure.class, () -> handle.contributeMemory(write("later"), CommandKey.of("later")));
            assertEquals(1, captured.size());
        } finally { server.stop(0); }
    }

    private static MemoryWriteRequest write(String text) {
        return new MemoryWriteRequest(MEMORY, Optional.empty(), MemoryWriteRequest.Kind.PREFERENCE, text,
                Optional.empty(), Optional.empty(), List.of(SOURCE));
    }
    private static MemoryClaim claim(MemoryWriteRequest request, CommandRef contribution, MemoryClaimRef ref, long revision) {
        var bindings = List.of(new MemorySourceBinding(SOURCE, "sha256:" + "a".repeat(64), 1,
                MemorySourceBinding.Origin.USER_INPUT, List.of()));
        var material = MemoryCodec.claimMaterial(ref, revision, request.kind(), request.text(), request.validFrom(),
                request.validUntil(), NOW, contribution, bindings);
        return new MemoryClaim(new MemoryClaimVersion(ref, revision, material.digest()), request.kind(), request.text(),
                request.validFrom(), request.validUntil(), NOW, contribution, bindings);
    }
    private static MemoryScopeResponse observation(SessionRef observer, MemoryClaim claim) {
        return new MemoryScopeResponse(observer, MEMORY, ReadCut.of(MEMORY.value(), 1, "view", NOW),
                List.of(new MemoryScopeResponse.ClaimState(claim, 1, true, true, Optional.empty())),
                List.of(new MemoryScopeResponse.SourceState(SOURCE, "sha256:" + "a".repeat(64), 1, 1, false, Optional.empty())), false);
    }
    private static CommandReceipt receipt(CommandIntentInput input, CommandReceipt.Kind kind, CommandRef command,
            CommandReceipt.Result result) throws Exception {
        EffectiveProfile base;
        try (var resource = MemoryClientContractTest.class.getResourceAsStream("/submit-accepted.json")) {
            assertNotNull(resource); base = CommandReceiptReader.readAccepted(resource.readAllBytes()).effectiveProfile();
        }
        return CommandReceipt.of(command, kind, IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION,
                CommandIntentCodec.encode(input).digest()), 2, NOW, EffectiveProfile.withMemory(base), result);
    }
    private static HttpServer server(AtomicReference<Reply> reply, List<Request> captured) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> { try (exchange) {
            captured.add(new Request(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
                    exchange.getRequestHeaders().getFirst("CFA-Command-Scope"), exchange.getRequestHeaders().getFirst("Idempotency-Key"), exchange.getRequestBody().readAllBytes()));
            var response = reply.get(); exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(response.status(), response.bytes().length); exchange.getResponseBody().write(response.bytes());
        }}); server.start(); return server;
    }
    private static AgentClient client(HttpServer server) {
        return AgentClient.open(ClientOptions.of(uri(server), () -> "credential", ACTOR.issuerId(), ACTOR.subjectId(),
                ClientOptions.ActorKind.HUMAN, Duration.ofSeconds(5), 4_194_304, 1_048_576));
    }
    private static URI uri(HttpServer server) { return URI.create("http://127.0.0.1:" + server.getAddress().getPort()); }
    private static <T> T await(CompletionStage<T> value) throws Exception { return value.toCompletableFuture().get(5, TimeUnit.SECONDS); }
    private record Reply(int status, byte[] bytes) {}
    private record Request(String method, String path, String scope, String key, byte[] body) {}
}
