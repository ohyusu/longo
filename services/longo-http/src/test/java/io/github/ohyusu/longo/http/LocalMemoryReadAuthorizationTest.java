package io.github.ohyusu.longo.http;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.harness.*;
import io.github.ohyusu.longo.harness.session.LocalSessionAccess;
import io.github.ohyusu.longo.harness.session.MemoryOptions;
import io.github.ohyusu.longo.protocol.decode.MemoryReader;
import java.net.InetSocketAddress;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Real Local commands, source resolution and HTTP disclosure under changing authority. */
class LocalMemoryReadAuthorizationTest {
    private static final CommandIntentInput.IntentActor ACTOR = new CommandIntentInput.IntentActor(
            "memory-read", "owner", CommandIntentInput.ActorKind.HUMAN);
    private static final String OWNER = "sha256:" + "a".repeat(64);
    private static final Set<SessionPrincipal.Permission> ALL = Set.copyOf(EnumSet.allOf(SessionPrincipal.Permission.class));

    @Test void directReadOnlyRetainsHistoryButCannotAdmitNewMemoryUse() throws Exception {
        try (Fixture f = new Fixture()) {
            f.permissions.set(Set.of(SessionPrincipal.Permission.READ));
            assertEquals(f.claim, await(f.session.memory()).claims().get(0).claim());
            f.permissions.set(Set.of(SessionPrincipal.Permission.READ, SessionPrincipal.Permission.SUBMIT));
            var denied = await(f.session.submit(f.use(), CommandKey.of("required-use")));
            CommandReply.AcceptanceUnconfirmed<?> unconfirmed = assertInstanceOf(CommandReply.AcceptanceUnconfirmed.class, denied);
            assertEquals("FORBIDDEN", unconfirmed.errorDeclaration().orElseThrow().code());
            assertEquals(1, f.providers.get());
            // The denied attempt did not consume the key or enter the model. The same command
            // can be admitted only after a separate current USE_MEMORY grant.
            f.permissions.set(ALL);
            f.settle(accepted(await(f.session.submit(f.use(), CommandKey.of("required-use")))).result().turnRef());
            assertEquals(2, f.providers.get());
            f.revokeSource();
            f.permissions.set(Set.of(SessionPrincipal.Permission.READ));
            var history = await(f.session.memory());
            assertEquals(f.claim, history.claims().get(0).claim());
            assertFalse(history.claims().get(0).usable());
            assertTrue(history.sources().get(0).revoked());
        }
    }

    @Test void directReadRechecksCurrentReadAndExactActorOwnerAndSession() throws Exception {
        try (Fixture f = new Fixture()) {
            f.permissions.set(Set.of(SessionPrincipal.Permission.READ));
            await(f.session.memory());
            f.permissions.set(Set.of(SessionPrincipal.Permission.USE_MEMORY));
            assertReadFailure("FORBIDDEN", f.session.memory());
            AtomicInteger reads = new AtomicInteger();
            var changing = f.owner.sessionAccess(ACTOR, OWNER,
                    p -> p == LocalSessionAccess.Permission.READ && reads.incrementAndGet() == 1);
            assertReadFailure("FORBIDDEN", changing.session(f.session.ref()).memory());
            assertEquals(2, reads.get(), "READ must be checked again at the original Session boundary");
            var otherActor = new CommandIntentInput.IntentActor(ACTOR.issuerId(), "other", ACTOR.kind());
            assertReadFailure("NOT_FOUND", f.owner.sessionAccess(otherActor, OWNER,
                    p -> p == LocalSessionAccess.Permission.READ).session(f.session.ref()).memory());
            assertReadFailure("NOT_FOUND", f.owner.sessionAccess(ACTOR, "sha256:" + "b".repeat(64),
                    p -> p == LocalSessionAccess.Permission.READ).session(f.session.ref()).memory());
            f.permissions.set(Set.of(SessionPrincipal.Permission.READ));
            assertReadFailure("NOT_FOUND", f.access.session(SessionRef.of(f.session.ref().scope(), "foreign-session")).memory());
            assertEquals(1, f.providers.get());
        }
    }

    @Test void realHttpReadOnlyDisclosesHistoricalMemoryAndRejectsUseOnly() throws Exception {
        try (Fixture f = new Fixture()) {
            try (SessionHttpServer server = f.server(f.endpoint)) {
                f.permissions.set(Set.of(SessionPrincipal.Permission.READ, SessionPrincipal.Permission.SUBMIT));
                var use = f.use();
                var raw = new CommandIntentInput.SubmitRequest(new CommandIntentInput.UserInput(use.content(), use.metadata()),
                        Optional.empty(), use.expectedConfigRevision(), use.deadline(), use.memory());
                var bytes = CommandIntentCodec.encodeRequest(new CommandIntentInput.Submit(
                        f.session.ref(), ACTOR, raw, Optional.empty())).bytes();
                var denied = HttpClient.newHttpClient().send(HttpRequest.newBuilder(server.uri().resolve(
                        "/v1/sessions/" + f.session.ref().sessionId() + "/turns"))
                        .timeout(Duration.ofSeconds(5)).header("Authorization", "Bearer test-credential")
                        .header("CFA-Command-Scope", f.session.ref().scope()).header("Idempotency-Key", "http-use")
                        .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                assertEquals(403, denied.statusCode());
                assertEquals(1, f.providers.get());
                f.permissions.set(ALL);
                f.revokeSource();
                f.permissions.set(Set.of(SessionPrincipal.Permission.READ));
                var response = get(server, f.session.ref());
                assertEquals(200, response.statusCode());
                var historical = MemoryReader.read(response.body());
                assertEquals(f.session.ref(), historical.sessionRef());
                assertEquals(f.claim, historical.claims().get(0).claim());
                assertFalse(historical.claims().get(0).usable());
                assertTrue(historical.sources().get(0).revoked());
                f.permissions.set(Set.of(SessionPrincipal.Permission.USE_MEMORY));
                assertEquals(403, get(server, f.session.ref()).statusCode());
                f.permissions.set(Set.of());
                assertEquals(403, get(server, f.session.ref()).statusCode());
                f.permissions.set(Set.of(SessionPrincipal.Permission.READ));
                assertEquals(404, get(server, SessionRef.of(f.session.ref().scope(), "foreign-session")).statusCode());
            }
            assertEquals(1, f.providers.get());
        }
    }

    @Test void realHttpReadRevokedAfterAuthenticationIsRejectedAtLocalAuthority() throws Exception {
        try (Fixture f = new Fixture()) {
            f.permissions.set(Set.of(SessionPrincipal.Permission.READ));
            AtomicInteger entered = new AtomicInteger();
            SessionEndpoint gate = (principal, request, current) -> {
                entered.incrementAndGet();
                assertTrue(principal.permissions().contains(SessionPrincipal.Permission.READ));
                f.permissions.set(Set.of(SessionPrincipal.Permission.USE_MEMORY));
                return f.endpoint.handle(principal, request, current);
            };
            try (SessionHttpServer server = f.server(gate)) {
                assertEquals(403, get(server, f.session.ref()).statusCode());
                assertEquals(1, entered.get(), "Initial READ authentication passed before revocation");
            }
            assertEquals(1, f.providers.get());
        }
    }

    private static final class Fixture implements AutoCloseable {
        final AtomicInteger providers = new AtomicInteger();
        final AtomicReference<Set<SessionPrincipal.Permission>> permissions = new AtomicReference<>(ALL);
        final HarnessAgent owner;
        final LocalSessionEndpoint endpoint;
        final LocalSessionAccess access;
        final SessionHandle session;
        final MemoryScopeRef scope;
        final MemorySourceRef source;
        final MemoryClaim claim;

        Fixture() throws Exception {
            AgentModel model = new AgentModel() {
                public String id() { return "memory-read-authority"; }
                public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
                public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                        Consumer<ModelStreamEvent> sink) {
                    return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(
                            MessageId.of("answer-" + providers.incrementAndGet()), "answer", List.of())));
                }
            };
            owner = HarnessAgent.builder(Agent.builder().id("memory-read-agent").instructions("Answer").model(model).build(), AgentHarness.builder().build())
                .memory(MemoryOptions.enabled())
                .build();
            try {
                endpoint = new LocalSessionEndpoint(owner, "tenant", "app");
                access = owner.sessionAccess(ACTOR, OWNER,
                        p -> permissions.get().contains(SessionPrincipal.Permission.valueOf(p.name())));
                var parent = ParentScopeRef.of(await(access.creationScope()).scope());
                session = access.session(accepted(await(access.createSession(parent, CreateSessionRequest.defaults(),
                        CommandKey.of("create")))).result().sessionRef());
                scope = await(session.memory()).scope();
                var original = accepted(await(session.submit(SubmitRequest.text("original source"), CommandKey.of("source"))));
                settle(original.result().turnRef());
                source = new MemorySourceRef.SubmissionSource(session.ref(), original.receipt().commandRef());
                claim = accepted(await(session.contributeMemory(new MemoryWriteRequest(scope, Optional.empty(),
                        MemoryWriteRequest.Kind.PREFERENCE, "original preference", Optional.empty(), Optional.empty(),
                        List.of(source)), CommandKey.of("claim")))).result().claim();
            } catch (Throwable primaryFailure) {
                try {
                    owner.close();
                } catch (Throwable cleanupFailure) {
                    if (cleanupFailure != primaryFailure) primaryFailure.addSuppressed(cleanupFailure);
                }
                throw primaryFailure;
            }
        }
        SubmitRequest use() { return SubmitRequest.text("use claim").withMemory(new MemoryUse(scope, List.of(claim.version()))); }
        void revokeSource() throws Exception {
            accepted(await(session.revokeMemorySource(new MemoryRevokeRequest(scope, source, 1), CommandKey.of("revoke"))));
        }
        SessionHttpServer server(SessionEndpoint target) throws Exception {
            return new SessionHttpServer(target, token -> Optional.of(new SessionPrincipal("tenant", "app", ACTOR,
                    OWNER, permissions.get())), new InetSocketAddress("127.0.0.1", 0), 2, 8);
        }
        void settle(TurnRef turn) throws Exception {
            long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            do {
                var progress = await(session.turn(turn)).turn().progress();
                if (progress.state() == TurnView.Progress.State.TERMINAL) {
                    assertEquals(TurnView.Termination.Reason.COMPLETED, progress.termination().orElseThrow().reason());
                    return;
                }
                Thread.sleep(5);
            } while (System.nanoTime() < limit);
            fail("Original Local Turn did not settle");
        }
        public void close() { owner.close(); }
    }
    private static HttpResponse<byte[]> get(SessionHttpServer server, SessionRef session) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(server.uri().resolve(
                "/v1/sessions/" + session.sessionId() + "/memory")).timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer test-credential").header("CFA-Command-Scope", session.scope())
                .GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }
    private static void assertReadFailure(String code, CompletionStage<?> stage) {
        var failure = assertThrows(ExecutionException.class, () -> await(stage));
        assertEquals(code, assertInstanceOf(ReadFailure.class, failure.getCause()).errorDeclaration().orElseThrow().code());
    }
    private static <R extends CommandReceipt.Result> CommandReply.Accepted<R> accepted(CommandReply<R> reply) {
        assertInstanceOf(CommandReply.Accepted.class, reply);
        return (CommandReply.Accepted<R>) reply;
    }
    private static <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(10, TimeUnit.SECONDS);
    }
}
