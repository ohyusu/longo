package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.session.AgentSession;
import io.github.ohyusu.longo.harness.session.LocalSessionAccess;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Retained fixture files model unresolved client offers; they never claim authority admission. */
class ProductSessionCapacityTest {
    @TempDir Path temporary;
    private static final CommandIntentInput.IntentActor ACTOR = new CommandIntentInput.IntentActor(
            "product-capacity-test", "actor", CommandIntentInput.ActorKind.SERVICE);

    @Test void fullNewWorkPoolStillAdmitsTheOriginalQueuedTurnCancellation() throws Exception {
        try (var f = new Fixture(temporary.toRealPath())) {
            var ref = f.create();
            f.submit(ref, "active");
            assertTrue(f.entered.await(5, TimeUnit.SECONDS));
            var queued = f.submit(ref, "queued");
            for (int i = 0; i < 3071; i++) f.retain(ref, "unconfirmed-work-" + i, submitInput(ref), CommandReceipt.Kind.SUBMIT);
            assertEquals(3072, f.intentCount());
            var original = f.catalog.find(CommandLookupRef.of(ref.scope(), CommandKey.of("unconfirmed-work-0")), Optional.of(ref)).orElseThrow();
            assertEquals("product.client-work-outbox-capacity", assertThrows(IllegalStateException.class,
                    () -> f.catalog.prepare(CommandLookupRef.of(ref.scope(), CommandKey.of("extra-work")), Optional.of(ref),
                            CommandReceipt.Kind.SUBMIT, submitInput(ref))).getMessage());
            var paused = accepted(f.service.pauseTurn(queued, new PauseTurnRequest("pause with full work pool"),
                    CommandKey.of("pause-queued")).toCompletableFuture().join().command());
            var cause = ((CommandReceipt.PauseCauseTargeted) paused.result()).causeRef();
            accepted(f.service.resumeTurn(queued, new ResumeTurnRequest(cause), CommandKey.of("resume-queued"))
                    .toCompletableFuture().join().command());
            var key = CommandKey.of("cancel-queued");
            var first = accepted(f.service.cancelTurn(queued, key).toCompletableFuture().join().command());
            assertEquals(1, f.cancels.get());
            assertEquals(TurnView.Termination.Reason.CANCELLED,
                    f.service.turn(queued).toCompletableFuture().join().turn().progress().termination().orElseThrow().reason());
            try (var reopened = new ProductSessionService(f.assembly)) {
                var recovered = accepted(reopened.retryOriginalCancelTurn(queued, key).toCompletableFuture().join().command());
                assertEquals(first.receipt(), recovered.receipt());
            }
            assertEquals(1, f.cancels.get());
            assertEquals(3075, f.intentCount());
            assertArrayEquals(original.canonical(), f.catalog.find(original.lookup(), Optional.of(ref)).orElseThrow().canonical());
            var changed = new CommandIntentInput.CancelTurn(TurnRef.of(ref, "different-turn"), ACTOR, Optional.empty());
            assertEquals("product.original-intent-mismatch", assertThrows(IllegalArgumentException.class,
                    () -> f.catalog.prepare(CommandLookupRef.of(ref.scope(), key), Optional.of(ref),
                            CommandReceipt.Kind.CANCEL_TURN, changed)).getMessage());
            assertEquals(1, f.models.get());
        }
    }

    @Test void controlPoolIsFiniteSharedAndKeepsUnknownOriginalsAtTheTotalBound() throws Exception {
        try (var f = new Fixture(temporary.toRealPath())) {
            var ref = f.create();
            var turn = TurnRef.of(ref, "retained-turn");
            var cancel = new CommandIntentInput.CancelTurn(turn, ACTOR, Optional.empty());
            var response = responseInput(InteractionRef.of(turn, "retained-interaction"), 7);
            for (int i = 0; i < 512; i++) {
                f.retain(ref, "cancel-" + i, cancel, CommandReceipt.Kind.CANCEL_TURN);
                f.retain(ref, "response-" + i, response, CommandReceipt.Kind.RESPOND);
            }
            var key = CommandLookupRef.of(ref.scope(), CommandKey.of("cancel-0"));
            var original = f.catalog.find(key, Optional.of(ref)).orElseThrow();
            assertEquals("product.client-control-outbox-capacity", assertThrows(IllegalStateException.class,
                    () -> f.catalog.prepare(CommandLookupRef.of(ref.scope(), CommandKey.of("extra-control")),
                            Optional.of(ref), CommandReceipt.Kind.CANCEL_TURN, cancel)).getMessage());
            assertFalse(f.catalog.prepare(key, Optional.of(ref), CommandReceipt.Kind.CANCEL_TURN, cancel).first());
            assertEquals("product.original-intent-mismatch", assertThrows(IllegalArgumentException.class,
                    () -> f.catalog.prepare(key, Optional.of(ref), CommandReceipt.Kind.CANCEL_TURN,
                            new CommandIntentInput.CancelTurn(TurnRef.of(ref, "changed"), ACTOR, Optional.empty()))).getMessage());
            f.catalog.prepare(CommandLookupRef.of(ref.scope(), CommandKey.of("work")), Optional.of(ref),
                    CommandReceipt.Kind.SUBMIT, submitInput(ref));
            for (int i = 0; i < 3070; i++) f.retain(ref, "work-" + i, submitInput(ref), CommandReceipt.Kind.SUBMIT);
            assertEquals(4096, f.intentCount());
            assertThrows(IllegalStateException.class, () -> f.catalog.prepare(
                    CommandLookupRef.of(ref.scope(), CommandKey.of("extra-work")), Optional.of(ref),
                    CommandReceipt.Kind.SUBMIT, submitInput(ref)));
            assertThrows(IllegalStateException.class, () -> f.catalog.prepare(
                    CommandLookupRef.of(ref.scope(), CommandKey.of("extra-control")), Optional.of(ref),
                    CommandReceipt.Kind.CANCEL_TURN, cancel));
            assertArrayEquals(original.canonical(), f.catalog.retainOriginal(key, Optional.of(ref),
                    CommandReceipt.Kind.CANCEL_TURN, cancel).canonical());
            assertFalse(f.catalog.prepare(key, Optional.of(ref), CommandReceipt.Kind.CANCEL_TURN, cancel).first());
            assertEquals(4096, f.intentCount());
            assertEquals(0, f.models.get());
            assertEquals(0, f.cancels.get());
        }
    }

    @Test void unsupportedNewResponsesNeverPolluteOutboxAndRetainedOriginalStillRecovers() throws Exception {
        try (var f = new Fixture(temporary.toRealPath())) {
            var ref = f.create();
            var target = InteractionRef.of(TurnRef.of(ref, "original-turn"), "original-interaction");
            for (int i = 0; i < 129; i++) {
                var key = CommandKey.of("unsupported-" + i);
                assertEquals("product.response-not-supported", assertThrows(UnsupportedOperationException.class,
                        () -> f.service.respond(target, RespondRequest.reject(7, "USER_REJECTED"), key)).getMessage());
            }
            assertThrows(UnsupportedOperationException.class, () -> f.service.retryOriginalRespond(target,
                    RespondRequest.reject(7, "USER_REJECTED"), CommandKey.of("unsupported-retry")));
            assertEquals(1, f.intentCount());
            assertEquals(0, f.responses.get());
            // A retained pre-existing original is still recoverable even if this profile cannot admit a new response.
            var key = CommandKey.of("retained-response");
            var input = responseInput(target, 7);
            f.retain(ref, key.value(), input, CommandReceipt.Kind.RESPOND);
            var canonical = f.catalog.find(CommandLookupRef.of(ref.scope(), key), Optional.of(ref)).orElseThrow().canonical();
            assertInstanceOf(CommandReply.AcceptanceUnconfirmed.class,
                    f.service.respond(target, RespondRequest.reject(7, "USER_REJECTED"), key).toCompletableFuture().join().command());
            var rejection = assertInstanceOf(CommandReply.Rejected.class,
                    f.service.retryOriginalRespond(target, RespondRequest.reject(7, "USER_REJECTED"), key)
                            .toCompletableFuture().join().command());
            assertEquals("REQUIRED_GUARANTEE_UNSUPPORTED", rejection.error().code());
            assertEquals(1, f.responses.get());
            assertEquals("product.original-intent-mismatch", assertThrows(IllegalArgumentException.class,
                    () -> f.service.retryOriginalRespond(target, RespondRequest.reject(8, "USER_REJECTED"), key)).getMessage());
            assertArrayEquals(canonical, f.catalog.find(CommandLookupRef.of(ref.scope(), key), Optional.of(ref)).orElseThrow().canonical());
            assertEquals(2, f.intentCount());
        }
    }

    @Test void unverifiableCreationReceiptDefersNewResponseToTheOriginalAuthority() throws Exception {
        try (var f = new Fixture(temporary.toRealPath())) {
            var ref = f.create();
            var projection = f.catalog.requireCreationProjection(ref);
            String creationKey = ProductSessionIdentity.framed("cfa.product-parent-command/1", projection.lookup().scope(),
                    projection.lookup().key().value());
            Path receipt = f.outbox().resolve(creationKey + ".receipt.json");
            byte[] original = Files.readAllBytes(receipt);
            Files.writeString(receipt, "{}");
            var target = InteractionRef.of(TurnRef.of(ref, "turn"), "interaction");
            var key = CommandKey.of("unverifiable-receipt-response");
            try {
                var reply = assertInstanceOf(CommandReply.Rejected.class,
                        f.service.respond(target, RespondRequest.reject(1, "USER_REJECTED"), key).toCompletableFuture().join().command());
                assertEquals("REQUIRED_GUARANTEE_UNSUPPORTED", reply.error().code());
                assertEquals(2, f.intentCount());
                assertEquals(1, f.responses.get());
                assertArrayEquals(CommandIntentCodec.encode(responseInput(target, 1)).bytes(),
                        f.catalog.find(CommandLookupRef.of(ref.scope(), key), Optional.of(ref)).orElseThrow().canonical());
            } finally { Files.write(receipt, original); }
        }
    }

    @Test void concurrentNewWorkReservationCannotConsumeTheLastControlCapacity() throws Exception {
        try (var f = new Fixture(temporary.toRealPath())) {
            var ref = f.create();
            for (int i = 0; i < 3070; i++) f.retain(ref, "old-work-" + i, submitInput(ref), CommandReceipt.Kind.SUBMIT);
            var start = new CountDownLatch(1);
            var executor = Executors.newFixedThreadPool(2);
            try {
                List<Future<Boolean>> results = new ArrayList<>();
                for (int i = 0; i < 2; i++) {
                    var key = CommandKey.of("concurrent-work-" + i);
                    results.add(executor.submit(() -> {
                        start.await();
                        try {
                            f.catalog.prepare(CommandLookupRef.of(ref.scope(), key), Optional.of(ref),
                                    CommandReceipt.Kind.SUBMIT, submitInput(ref));
                            return true;
                        } catch (IllegalStateException full) {
                            assertEquals("product.client-work-outbox-capacity", full.getMessage());
                            return false;
                        }
                    }));
                }
                start.countDown();
                int accepted = 0;
                for (var result : results) if (result.get(15, TimeUnit.SECONDS)) accepted++;
                assertEquals(1, accepted);
                assertEquals(3072, f.intentCount());
                var target = TurnRef.of(ref, "retained-turn");
                assertTrue(f.catalog.prepare(CommandLookupRef.of(ref.scope(), CommandKey.of("control")), Optional.of(ref),
                        CommandReceipt.Kind.CANCEL_TURN, new CommandIntentInput.CancelTurn(target, ACTOR, Optional.empty())).first());
            } finally {
                executor.shutdownNow();
                assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }

    private static CommandIntentInput.Submit submitInput(SessionRef ref) {
        var request = SubmitRequest.text("retained original");
        var raw = new CommandIntentInput.SubmitRequest(new CommandIntentInput.UserInput(request.content(), request.metadata()),
                Optional.empty(), request.expectedConfigRevision(), request.deadline(), request.memory(), request.context());
        return new CommandIntentInput.Submit(ref, ACTOR, raw, Optional.empty());
    }

    private static CommandIntentInput.Respond responseInput(InteractionRef ref, long revision) {
        return new CommandIntentInput.Respond(ref, ACTOR,
                new CommandIntentInput.RespondRequest(revision, new CommandIntentInput.Reject("USER_REJECTED")), Optional.empty());
    }

    private static CommandReply.Accepted<?> accepted(CommandReply<?> reply) {
        return assertInstanceOf(CommandReply.Accepted.class, reply);
    }

    private static final class Fixture implements AutoCloseable {
        final AtomicInteger models = new AtomicInteger(), cancels = new AtomicInteger(), responses = new AtomicInteger();
        final CountDownLatch entered = new CountDownLatch(1);
        final CompletableFuture<ModelResponse> response = new CompletableFuture<>();
        final List<AgentSession> sessions = new ArrayList<>();
        final LocalSessionAccess.Owner owner;
        final SessionAccess original;
        final ProductResourceStore store;
        final ProductSessionAssembly assembly;
        final ProductSessionService service;
        final ProductSessionCatalog catalog;
        final Path root;
        Fixture(Path root) throws Exception {
            this.root = root;
            var model = new AgentModel() {
                public String id() { return "product-capacity"; }
                public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
                public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink) {
                    models.incrementAndGet(); entered.countDown(); return response;
                }
            };
            var definition = Agent.builder().id("product-capacity").instructions("capacity test").model(model).build();
            owner = new LocalSessionAccess.Owner(turns -> {
                var session = new AgentSession(definition, AgentHarness.builder().build(), AgentRunnerOptions.defaults(), turns);
                sessions.add(session); return session;
            }, Clock.systemUTC(), new Object(), 0, 8);
            original = owner.access(ACTOR, "capacity-owner", p -> true);
            var counted = new SessionAccess() {
                public CompletionStage<ParentScopeView> creationScope() { return original.creationScope(); }
                public CompletionStage<CommandReply<CommandReceipt.SessionCreated>> createSession(ParentScopeRef scope,
                        CreateSessionRequest request, CommandKey key) { return original.createSession(scope, request, key); }
                public CompletionStage<CommandLookup> creationCommand(CommandLookupRef lookup) { return original.creationCommand(lookup); }
                public SessionHandle session(SessionRef ref) {
                    var handle = original.session(ref);
                    return (SessionHandle) Proxy.newProxyInstance(SessionHandle.class.getClassLoader(), new Class<?>[]{SessionHandle.class},
                            (proxy, method, args) -> {
                                if (method.getName().equals("cancelTurn")) cancels.incrementAndGet();
                                if (method.getName().equals("respond")) responses.incrementAndGet();
                                try { return method.invoke(handle, args); }
                                catch (InvocationTargetException failure) { throw failure.getCause(); }
                            });
                }
            };
            var workspace = Files.createDirectory(root.resolve("workspace"));
            store = ProductResourceStore.initializeFresh(root.resolve("data"), workspace,
                    ProductModelProfile.parse("deepseek", "fixture", "max", 131072, "FIXED"));
            assembly = ProductSessionAssembly.ephemeralDevelopment(counted, ACTOR, store,
                    ref -> { throw new AssertionError("Controls cannot require Workspace execution permission"); });
            service = new ProductSessionService(assembly);
            catalog = new ProductSessionCatalog(assembly);
        }
        SessionRef create() {
            var scope = ParentScopeRef.of(service.creationScope().toCompletableFuture().join().scope());
            return ((CommandReceipt.SessionCreated) accepted(service.create(scope, CreateSessionRequest.defaults(),
                    CommandKey.of("create")).toCompletableFuture().join().command()).result()).sessionRef();
        }
        TurnRef submit(SessionRef ref, String key) {
            try (var handle = original.session(ref)) {
                return ((CommandReceipt.TurnAccepted) accepted(handle.submit(SubmitRequest.text(key), CommandKey.of(key))
                        .toCompletableFuture().join()).result()).turnRef();
            }
        }
        Path outbox() { return root.resolve("data/catalog-v10/client-outbox"); }
        long intentCount() throws Exception {
            try (var entries = Files.list(outbox())) { return entries.filter(path -> path.toString().endsWith(".intent.json")).count(); }
        }
        void retain(SessionRef ref, String key, CommandIntentInput input, CommandReceipt.Kind kind) throws Exception {
            var canonical = CommandIntentCodec.encode(input);
            var fields = new LinkedHashMap<String, Object>();
            fields.put("schema", "cfa.product-client-intent/1"); fields.put("storeId", store.storeId().toString());
            fields.put("mode", assembly.mode().name()); fields.put("scope", ref.scope()); fields.put("key", key);
            fields.put("target", Map.of("scope", ref.scope(), "sessionId", ref.sessionId()));
            fields.put("kind", kind.name()); fields.put("fingerprint", canonical.digest());
            fields.put("canonicalIntent", Base64.getEncoder().encodeToString(canonical.bytes()));
            String name = ProductSessionIdentity.framed("cfa.product-session-command/1", ref.scope(), ref.sessionId(), key);
            WorkspaceResourcePreparation.writeExact(outbox().resolve(name + ".intent.json"),
                    WorkspaceResourceDocuments.encode(fields, 8 * 1024 * 1024));
        }
        @Override public void close() {
            response.complete(ModelResponse.completed(AgentMessage.assistant(MessageId.of("capacity-answer"), "done", List.of())));
            service.close(); owner.end(); sessions.forEach(AgentSession::close);
        }
    }
}
