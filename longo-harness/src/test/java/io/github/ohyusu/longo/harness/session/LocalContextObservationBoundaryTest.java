package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import static org.junit.jupiter.api.Assertions.*;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.profile.EffectiveProfile.ContextLimits;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.core.model.AccountedAgentModel;
import io.github.ohyusu.longo.core.model.InMemoryModelAttemptStore;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import io.github.ohyusu.longo.harness.context.ContextRetrievalBinding;
import io.github.ohyusu.longo.harness.context.ContextRetrievedDocument;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class LocalContextObservationBoundaryTest {
    private static final Instant NOW = Instant.parse("2026-10-27T00:00:00Z");

    @Test
    void retrievalCandidateWithNanosecondLifetimeRemainsObservable() throws Exception {
        Duration lifetime = Duration.ofSeconds(1).plusNanos(1);
        try (var fixture = new Fixture(ContextLimits.standard(), lifetime)) {
            var state = get(fixture.session.contextState());
            var request = new ContextPreparationRequest.Retrieval(fixture.origin, state.contextRevision(),
                    state.committedHistoryHead(), "retrieval", Optional.empty(), "original fact", 1);
            var preparation = accepted(get(fixture.session.prepareContext(request, CommandKey.of("prepare-retrieval"))));
            assertTrue(fixture.retrievalEntered.await(5, TimeUnit.SECONDS));
            fixture.documents.complete(List.of(new ContextRetrievedDocument("document", "v1", "original fact", Optional.empty())));

            ContextWorkResponse observed = assertDoesNotThrow(
                    () -> terminal(fixture.session, preparation.commandRef()),
                    "An admitted candidate with a legal lifetime must remain observable through SessionHandle");
            assertEquals(ContextWorkResponse.Execution.SUCCEEDED, observed.execution());
            var candidate = observed.candidate().orElseThrow();
            assertEquals(ContextWorkResponse.CandidateState.AVAILABLE, candidate.state());
            assertEquals(NOW.plus(lifetime).truncatedTo(ChronoUnit.MICROS), candidate.expiresAt());
            assertEquals(0, candidate.expiresAt().getNano() % 1000);
            assertEquals(1, fixture.providerEntries.get(), "Retrieval must not dispatch a model call");
            assertEquals(1, fixture.retrievalEntries.get());
            assertEquals(preparation, accepted(get(fixture.session.prepareContext(request, CommandKey.of("prepare-retrieval")))));
        }
    }

    @Test
    void inheritedNanosecondRunDeadlineRemainsObservable() throws Exception {
        Clock clock = Clock.fixed(NOW.plusNanos(999), ZoneOffset.UTC);
        try (var fixture = new Fixture(ContextLimits.standard(), Duration.ofMinutes(5), clock)) {
            var state = get(fixture.session.contextState());
            var request = new ContextPreparationRequest.Retrieval(fixture.origin, state.contextRevision(),
                    state.committedHistoryHead(), "retrieval", Optional.empty(), "original fact", 1);
            var preparation = accepted(get(fixture.session.prepareContext(request, CommandKey.of("prepare-deadline"))));
            assertTrue(fixture.retrievalEntered.await(5, TimeUnit.SECONDS));

            ContextWorkResponse pending = assertDoesNotThrow(
                    () -> get(fixture.session.contextWork(preparation.commandRef())),
                    "The original Run deadline must be representable in the accepted Context observation");
            Instant originalDeadline = clock.instant().plus(RunLimits.defaults().maxDuration());
            assertEquals(originalDeadline.truncatedTo(ChronoUnit.MICROS), pending.deadline());
            assertFalse(pending.deadline().isAfter(originalDeadline));
            fixture.documents.complete(List.of(new ContextRetrievedDocument("document", "v1", "original fact", Optional.empty())));
            ContextWorkResponse completed = assertDoesNotThrow(() -> terminal(fixture.session, preparation.commandRef()));
            assertEquals(ContextWorkResponse.Execution.SUCCEEDED, completed.execution());
            assertEquals(pending.deadline(), completed.deadline());
            assertEquals(0, completed.candidate().orElseThrow().expiresAt().getNano() % 1000);
        }
    }

    @Test
    void responseEvidenceCapacityCannotMakeAnAcceptedSummaryUnobservable() throws Exception {
        var limits = new ContextLimits(4, 2, 8192, 4096, 64, 128, 64, 4, 4, 1);
        try (var fixture = new Fixture(limits, Duration.ofMinutes(5))) {
            var state = get(fixture.session.contextState());
            var request = new ContextPreparationRequest.Summary(fixture.origin, state.contextRevision(),
                    state.committedHistoryHead(), "summary", Optional.empty(), 64);
            var preparation = accepted(get(fixture.session.prepareContext(request, CommandKey.of("prepare-summary"))));
            assertTrue(fixture.summaryEntered.await(5, TimeUnit.SECONDS),
                    () -> "Summary provider was not entered: " + preparationStatus(fixture.session, preparation.commandRef()));
            // Legal adapter metadata exceeds this work owner's retained budget, while the summary itself fits.
            fixture.summary.complete(response("summary-response", "summary", Map.of("provider.padding", "x".repeat(8192))));

            ContextWorkResponse observed = assertDoesNotThrow(
                    () -> terminal(fixture.session, preparation.commandRef()),
                    "Capacity must be settled by the preparation owner; reading its original receipt must remain possible");
            assertEquals(preparation, observed.preparation());
            assertEquals(ContextWorkResponse.Execution.SUCCEEDED, observed.execution(),
                    "The short candidate fits; its original response already belongs to ModelAttemptStore");
            assertTrue(observed.candidate().isPresent());
            assertTrue(observed.failureCode().isEmpty());
            assertEquals(1, observed.modelAttempts().size());
            assertTrue(observed.modelAttempts().get(0).responseRef().isPresent(),
                    "Observation must project the original store response without another retention charge");
            assertEquals(1, observed.modelAttempts().get(0).usage().inputTokens());
            ContextWorkResponse again = assertDoesNotThrow(() -> get(fixture.session.contextWork(preparation.commandRef())));
            assertEquals(observed.workRevision(), again.workRevision());
            assertEquals(observed.execution(), again.execution());
            assertEquals(observed.modelAttempts(), again.modelAttempts());
            assertEquals(preparation, accepted(get(fixture.session.prepareContext(request, CommandKey.of("prepare-summary")))));
            assertEquals(2, fixture.providerEntries.get(), "Observation and matching retries must not redispatch");
        }
    }

    private static String preparationStatus(SessionHandle session, CommandRef preparation) {
        try {
            var observed = get(session.contextWork(preparation));
            return "execution=" + observed.execution() + ", failureCode=" + observed.failureCode().orElse("<none>")
                    + ", attempts=" + observed.modelAttempts().size();
        } catch (Exception failure) {
            Throwable cause = failure.getCause() == null ? failure : failure.getCause();
            return "observationFailure=" + cause.getClass().getSimpleName() + ": " + cause.getMessage();
        }
    }

    private static ContextWorkResponse terminal(SessionHandle session, CommandRef preparation) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            ContextWorkResponse observed = get(session.contextWork(preparation));
            if (observed.execution() != ContextWorkResponse.Execution.QUEUED
                    && observed.execution() != ContextWorkResponse.Execution.RUNNING) return observed;
            Thread.sleep(1);
        } while (System.nanoTime() < until);
        throw new AssertionError("The original Context preparation did not publish a terminal observation");
    }

    private static <T> T get(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static CommandReceipt accepted(CommandReply<?> reply) {
        assertInstanceOf(CommandReply.Accepted.class, reply, () -> "Original command was not accepted: " + reply);
        return ((CommandReply.Accepted<?>) reply).receipt();
    }

    private static ModelResponse response(String id, String text, Map<String, String> metadata) {
        return new ModelResponse(AgentMessage.assistant(MessageId.of(id), text, List.of()), Optional.of(id),
                ModelResponseStatus.COMPLETE, "stop", new ModelUsage(1, 1, BigDecimal.ZERO), metadata);
    }

    private static final class Fixture implements AutoCloseable {
        final CompletableFuture<ModelResponse> main = new CompletableFuture<>();
        final CompletableFuture<ModelResponse> summary = new CompletableFuture<>();
        final CompletableFuture<List<ContextRetrievedDocument>> documents = new CompletableFuture<>();
        final CountDownLatch mainEntered = new CountDownLatch(1);
        final CountDownLatch summaryEntered = new CountDownLatch(1);
        final CountDownLatch retrievalEntered = new CountDownLatch(1);
        final AtomicInteger providerEntries = new AtomicInteger();
        final AtomicInteger retrievalEntries = new AtomicInteger();
        final HarnessAgent owner;
        final SessionHandle session;
        final TurnRef origin;

        Fixture(ContextLimits limits, Duration lifetime) throws Exception {
            this(limits, lifetime, Clock.fixed(NOW, ZoneOffset.UTC));
        }

        Fixture(ContextLimits limits, Duration lifetime, Clock clock) throws Exception {
            AgentModel provider = new AgentModel() {
                public String id() { return "context-observation-boundary"; }
                public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
                public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                        Consumer<ModelStreamEvent> events) {
                    providerEntries.incrementAndGet();
                    if (request.messages().get(0).requireTextOnly().equals("Summarize the original facts")) {
                        summaryEntered.countDown();
                        return summary;
                    }
                    mainEntered.countDown();
                    return main;
                }
            };
            var model = new AccountedAgentModel(provider, new InMemoryModelAttemptStore(clock),
                    new ModelAttemptPolicy("observation-policy", ModelAttemptPolicy.CostMode.ESTIMATED,
                            false, Duration.ofMinutes(1), 1, Set.of()),
                    request -> new ModelAttemptCost(BigDecimal.ZERO, false), clock);
            var source = new ContextRetrievalBinding("records", "g1", query -> true, query -> {
                retrievalEntries.incrementAndGet();
                retrievalEntered.countDown();
                return documents;
            }, (query, document) -> true, (query, document) -> 1.0);
            var options = new ContextOptions(
                    List.of(new ContextOptions.SummaryPolicy("summary", "g1", "Summarize the original facts", policy -> true)),
                    List.of(new ContextOptions.RetrievalPolicy("retrieval", "g1", List.of(source), policy -> true)),
                    limits, lifetime);
            var agent = Agent.builder().id("context-observation-agent").instructions("Answer").model(model).build();
            owner = HarnessAgent.builder(agent, AgentHarness.builder().clock(clock).build())
                .runnerOptions(AgentRunnerOptions.builder().clock(clock).build())
                .context(options)
                .build();
            try {
                var access = owner.sessionAccess();
                var creation = accepted(get(access.createSession(ParentScopeRef.of(get(access.creationScope()).scope()),
                        CreateSessionRequest.defaults(), CommandKey.of("create"))));
                session = access.session(((CommandReceipt.SessionCreated)
                        creation.result()).sessionRef());
                var submission = accepted(get(session.submit(SubmitRequest.text("original input"), CommandKey.of("submit"))));
                origin = ((CommandReceipt.TurnAccepted) submission.result()).turnRef();
                assertTrue(mainEntered.await(5, TimeUnit.SECONDS), "Original Run provider boundary must be entered");
            } catch (Exception | Error failure) {
                owner.close();
                throw failure;
            }
        }

        @Override
        public void close() {
            main.complete(response("main-cleanup", "done", Map.of()));
            summary.complete(response("summary-cleanup", "summary", Map.of()));
            documents.complete(List.of());
            owner.close();
        }
    }
}
