package io.github.ohyusu.longo.harness.session;

import java.security.MessageDigest;
import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.core.model.*;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.context.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class LocalContextAdmissionTest {
    @Test
    void cancelledWorkExposesLateOriginalResponseWithoutReopeningOrSpendingReadCapacity() throws Exception {
        try (var fixture = new Fixture(2, ContextPreparationRequest.Kind.SUMMARY)) {
            var session = fixture.session;
            var origin = fixture.start();
            var request = new ContextPreparationRequest.Summary(origin, 0, session.historyHead, "summary", Optional.empty(), 64);
            var receipt = session.contextWork.prepare(request, "summary", session.actor, () -> {}, () -> {}, () -> {});
            assertTrue(fixture.sideEntered.await(5, TimeUnit.SECONDS));
            session.contextWork.cancel(receipt.commandRef(), "cancel", session.actor, () -> {});
            var before = session.contextWork.observe(receipt.commandRef());
            long revision = session.revision, retained = session.memoryEvidenceAllocated;
            int materials = session.privateEvidence.size();
            assertEquals(ContextWorkResponse.Execution.CANCELLED, before.execution());
            assertTrue(before.modelAttempts().get(0).responseRef().isEmpty());
            fixture.side.complete(new ModelResponse(AgentMessage.assistant(MessageId.of("late-summary"), "late summary", List.of()),
                    Optional.of("late-provider-response"), ModelResponseStatus.COMPLETE, "stop", ModelUsage.tokens(17, 3), Map.of()));
            ContextWorkResponse observed = null;
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            do {
                observed = session.contextWork.observe(receipt.commandRef());
                if (observed.modelAttempts().get(0).responseRef().isPresent()) break;
                Thread.sleep(5);
            } while (System.nanoTime() < until);
            var attempt = observed.modelAttempts().get(0);
            assertEquals(before.readCut().revision(), observed.readCut().revision());
            assertNotEquals(before.attemptObservation().orElseThrow().stateRef(), observed.attemptObservation().orElseThrow().stateRef());
            assertEquals(17, attempt.usage().inputTokens());
            assertEquals(3, attempt.usage().outputTokens());
            var responseRef = attempt.responseRef().orElseThrow();
            byte[] bytes = session.views.bytes(responseRef);
            assertEquals(responseRef, "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
            for (int i = 0; i < 10; i++) {
                assertArrayEquals(bytes, session.views.bytes(responseRef));
                assertEquals(ContextWorkResponse.Execution.CANCELLED, session.contextWork.observe(receipt.commandRef()).execution());
            }
            assertTrue(observed.candidate().isEmpty());
            assertEquals(revision, session.revision);
            assertEquals(retained, session.memoryEvidenceAllocated);
            assertEquals(materials, session.privateEvidence.size());
            assertEquals(2, fixture.providerEntries.get());
        }
    }

    @Test
    void exhaustedOriginalLogicalBudgetRejectsRepeatedPreparationWithoutRetainedBytesOrCommands() throws Exception {
        try (var fixture = new Fixture(1, ContextPreparationRequest.Kind.SUMMARY)) {
            var session = fixture.session;
            var origin = fixture.start();
            var request = new ContextPreparationRequest.Summary(origin, 0, session.historyHead, "summary", Optional.empty(), 64);
            long bytes = session.memoryEvidenceAllocated;
            int materials = session.privateEvidence.size(), commands = session.commands.size();
            for (int index = 0; index < 20; index++) {
                var failure = assertThrows(SessionCommandRejectedException.class, () -> session.contextWork.prepare(
                        request, "rejected-summary", session.actor, () -> {}, () -> {}, () -> {}));
                assertEquals("TARGET_NOT_ACTIONABLE", failure.code());
            }
            assertEquals(bytes, session.memoryEvidenceAllocated);
            assertEquals(materials, session.privateEvidence.size());
            assertEquals(commands, session.commands.size());
            assertEquals(1, fixture.providerEntries.get());
        }
    }

    @Test
    void confirmedRetrievalWinsOverElapsedDeadlineAndCancelWhileOwnerCallbackIsDelayed() throws Exception {
        try (var fixture = new Fixture(2, ContextPreparationRequest.Kind.RETRIEVAL)) {
            var session = fixture.session;
            var origin = fixture.start();
            var request = new ContextPreparationRequest.Retrieval(origin, 0, session.historyHead, "retrieval",
                    Optional.of(fixture.clock.instant().plusSeconds(5)), "facts", 1);
            var receipt = session.contextWork.prepare(request, "prepare", session.actor, () -> {}, () -> {}, () -> {});
            assertTrue(fixture.sourceEntered.await(5, TimeUnit.SECONDS));
            // The fixture has one boundary worker. This queued barrier runs only after
            // the retrieval's completion forwarding is installed; entering the reader
            // alone does not establish that ordering.
            session.contextBoundary(() -> CompletableFuture.completedFuture(null))
                    .stage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            var completed = new CompletableFuture<Void>();
            Thread callback = new Thread(() -> {
                try {
                    fixture.documents.complete(List.of(new ContextRetrievedDocument("document", "v1", "original fact", Optional.empty())));
                    completed.complete(null);
                } catch (Throwable failure) { completed.completeExceptionally(failure); }
            }, "context-confirmed-callback-test");
            synchronized (session.lock) {
                callback.start();
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (callback.getState() != Thread.State.BLOCKED && System.nanoTime() < until) Thread.onSpinWait();
                assertEquals(Thread.State.BLOCKED, callback.getState(), "Owner completion callback must be waiting for the held Session lock");
                fixture.clock.at = fixture.clock.at.plusSeconds(10);
                var cancelled = session.contextWork.cancel(receipt.commandRef(), "cancel", session.actor, () -> {});
                assertSame(cancelled, session.contextWork.cancel(receipt.commandRef(), "cancel", session.actor, () -> {}));
                var observed = session.contextWork.observe(receipt.commandRef());
                assertEquals(ContextWorkResponse.Execution.SUCCEEDED, observed.execution());
                assertEquals(ContextWorkResponse.CandidateState.INVALIDATED, observed.candidate().orElseThrow().state());
                assertEquals(fixture.clock.instant().minusSeconds(10).plusSeconds(300), observed.candidate().orElseThrow().expiresAt());
                assertSame(receipt, session.contextWork.prepare(request, "prepare", session.actor, () -> {}, () -> {}, () -> {}));
            }
            completed.get(5, TimeUnit.SECONDS);
            callback.join(5000);
            assertFalse(callback.isAlive());
            assertEquals(1, fixture.providerEntries.get());
            assertEquals(1, fixture.sourceEntries.get());
        }
    }

    @ParameterizedTest
    @EnumSource(ContextPreparationRequest.Kind.class)
    void undeclaredPreparationKindIsRejectedBeforePolicyOrExternalWork(ContextPreparationRequest.Kind declaredKind) throws Exception {
        try (var fixture = new Fixture(2, declaredKind)) {
            var session = fixture.session;
            var origin = fixture.start();
            ContextPreparationRequest request = declaredKind == ContextPreparationRequest.Kind.SUMMARY
                    ? new ContextPreparationRequest.Retrieval(origin, 0, session.historyHead, "retrieval", Optional.empty(), "facts", 1)
                    : new ContextPreparationRequest.Summary(origin, 0, session.historyHead, "summary", Optional.empty(), 64);
            long bytes = session.memoryEvidenceAllocated;
            int materials = session.privateEvidence.size(), commands = session.commands.size();
            var failure = assertThrows(SessionCommandRejectedException.class, () -> session.contextWork.prepare(
                    request, "undeclared-kind", session.actor, () -> {}, () -> {}, () -> {}));
            assertEquals("REQUIRED_GUARANTEE_UNSUPPORTED", failure.code());
            assertEquals(0, fixture.policyEntries.get());
            assertEquals(0, fixture.sourceEntries.get());
            assertEquals(1, fixture.providerEntries.get(), "Only the original foreground model call may run");
            assertEquals(bytes, session.memoryEvidenceAllocated);
            assertEquals(materials, session.privateEvidence.size());
            assertEquals(commands, session.commands.size());
        }
    }

    @Test
    void rejectsContextWithoutAnyDeclaredPreparationPolicy() {
        assertThrows(IllegalArgumentException.class, () -> ContextOptions.of(List.of(), List.of()));
    }

    private static final class MutableClock extends Clock {
        volatile Instant at = Instant.parse("2026-10-27T00:00:00Z");
        public Instant instant() { return at; }
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
    }

    private static final class Fixture implements AutoCloseable {
        final MutableClock clock = new MutableClock();
        final CompletableFuture<ModelResponse> main = new CompletableFuture<>();
        final CompletableFuture<ModelResponse> side = new CompletableFuture<>();
        final CompletableFuture<List<ContextRetrievedDocument>> documents = new CompletableFuture<>();
        final CountDownLatch providerEntered = new CountDownLatch(1), sourceEntered = new CountDownLatch(1);
        final CountDownLatch sideEntered = new CountDownLatch(1);
        final AtomicInteger providerEntries = new AtomicInteger(), sourceEntries = new AtomicInteger();
        final AtomicInteger policyEntries = new AtomicInteger();
        final AgentSession session;
        Fixture(int calls, ContextPreparationRequest.Kind declaredKind) {
            AgentModel provider = new AgentModel() {
                public String id() { return "context-admission-test"; }
                public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
                public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink) {
                    if (providerEntries.incrementAndGet() == 1) { providerEntered.countDown(); return main; }
                    sideEntered.countDown(); return side;
                }
            };
            var model = new AccountedAgentModel(provider, new InMemoryModelAttemptStore(clock),
                    new ModelAttemptPolicy("policy", ModelAttemptPolicy.CostMode.ESTIMATED, false, Duration.ofMinutes(1), 1, Set.of()),
                    request -> new ModelAttemptCost(BigDecimal.ZERO, false), clock);
            var agent = Agent.builder().id("context-admission").instructions("Answer").model(model).build();
            var sources = new ContextRetrievalBinding("source", "g1", query -> true, query -> {
                sourceEntries.incrementAndGet(); sourceEntered.countDown(); return documents;
            }, (query, document) -> true, (query, document) -> 1);
            var options = ContextOptions.of(
                    declaredKind == ContextPreparationRequest.Kind.SUMMARY
                            ? List.of(new ContextOptions.SummaryPolicy("summary", "g1", "Summarize", policy -> {
                                policyEntries.incrementAndGet(); return true;
                            })) : List.of(),
                    declaredKind == ContextPreparationRequest.Kind.RETRIEVAL
                            ? List.of(new ContextOptions.RetrievalPolicy("retrieval", "g1", List.of(sources), policy -> {
                                policyEntries.incrementAndGet(); return true;
                            })) : List.of());
            session = new AgentSession(agent, AgentHarness.builder().clock(clock).build(),
                    AgentRunnerOptions.builder().clock(clock).maxConcurrentRuns(1).build(), 4);
            session.contextWork = new LocalContextOperations(session, options);
            session.profile = EffectiveProfile.withContextOperations(session.profile, options.limits());
            session.configuration = SessionConfiguration.initial(session.publicRef, RunLimits.builder().maxProviderTurns(calls).build());
            session.configurations.put(session.configuration.digest(), session.configuration);
            session.privateEvidence.put(session.configuration.digest(), session.configuration.bytes());
            session.initializeMemory();
        }
        TurnRef start() throws Exception {
            var receipt = session.submit("original input", "submit");
            assertTrue(providerEntered.await(5, TimeUnit.SECONDS), () -> {
                var outcome = session.completion(receipt.targetTurn().orElseThrow().turnId()).toCompletableFuture().getNow(null);
                return outcome == null ? "No provider and no terminal outcome" : "No provider: " + outcome.failureCode();
            });
            return TurnRef.of(session.publicRef, receipt.targetTurn().orElseThrow().turnId());
        }
        public void close() {
            session.close();
            main.complete(ModelResponse.completed(AgentMessage.assistant(MessageId.of("cleanup"), "done", List.of())));
            side.complete(ModelResponse.completed(AgentMessage.assistant(MessageId.of("side-cleanup"), "done", List.of())));
            documents.complete(List.of());
        }
    }
}
