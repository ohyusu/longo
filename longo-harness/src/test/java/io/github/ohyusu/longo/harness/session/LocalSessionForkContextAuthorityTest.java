package io.github.ohyusu.longo.harness.session;

import static org.junit.jupiter.api.Assertions.*;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.error.ErrorInfo;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.core.model.*;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** Exercises the real Local authority with a controlled, in-process model. */
class LocalSessionForkContextAuthorityTest {
    @Test
    void revokedOriginalReadRejectsNewSummaryWithoutConsumingItsKey() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.start();
            fixture.originalRead.set(false);
            var key = CommandKey.of("summary");
            var reply = get(fixture.target.prepareContext(fixture.request, key));
            var denied = assertInstanceOf(CommandReply.AcceptanceUnconfirmed.class, reply,
                    "A new Summary must not send inherited source bytes after original READ revocation");
            assertEquals(CommandReply.AcceptanceUnconfirmed.Reason.AUTHORITY_UNDISCLOSED, denied.reason());
            assertEquals("FORBIDDEN", ((ErrorInfo) denied.errorDeclaration().orElseThrow()).code());
            assertEquals(0, fixture.summaryEntries.get());

            fixture.originalRead.set(true);
            assertEquals(CommandLookup.Status.ABSENT_AT_READ, get(fixture.target.command(key)).status());
            var admitted = accepted(get(fixture.target.prepareContext(fixture.request, key)));
            assertTrue(fixture.summaryEntered.await(5, TimeUnit.SECONDS));
            fixture.summaryResponse.complete(response("summary-response", "summary of the original secret"));
            assertEquals(ContextWorkResponse.Execution.SUCCEEDED, fixture.terminal(admitted.commandRef()).execution());
            assertEquals(1, fixture.summaryEntries.get());
        }
    }

    @Test
    void originalReadRevokedDuringSummaryPreventsCandidatePublication() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.start();
            var admitted = accepted(get(fixture.target.prepareContext(fixture.request, CommandKey.of("summary"))));
            assertTrue(fixture.summaryEntered.await(5, TimeUnit.SECONDS));
            assertTrue(fixture.summaryRequest.get().messages().stream()
                    .anyMatch(message -> message.requireTextOnly().contains("original secret")));
            fixture.originalRead.set(false);
            fixture.summaryResponse.complete(response("revoked-summary", "must not become a candidate"));

            var result = fixture.terminal(admitted.commandRef());
            assertEquals(ContextWorkResponse.Execution.FAILED, result.execution(),
                    "A response obtained after source READ revocation cannot become usable Context");
            assertTrue(result.candidate().isEmpty());
            assertEquals(1, fixture.summaryEntries.get());
            fixture.originalRead.set(true);
            assertEquals(ContextWorkResponse.Execution.FAILED, get(fixture.target.contextWork(admitted.commandRef())).execution());
        }
    }

    @Test
    void contextObservationRequiresOriginalReadEvenWhenCurrentTargetReadIsGranted() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.start();
            var admitted = accepted(get(fixture.target.prepareContext(fixture.request, CommandKey.of("summary"))));
            assertTrue(fixture.summaryEntered.await(5, TimeUnit.SECONDS));
            fixture.summaryResponse.complete(response("completed-summary", "summary of the original secret"));
            assertEquals(ContextWorkResponse.Execution.SUCCEEDED, fixture.terminal(admitted.commandRef()).execution());
            assertEquals(ContextWorkResponse.CandidateState.AVAILABLE,
                    get(fixture.target.contextWork(admitted.commandRef())).candidate().orElseThrow().state());

            fixture.originalRead.set(false);
            var failure = assertThrows(ExecutionException.class, () -> get(fixture.target.contextWork(admitted.commandRef())),
                    "The independently granted target access must not bypass its original fork source fence");
            var denied = assertInstanceOf(ReadFailure.class, failure.getCause());
            assertEquals("FORBIDDEN", ((ErrorInfo) denied.errorDeclaration().orElseThrow()).code());
            assertEquals(1, fixture.summaryEntries.get());
        }
    }

    private static <T> T get(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private static CommandReceipt accepted(CommandReply<?> reply) {
        return assertInstanceOf(CommandReply.Accepted.class, reply).receipt();
    }

    private static ModelResponse response(String id, String text) {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of(id), text, List.of()));
    }

    private static void settle(SessionHandle handle, TurnRef turn) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            var observed = get(handle.turn(turn)).turn();
            if (observed.progress().state() == TurnView.Progress.State.TERMINAL) {
                assertEquals(TurnView.Termination.Reason.COMPLETED, observed.progress().termination().orElseThrow().reason());
                return;
            }
            Thread.sleep(5);
        } while (System.nanoTime() < until);
        throw new AssertionError("Original controlled Turn did not settle");
    }

    private static final class Fixture implements AutoCloseable {
        final AtomicBoolean originalRead = new AtomicBoolean(true);
        final AtomicInteger mainEntries = new AtomicInteger(), summaryEntries = new AtomicInteger();
        final AtomicReference<ModelRequest> summaryRequest = new AtomicReference<>();
        final CountDownLatch targetEntered = new CountDownLatch(1), summaryEntered = new CountDownLatch(1);
        final CompletableFuture<ModelResponse> mainResponse = new CompletableFuture<>(), summaryResponse = new CompletableFuture<>();
        final HarnessAgent owner;
        SessionHandle target;
        AgentSession originalTarget;
        ContextPreparationRequest.Summary request;

        Fixture() {
            Clock clock = Clock.systemUTC();
            AgentModel provider = new AgentModel() {
                public String id() { return "fork-context-source-authority"; }
                public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
                public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                        Consumer<ModelStreamEvent> sink) {
                    if (request.messages().get(0).requireTextOnly().equals("Summarize exact history.")) {
                        summaryRequest.set(request);
                        summaryEntries.incrementAndGet();
                        summaryEntered.countDown();
                        return summaryResponse;
                    }
                    if (mainEntries.incrementAndGet() == 1) {
                        return CompletableFuture.completedFuture(response("source-answer", "original secret answer"));
                    }
                    targetEntered.countDown();
                    return mainResponse;
                }
            };
            var model = new AccountedAgentModel(provider, new InMemoryModelAttemptStore(clock),
                    new ModelAttemptPolicy("fork-context-policy", ModelAttemptPolicy.CostMode.ESTIMATED,
                            false, Duration.ofMinutes(1), 1, Set.of()),
                    ignored -> new ModelAttemptCost(BigDecimal.ZERO, false), clock);
            var retrieval = new io.github.ohyusu.longo.harness.context.ContextRetrievalBinding(
                    "unused", "g1", ignored -> true,
                    query -> { throw new AssertionError("This regression must not dispatch retrieval"); },
                    (query, document) -> true, (query, document) -> 1.0);
            var options = ContextOptions.of(List.of(new ContextOptions.SummaryPolicy(
                    "summary", "g1", "Summarize exact history.", ignored -> true)),
                    List.of(new ContextOptions.RetrievalPolicy("unused", "g1", List.of(retrieval), ignored -> true)));
            // Acquisition is the last constructor operation; all fallible Session setup is inside try-with-resources.
            owner = HarnessAgent.builder(Agent.builder().id("fork-context-agent").instructions("Answer").model(model).build(), AgentHarness.builder().clock(clock).build())
                .runnerOptions(AgentRunnerOptions.builder().clock(clock).build())
                .context(options)
                .forks(LocalSessionForks.LOCAL_LIMITS)
                .build();
        }

        void start() throws Exception {
            var actor = new CommandIntentInput.IntentActor("host", "actor", CommandIntentInput.ActorKind.HUMAN);
            var originalAccess = owner.sessionAccess(actor, "owner",
                    permission -> permission != LocalSessionAccess.Permission.READ || originalRead.get());
            // Same real owner/actor partition, independently current READ. The fork retains the first source fence.
            var targetAccess = owner.sessionAccess(actor, "owner", ignored -> true);
            var parent = ParentScopeRef.of(get(originalAccess.creationScope()).scope());
            var created = accepted(get(originalAccess.createSession(parent, CreateSessionRequest.defaults(), CommandKey.of("create"))));
            var source = originalAccess.session(((CommandReceipt.SessionCreated) created.result()).sessionRef());
            var original = (CommandReceipt.TurnAccepted) accepted(get(source.submit(
                    SubmitRequest.text("original secret input"), CommandKey.of("source-input")))).result();
            settle(source, original.turnRef());
            var fork = (CommandReceipt.SessionForked) accepted(get(originalAccess.forkSession(parent,
                    new ForkSessionRequest(source.ref(), new ForkSessionRequest.Prefix(get(source.snapshot()).historyHead()),
                            CreateSessionRequest.defaults()), CommandKey.of("fork")))).result();
            target = targetAccess.session(fork.sessionRef());
            var next = (CommandReceipt.TurnAccepted) accepted(get(target.submit(
                    SubmitRequest.text("derive"), CommandKey.of("target-input")))).result();
            assertTrue(targetEntered.await(5, TimeUnit.SECONDS));
            var state = get(target.contextState());
            request = new ContextPreparationRequest.Summary(next.turnRef(), state.contextRevision(),
                    state.committedHistoryHead(), "summary", Optional.empty(), 128);
            var resolve = LocalSessionAccess.class.getDeclaredMethod("resolve", SessionRef.class, LocalSessionAccess.Permission.class);
            resolve.setAccessible(true);
            originalTarget = (AgentSession) resolve.invoke(targetAccess, target.ref(), LocalSessionAccess.Permission.READ);
        }

        ContextWorkResponse terminal(CommandRef command) throws Exception {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            do {
                // Internal facts are observed only to wait for response settlement while public READ is intentionally revoked.
                var work = originalTarget.contextWork.observe(command);
                if (work.execution() != ContextWorkResponse.Execution.QUEUED
                        && work.execution() != ContextWorkResponse.Execution.RUNNING) return work;
                Thread.sleep(5);
            } while (System.nanoTime() < until);
            throw new AssertionError("Controlled Summary did not settle");
        }

        public void close() {
            try { owner.close(); }
            finally {
                mainResponse.complete(response("main-cleanup", "done"));
                summaryResponse.complete(response("summary-cleanup", "done"));
            }
        }
    }
}
