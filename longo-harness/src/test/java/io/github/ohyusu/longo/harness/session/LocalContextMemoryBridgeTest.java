package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.harness.*;
import io.github.ohyusu.longo.harness.context.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Real Local Context retrieval, actual derived output, public Memory write and cross-Session use. */
class LocalContextMemoryBridgeTest {
    @Test void contextMaterialReadUsesExactSessionCurrentReadAndDoesNotSpendRetention() throws Exception {
        try (Fixture f = new Fixture()) {
            var work = get(f.source.contextWork(f.preparation));
            var session = f.original(f.source);
            var ref = work.candidate().orElseThrow().materialRef();
            byte[] expected = session.privateEvidence.get(ref).clone();
            long bytes = session.memoryEvidenceAllocated, revision = session.revision;
            int count = session.privateEvidence.size();
            for (int i = 0; i < 10; i++) {
                byte[] read = get(f.access.readContent(f.source.ref().scope(), ref));
                assertArrayEquals(expected, read);
                read[0] ^= 1;
                assertArrayEquals(session.privateEvidence.get(work.sourceManifestRef().orElseThrow()),
                        get(f.access.readContent(f.source.ref().scope(), work.sourceManifestRef().orElseThrow())));
            }
            assertEquals(bytes, session.memoryEvidenceAllocated);
            assertEquals(count, session.privateEvidence.size());
            assertEquals(revision, session.revision);
            assertReadFailure("NOT_FOUND", f.access.readContent(f.target.ref().scope(), ref));
            var privateOnly = InternalMaterialCodec.encode(Map.of("schema", "private-test/1", "secret", "not exposed"), 1024);
            session.privateEvidence.put(privateOnly.digest(), privateOnly.bytes());
            assertReadFailure("NOT_FOUND", f.access.readContent(f.source.ref().scope(), privateOnly.digest()));
            f.readAllowed.set(false);
            assertReadFailure("FORBIDDEN", f.access.readContent(f.source.ref().scope(), ref));
            f.readAllowed.set(true);
            accepted(get(f.source.cancelContextWork(f.preparation, CommandKey.of("cancel-before-read"))));
            f.documentAllowed.set(false);
            assertArrayEquals(expected, get(f.access.readContent(f.source.ref().scope(), ref)));
            assertEquals(2, f.providerEntries.get());
        }
    }

    @Test void sharedMemoryUseDoesNotAcquireOriginalSessionLockAndRevocationBlocksNextProvider() throws Exception {
        try (Fixture f = new Fixture()) {
            var claim = f.contribute();
            ExecutorService executor = Executors.newSingleThreadExecutor();
            try {
                synchronized (f.original(f.source).lock) {
                    var completed = executor.submit(() -> f.use(claim, "use"));
                    assertEquals(TurnView.Termination.Reason.COMPLETED, completed.get(5, TimeUnit.SECONDS).progress().termination().orElseThrow().reason());
                }
            } finally { executor.shutdownNow(); }
            assertEquals(3, f.providerEntries.get());
            f.documentAllowed.set(false);
            assertFalse(get(f.target.submit(SubmitRequest.text("again").withMemory(new MemoryUse(f.scope, List.of(claim.version()))), CommandKey.of("again"))) instanceof CommandReply.Accepted<?>);
            assertEquals(3, f.providerEntries.get());
            assertFalse(get(f.target.memory()).claims().stream().filter(c -> c.claim().version().equals(claim.version())).findFirst().orElseThrow().usable());
        }
    }

    @Test void contextCancelAfterMemoryProviderAdmissionRejectsLateResponseAndFinal() throws Exception {
        try (Fixture f = new Fixture()) {
            var claim = f.contribute();
            var turn = f.submit(f.target, SubmitRequest.text("late").withMemory(new MemoryUse(f.scope, List.of(claim.version()))), "late");
            f.lateEntered.get(5, TimeUnit.SECONDS);
            accepted(get(f.source.cancelContextWork(f.preparation, CommandKey.of("cancel-context"))));
            f.lateResponse.complete(response(3));
            var result = settle(f.target, turn);
            assertNotEquals(TurnView.Termination.Reason.COMPLETED, result.progress().termination().orElseThrow().reason());
            assertTrue(result.progress().termination().orElseThrow().code().orElse("").contains("memory.source-invalidated"));
            assertEquals(3, f.providerEntries.get());
            synchronized (f.original(f.target).lock) {
                assertTrue(f.original(f.target).committed.stream().noneMatch(e -> e.message().id().value().equals("answer3")));
            }
        }
    }

    @Test void originalContextUseAuthorityIsStillRequiredAtMemoryContribution() throws Exception {
        try (Fixture f = new Fixture()) {
            f.contextAllowed.set(false);
            assertFalse(get(f.target.contributeMemory(f.writeRequest(), CommandKey.of("write-denied"))) instanceof CommandReply.Accepted<?>);
            assertEquals(0, get(f.target.memory()).claims().size());
            assertEquals(2, f.providerEntries.get());
        }
    }

    @Test void ancestorFenceSurvivesAnotherDerivedMemoryOutput() throws Exception {
        try (Fixture f = new Fixture()) {
            var first = f.contribute(); var turn = f.use(first, "use");
            var secondSource = f.outputSource(f.target, turn.turnRef());
            var write = new MemoryWriteRequest(f.scope, Optional.empty(), MemoryWriteRequest.Kind.INFERENCE, "second derived fact", Optional.empty(), Optional.empty(), List.of(secondSource));
            var second = ((CommandReceipt.MemoryClaimCommitted)accepted(get(f.target.contributeMemory(write, CommandKey.of("write-second")))).result()).claim();
            f.documentAllowed.set(false);
            assertFalse(get(f.target.submit(SubmitRequest.text("use second").withMemory(new MemoryUse(f.scope, List.of(second.version()))), CommandKey.of("use-second"))) instanceof CommandReply.Accepted<?>);
            assertEquals(3, f.providerEntries.get());
            var view = get(f.target.memory());
            assertTrue(view.claims().stream().noneMatch(MemoryScopeResponse.ClaimState::usable));
        }
    }

    @Test void invalidatedContextOutputCanStillBeExplicitlyRevokedFromMemory() throws Exception {
        try (Fixture f = new Fixture()) {
            f.contribute(); f.documentAllowed.set(false);
            accepted(get(f.target.revokeMemorySource(new MemoryRevokeRequest(f.scope, f.sourceRef, 1), CommandKey.of("memory-tombstone"))));
            assertTrue(get(f.target.memory()).sources().stream().filter(s -> s.source().equals(f.sourceRef)).findFirst().orElseThrow().revoked());
        }
    }

    @Test void droppingContextAttachmentFromMemoryIndexFailsClosed() throws Exception {
        try (Fixture f = new Fixture()) {
            var claim = f.contribute();
            var memory = f.original(f.target).memory;
            synchronized (memory.lock) {
                var original = memory.sources.get(f.sourceRef);
                assertNotSame(LocalMemorySourceFence.NONE, original.contextSource());
                memory.sources.put(f.sourceRef, new LocalMemoryProjection.SourceRoot(original.original(), original.revision(), original.memoryRevision(), original.revocation(), LocalMemorySourceFence.NONE));
                assertThrows(SessionCommandRejectedException.class, memory::checkIndex);
            }
            assertFalse(get(f.target.submit(SubmitRequest.text("tampered").withMemory(new MemoryUse(f.scope, List.of(claim.version()))), CommandKey.of("tampered"))) instanceof CommandReply.Accepted<?>);
            assertEquals(2, f.providerEntries.get());
        }
    }

    static <T> T get(CompletionStage<T> stage) throws Exception { return stage.toCompletableFuture().get(8, TimeUnit.SECONDS); }
    static void assertReadFailure(String code, CompletionStage<?> stage) {
        var failure = assertThrows(ExecutionException.class, () -> get(stage));
        var read = assertInstanceOf(ReadFailure.class, failure.getCause());
        assertEquals(ReadFailure.Reason.AUTHORITY_ERROR, read.reason());
        assertEquals(code, read.errorDeclaration().orElseThrow().code());
    }
    static CommandReceipt accepted(CommandReply<?> reply) {
        assertInstanceOf(CommandReply.Accepted.class, reply, () -> "Rejected original command: " + reply);
        return ((CommandReply.Accepted<?>)reply).receipt();
    }
    static ModelResponse response(int n) { return ModelResponse.completed(AgentMessage.assistant(MessageId.of("answer" + n), "derived answer " + n, List.of())); }
    static TurnView settle(SessionHandle session, TurnRef ref) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        do { var view = get(session.turn(ref)).turn(); if (view.progress().state() == TurnView.Progress.State.TERMINAL) return view; Thread.sleep(5); } while (System.nanoTime() < end);
        throw new AssertionError("Original Turn did not settle");
    }
    static final class Fixture implements AutoCloseable {
        final AtomicInteger providerEntries = new AtomicInteger();
        final AtomicBoolean documentAllowed = new AtomicBoolean(true), contextAllowed = new AtomicBoolean(true), readAllowed = new AtomicBoolean(true);
        final CompletableFuture<Void> originEntered = new CompletableFuture<>(), lateEntered = new CompletableFuture<>();
        final CompletableFuture<ModelResponse> originResponse = new CompletableFuture<>(), lateResponse = new CompletableFuture<>();
        final HarnessAgent owner; final LocalSessionAccess access; final SessionHandle source, target;
        final MemoryScopeRef scope; final CommandRef preparation; final MemorySourceRef sourceRef;
        Fixture() throws Exception {
            var binding = new ContextRetrievalBinding("records", "g1", q -> true,
                q -> CompletableFuture.completedFuture(List.of(new ContextRetrievedDocument("record", "v1", "original secret fact", Optional.empty()))),
                (q, d) -> documentAllowed.get(), (q, d) -> 1.0);
            var options = ContextOptions.of(List.of(new ContextOptions.SummaryPolicy("summary", "g1", "summarize", p -> true)),
                List.of(new ContextOptions.RetrievalPolicy("retrieve", "g1", List.of(binding), p -> true)));
            AgentModel model = new AgentModel() {
                public String id() { return "context-memory-bridge"; }
                public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
                public CompletionStage<ModelResponse> generate(ModelRequest r, ModelCallContext c, Consumer<ModelStreamEvent> sink) {
                    int n = providerEntries.incrementAndGet();
                    if (n == 1) { originEntered.complete(null); return originResponse; }
                    if (r.messages().stream().filter(m -> m.role() == MessageRole.USER).reduce((a,b) -> b).orElseThrow().requireTextOnly().equals("late")) { lateEntered.complete(null); return lateResponse; }
                    return CompletableFuture.completedFuture(response(n));
                }
            };
            owner = HarnessAgent.builder(Agent.builder().id("context-memory-bridge-agent").instructions("answer").model(model).build(), AgentHarness.builder().build())
                .memory(MemoryOptions.enabled())
                .context(options)
                .build();
            access = owner.sessionAccess(new CommandIntentInput.IntentActor("host", "owner", CommandIntentInput.ActorKind.HUMAN), "owner",
                    p -> (p != LocalSessionAccess.Permission.USE_CONTEXT || contextAllowed.get())
                            && (p != LocalSessionAccess.Permission.READ || readAllowed.get()));
            source = create("source"); target = create("target"); scope = get(target.memory()).scope();
            var origin = submit(source, SubmitRequest.text("origin"), "origin"); originEntered.get(5, TimeUnit.SECONDS);
            var state = get(source.contextState());
            preparation = accepted(get(source.prepareContext(new ContextPreparationRequest.Retrieval(origin, state.contextRevision(), state.committedHistoryHead(), "retrieve", Optional.empty(), "find record", 1), CommandKey.of("retrieve")))).commandRef();
            ContextWorkResponse work = null; long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            do { work = get(source.contextWork(preparation)); if (work.execution() == ContextWorkResponse.Execution.SUCCEEDED) break; Thread.sleep(5); } while (System.nanoTime() < end);
            assertEquals(ContextWorkResponse.Execution.SUCCEEDED, work.execution());
            originResponse.complete(response(1)); assertEquals(TurnView.Termination.Reason.COMPLETED, settle(source, origin).progress().termination().orElseThrow().reason());
            var candidate = work.candidate().orElseThrow();
            var derived = submit(source, SubmitRequest.text("derive").withContext(new ContextUse(preparation, candidate.materialRef(), candidate.baseContextRevision())), "derive");
            assertEquals(TurnView.Termination.Reason.COMPLETED, settle(source, derived).progress().termination().orElseThrow().reason());
            sourceRef = outputSource(source, derived);
        }
        SessionHandle create(String key) throws Exception {
            var receipt = accepted(get(access.createSession(ParentScopeRef.of(get(access.creationScope()).scope()), CreateSessionRequest.defaults(), CommandKey.of(key))));
            return access.session(((CommandReceipt.SessionCreated)receipt.result()).sessionRef());
        }
        TurnRef submit(SessionHandle session, SubmitRequest request, String key) throws Exception { return ((CommandReceipt.TurnAccepted)accepted(get(session.submit(request, CommandKey.of(key)))).result()).turnRef(); }
        TurnView use(MemoryClaim claim, String key) throws Exception { return settle(target, submit(target, SubmitRequest.text(key).withMemory(new MemoryUse(scope, List.of(claim.version()))), key)); }
        MemoryWriteRequest writeRequest() { return new MemoryWriteRequest(scope, Optional.empty(), MemoryWriteRequest.Kind.INFERENCE, "derived fact", Optional.empty(), Optional.empty(), List.of(sourceRef)); }
        MemoryClaim contribute() throws Exception { return ((CommandReceipt.MemoryClaimCommitted)accepted(get(target.contributeMemory(writeRequest(), CommandKey.of("write")))).result()).claim(); }
        AgentSession original(SessionHandle handle) throws Exception { var method = LocalSessionAccess.class.getDeclaredMethod("resolve", SessionRef.class, LocalSessionAccess.Permission.class); method.setAccessible(true); return (AgentSession)method.invoke(access, handle.ref(), LocalSessionAccess.Permission.READ); }
        MemorySourceRef outputSource(SessionHandle handle, TurnRef turn) throws Exception {
            var session = original(handle);
            synchronized (session.lock) {
                var actual = session.turns.get(turn.turnId());
                var entry = session.committed.stream().filter(e -> e.runId().value().equals(actual.executionId) && e.message().role() == MessageRole.ASSISTANT).reduce((a,b) -> b).orElseThrow();
                var material = PublicContentCodec.messagePayload(entry.message().content());
                return new MemorySourceRef.OutputSource(turn, OutputRef.of("output_" + entry.sequence(), OutputRef.Kind.MESSAGE, material.digest(), material.byteLength(), "application/json"));
            }
        }
        public void close() { originResponse.complete(response(1)); lateResponse.complete(response(3)); owner.close(); }
    }
}
