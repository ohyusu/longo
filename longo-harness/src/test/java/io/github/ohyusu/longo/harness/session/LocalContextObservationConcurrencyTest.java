package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import static org.junit.jupiter.api.Assertions.*;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.core.model.*;
import io.github.ohyusu.longo.harness.AgentHarness;
import java.math.BigDecimal;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Real public reads with a controlled, read-only Host evidence boundary. */
class LocalContextObservationConcurrencyTest {
    @Test
    void summaryCanSettleWhileMainDispatchRefreshesUsage() throws Exception {
        Gate beforeAdmission = new Gate();
        try (var f = new Fixture(beforeAdmission)) {
            var preparation = f.prepare();
            f.summary.complete(response("summary", "summary facts"));
            awaitSucceeded(f.handle, preparation.commandRef());
            assertEquals(1, f.providerEntries.get());
            assertEquals(1, f.mainEntered.getCount());
            beforeAdmission.release.countDown();
            f.main.complete(response("main", "done"));
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (true) {
                var progress = get(f.handle.turn(f.origin)).turn().progress();
                if (progress.state() == TurnView.Progress.State.TERMINAL) {
                    assertEquals(TurnView.Termination.Reason.COMPLETED, progress.termination().orElseThrow().reason());
                    break;
                }
                if (System.nanoTime() >= until) fail("Main turn did not settle");
                Thread.sleep(1);
            }
            assertEquals(0, f.mainEntered.getCount());
            assertEquals(2, f.providerEntries.get());
        }
    }

    @Test
    void slowObservationAllowsCancelAndRetainsItsOriginalWorkCut() throws Exception {
        try (var f = new Fixture()) {
            var preparation = f.prepare();
            var before = get(f.handle.contextWork(preparation.commandRef()));
            long retained = f.session.memoryEvidenceAllocated;
            Gate gate = new Gate();
            Future<ContextWorkResponse> reading = f.observation(preparation.commandRef(), gate);
            assertTrue(gate.entered.await(5, TimeUnit.SECONDS));
            try {
                Future<CommandReply<CommandReceipt.ContextWorkTargeted>> cancellation =
                        f.workers.submit(() -> get(f.handle.cancelContextWork(preparation.commandRef(), CommandKey.of("cancel"))));
                accepted(cancellation.get(3, TimeUnit.SECONDS));
                assertFalse(gate.heldSessionLock, "A Host evidence reader must not inherit the public Session observation lock");
                assertFalse(reading.isDone(), "The evidence read remains controlled by its original Host gate");
            } finally {
                gate.release.countDown();
            }
            var originalCut = reading.get(5, TimeUnit.SECONDS);
            assertEquals(before.execution(), originalCut.execution());
            assertEquals(before.workRevision(), originalCut.workRevision());
            assertEquals(before.readCut().revision(), originalCut.readCut().revision());
            var cancelled = get(f.handle.contextWork(preparation.commandRef()));
            assertEquals(ContextWorkResponse.Execution.CANCELLED, cancelled.execution());
            assertTrue(cancelled.readCut().revision() > originalCut.readCut().revision());
            f.summary.complete(response("late-summary", "late facts"));
            var late = awaitResponse(f.handle, preparation.commandRef());
            assertEquals(ContextWorkResponse.Execution.CANCELLED, late.execution());
            assertTrue(late.candidate().isEmpty());
            assertEquals(17, late.modelAttempts().get(0).usage().inputTokens());
            assertEquals(3, late.modelAttempts().get(0).usage().outputTokens());
            assertEquals(cancelled.readCut().revision(), late.readCut().revision());
            assertNotEquals(cancelled.attemptObservation().orElseThrow().stateRef(), late.attemptObservation().orElseThrow().stateRef());
            assertEquals(retained, f.session.memoryEvidenceAllocated);
            assertEquals(2, f.providerEntries.get());
        }
    }

    enum Revocation { READ, DETACH, OWNER }

    @ParameterizedTest
    @EnumSource(Revocation.class)
    void observationRechecksAuthorityAndHandleAfterHostRead(Revocation revocation) throws Exception {
        try (var f = new Fixture()) {
            var preparation = f.prepare();
            Gate gate = new Gate();
            Future<ContextWorkResponse> reading = f.observation(preparation.commandRef(), gate);
            assertTrue(gate.entered.await(5, TimeUnit.SECONDS));
            try {
                switch (revocation) {
                    case READ -> f.readAllowed.set(false);
                    case DETACH -> f.handle.close();
                    case OWNER -> f.owner.end();
                }
            } finally {
                gate.release.countDown();
            }
            var failure = assertThrows(ExecutionException.class, () -> reading.get(5, TimeUnit.SECONDS));
            var rejected = assertInstanceOf(ReadFailure.class, rootCause(failure));
            if (revocation == Revocation.DETACH) {
                assertEquals(ReadFailure.Reason.DETACHED, rejected.reason());
                assertTrue(rejected.errorDeclaration().isEmpty());
            } else {
                assertEquals(ReadFailure.Reason.AUTHORITY_ERROR, rejected.reason());
                assertEquals(revocation == Revocation.READ ? "FORBIDDEN" : "SCOPE_UNAVAILABLE",
                        rejected.errorDeclaration().orElseThrow().code());
            }
            assertEquals(2, f.providerEntries.get());
        }
    }

    @Test
    void digestMaterialReadAllowsOtherSessionObservationsAndChecksCurrentRead() throws Exception {
        try (var f = new Fixture()) {
            var preparation = f.prepare();
            f.summary.complete(response("summary-response", "summary facts"));
            var completed = awaitSucceeded(f.handle, preparation.commandRef());
            String digest = completed.modelAttempts().get(0).responseRef().orElseThrow();
            long revision = f.session.revision, retained = f.session.memoryEvidenceAllocated;
            Gate gate = new Gate();
            Future<byte[]> reading = f.workers.submit(() -> {
                f.model.arm(gate);
                return get(f.access.readContent(f.handle.ref().scope(), digest));
            });
            assertTrue(gate.entered.await(5, TimeUnit.SECONDS));
            try {
                var state = f.workers.submit(() -> get(f.handle.contextState())).get(3, TimeUnit.SECONDS);
                assertEquals(revision, state.readCut().revision());
                assertFalse(gate.heldSessionLock);
                f.readAllowed.set(false);
            } finally {
                gate.release.countDown();
            }
            var failure = assertThrows(ExecutionException.class, () -> reading.get(5, TimeUnit.SECONDS));
            var rejected = assertInstanceOf(ReadFailure.class, rootCause(failure));
            assertEquals(ReadFailure.Reason.AUTHORITY_ERROR, rejected.reason());
            assertEquals("FORBIDDEN", rejected.errorDeclaration().orElseThrow().code());
            f.readAllowed.set(true);
            byte[] bytes = get(f.access.readContent(f.handle.ref().scope(), digest));
            assertEquals(digest, "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
            assertEquals(revision, f.session.revision);
            assertEquals(retained, f.session.memoryEvidenceAllocated);
            assertEquals(2, f.providerEntries.get());
        }
    }

    @Test
    void oldAttemptReadCannotReplaceLaterResponseOrFabricateNewSucceededCut() throws Exception {
        try (var f = new Fixture()) {
            var preparation = f.prepare();
            var before = get(f.handle.contextWork(preparation.commandRef()));
            Gate gate = new Gate();
            Future<ContextWorkResponse> oldRead = f.observation(preparation.commandRef(), gate);
            assertTrue(gate.entered.await(5, TimeUnit.SECONDS));
            ContextWorkResponse completed;
            try {
                f.summary.complete(response("ordered-summary", "ordered facts"));
                completed = f.workers.submit(() -> awaitSucceeded(f.handle, preparation.commandRef())).get(3, TimeUnit.SECONDS);
                assertTrue(completed.modelAttempts().get(0).responseRef().isPresent());
            } finally {
                gate.release.countDown();
            }
            var older = oldRead.get(5, TimeUnit.SECONDS);
            assertEquals(before.execution(), older.execution());
            assertEquals(before.workRevision(), older.workRevision());
            assertTrue(older.modelAttempts().get(0).responseRef().isEmpty());
            var current = get(f.handle.contextWork(preparation.commandRef()));
            assertEquals(ContextWorkResponse.Execution.SUCCEEDED, current.execution());
            assertEquals(completed.modelAttempts(), current.modelAttempts());
            assertEquals(completed.attemptObservation().orElseThrow().stateRef(), current.attemptObservation().orElseThrow().stateRef());
            assertEquals(2, f.providerEntries.get());
        }
    }

    private static ContextWorkResponse awaitResponse(SessionHandle handle, CommandRef preparation) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            var value = get(handle.contextWork(preparation));
            if (!value.modelAttempts().isEmpty() && value.modelAttempts().get(0).responseRef().isPresent()) return value;
            Thread.sleep(1);
        } while (System.nanoTime() < until);
        throw new AssertionError("The original response evidence did not become visible");
    }

    private static ContextWorkResponse awaitSucceeded(SessionHandle handle, CommandRef preparation) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            var value = get(handle.contextWork(preparation));
            if (value.execution() == ContextWorkResponse.Execution.SUCCEEDED) return value;
            if (value.execution() == ContextWorkResponse.Execution.FAILED) fail("Original summary failed: " + value.failureCode());
            Thread.sleep(1);
        } while (System.nanoTime() < until);
        throw new AssertionError("The original summary did not complete");
    }

    private static <T> T get(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static CommandReceipt accepted(CommandReply<?> reply) {
        assertInstanceOf(CommandReply.Accepted.class, reply);
        return ((CommandReply.Accepted<?>) reply).receipt();
    }

    private static Throwable rootCause(Throwable failure) {
        while ((failure instanceof ExecutionException || failure instanceof CompletionException) && failure.getCause() != null)
            failure = failure.getCause();
        return failure;
    }

    private static ModelResponse response(String id, String text) {
        return new ModelResponse(AgentMessage.assistant(MessageId.of(id), text, List.of()), Optional.of(id),
                ModelResponseStatus.COMPLETE, "stop", ModelUsage.tokens(17, 3), Map.of());
    }

    private static final class Gate {
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        volatile Thread reader;
        volatile boolean heldSessionLock;
        final AtomicBoolean used = new AtomicBoolean();
    }

    private static final class GatedModel implements AgentModel, ModelAttemptEvidence {
        final AccountedAgentModel delegate;
        volatile AgentSession session;
        volatile Gate gate;
        GatedModel(AccountedAgentModel delegate) { this.delegate = delegate; }
        void arm(Gate value) { value.reader = Thread.currentThread(); gate = value; }
        public String id() { return delegate.id(); }
        public ModelCapabilities capabilities() { return delegate.capabilities(); }
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink) {
            return delegate.generate(request, context, sink);
        }
        public String modelId() { return delegate.modelId(); }
        public ModelAttemptPolicy policy() { return delegate.policy(); }
        public Optional<AcceptedOutcome> acceptedOutcome(ModelRequest request, ModelCallContext context) {
            return delegate.acceptedOutcome(request, context);
        }
        public List<ModelAttemptStore.AttemptEvidence> physicalAttempts(ModelRequest request, ModelCallContext context) {
            var original = delegate.physicalAttempts(request, context);
            Gate current = gate;
            if (current != null && (current.reader == null || current.reader == Thread.currentThread())
                    && current.used.compareAndSet(false, true)) {
                current.heldSessionLock = Thread.holdsLock(session.lock);
                current.entered.countDown();
                try {
                    if (!current.release.await(12, TimeUnit.SECONDS)) throw new AssertionError("Evidence gate was not released");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            }
            return original;
        }
    }

    private static final class Fixture implements AutoCloseable {
        final Clock clock = Clock.fixed(Instant.parse("2026-10-28T00:00:00Z"), ZoneOffset.UTC);
        final CompletableFuture<ModelResponse> main = new CompletableFuture<>(), summary = new CompletableFuture<>();
        final CountDownLatch mainEntered = new CountDownLatch(1), summaryEntered = new CountDownLatch(1);
        final AtomicInteger providerEntries = new AtomicInteger();
        final AtomicBoolean readAllowed = new AtomicBoolean(true);
        final ExecutorService workers = Executors.newFixedThreadPool(3);
        final GatedModel model;
        final LocalSessionAccess.Owner owner;
        final LocalSessionAccess access;
        final AgentSession session;
        final SessionHandle handle;
        final TurnRef origin;

        Fixture() throws Exception { this(null); }

        Fixture(Gate firstEvidenceRead) throws Exception {
            AgentModel provider = new AgentModel() {
                public String id() { return "context-observation-concurrency"; }
                public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
                public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink) {
                    providerEntries.incrementAndGet();
                    if (request.messages().get(0).requireTextOnly().equals("Summarize")) {
                        summaryEntered.countDown(); return summary;
                    }
                    mainEntered.countDown(); return main;
                }
            };
            model = new GatedModel(new AccountedAgentModel(provider, new InMemoryModelAttemptStore(clock),
                    new ModelAttemptPolicy("observation-policy", ModelAttemptPolicy.CostMode.ESTIMATED, false, Duration.ofMinutes(1), 1, Set.of()),
                    request -> new ModelAttemptCost(BigDecimal.ZERO, false), clock));
            model.gate = firstEvidenceRead;
            var agent = Agent.builder().id("context-observation-concurrency").instructions("Answer").model(model).build();
            var options = ContextOptions.of(
                    List.of(new ContextOptions.SummaryPolicy("summary", "g1", "Summarize", policy -> true)), List.of());
            AtomicReference<AgentSession> opened = new AtomicReference<>();
            owner = new LocalSessionAccess.Owner(bound -> {
                AgentSession value = new AgentSession(agent, AgentHarness.builder().clock(clock).build(), AgentRunnerOptions.builder().clock(clock).build(), bound);
                opened.set(value); model.session = value; return value;
            }, clock, new Object(), 0, 0, null, null, options);
            var actor = new CommandIntentInput.IntentActor("test", "observer", CommandIntentInput.ActorKind.SERVICE);
            access = owner.access(actor, "binding", permission -> permission != LocalSessionAccess.Permission.READ || readAllowed.get());
            var creation = accepted(get(access.createSession(ParentScopeRef.of(get(access.creationScope()).scope()), CreateSessionRequest.defaults(), CommandKey.of("create"))));
            session = opened.get();
            handle = access.session(((CommandReceipt.SessionCreated) creation.result()).sessionRef());
            var submission = accepted(get(handle.submit(SubmitRequest.text("original input"), CommandKey.of("submit"))));
            origin = ((CommandReceipt.TurnAccepted) submission.result()).turnRef();
            assertTrue((firstEvidenceRead == null ? mainEntered : firstEvidenceRead.entered).await(5, TimeUnit.SECONDS));
        }

        CommandReceipt prepare() throws Exception {
            var state = get(handle.contextState());
            var receipt = accepted(get(handle.prepareContext(new ContextPreparationRequest.Summary(origin,
                    state.contextRevision(), state.committedHistoryHead(), "summary", Optional.empty(), 64), CommandKey.of("prepare"))));
            assertTrue(summaryEntered.await(5, TimeUnit.SECONDS));
            return receipt;
        }

        Future<ContextWorkResponse> observation(CommandRef preparation, Gate gate) {
            return workers.submit(() -> { model.arm(gate); return get(handle.contextWork(preparation)); });
        }

        public void close() throws Exception {
            Gate gate = model.gate;
            if (gate != null) gate.release.countDown();
            main.complete(response("main-cleanup", "done"));
            summary.complete(response("summary-cleanup", "summary"));
            session.close();
            owner.end();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
