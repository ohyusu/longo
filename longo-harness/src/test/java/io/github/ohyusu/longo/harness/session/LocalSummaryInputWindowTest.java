package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.message.ProviderContinuation;
import static org.junit.jupiter.api.Assertions.*;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.core.interpreter.CausalCommitException;
import io.github.ohyusu.longo.core.model.*;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import io.github.ohyusu.longo.harness.context.ContextRetrievalBinding;
import io.github.ohyusu.longo.harness.context.ContextSummaryCandidate;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

/** Public Session entry points must budget the adopted Summary's complete request. */
class LocalSummaryInputWindowTest {
    @ParameterizedTest
    @CsvSource({
            "2, 0, 4, true, none",
            "2, 0, 8, true, none",
            "4, 6, 4, true, none",
            "2, 0, 4, false, none",
            "2, 0, 3, true, budget.input-messages"
    })
    void selectedSourceAndFinalInputWindowsRemainIndependent(int seedTurns, int originWindow,
            int maxInputMessages, boolean selectSummary, String failureCode) throws Exception {
        int originNumber = seedTurns + 1;
        var clock = Clock.systemUTC();
        var originReply = new CompletableFuture<ModelResponse>();
        var originEntered = new CountDownLatch(1);
        var ordinaryCalls = new AtomicInteger();
        var summaryCalls = new AtomicInteger();
        var requests = new ConcurrentHashMap<Integer, ModelRequest>();
        AgentModel provider = new AgentModel() {
            public String id() { return "summary-input-window"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                if (request.messages().get(0).requireTextOnly().equals("Summarize")) {
                    String source = request.messages().get(1).requireTextOnly();
                    assertTrue(source.contains("answer "));
                    assertFalse(source.contains("PRIVATE_SENTINEL"));
                    assertFalse(source.contains("providerContinuation"));
                    summaryCalls.incrementAndGet();
                    return CompletableFuture.completedFuture(response("summary-result", "summary facts"));
                }
                int number = ordinaryCalls.incrementAndGet();
                requests.put(number, request);
                if (number == originNumber) {
                    originEntered.countDown();
                    return originReply;
                }
                return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage
                        .builder(MessageId.of("answer-" + number), MessageRole.ASSISTANT).text("answer " + number)
                        .metadata(Map.of("internal", "PRIVATE_SENTINEL_METADATA"))
                        .providerContinuation(new ProviderContinuation("summary-input-window", Optional.of("model"),
                                "opaque", "PRIVATE_SENTINEL_CONTINUATION")).build()));
            }
        };
        var model = new AccountedAgentModel(provider, new InMemoryModelAttemptStore(clock),
                new ModelAttemptPolicy("summary-window-policy", ModelAttemptPolicy.CostMode.ESTIMATED,
                        false, Duration.ofMinutes(1), 1, Set.of()),
                request -> new ModelAttemptCost(BigDecimal.ZERO, false), clock);
        var unusedSource = new ContextRetrievalBinding("unused", "g1", query -> true,
                query -> { throw new AssertionError("Summary adoption must not call Retrieval"); },
                (query, document) -> true, (query, document) -> 1);
        var context = ContextOptions.of(
                List.of(new ContextOptions.SummaryPolicy("summary", "g1", "Summarize", policy -> true)),
                List.of(new ContextOptions.RetrievalPolicy("retrieval", "g1", List.of(unusedSource), policy -> true)));
        var definition = Agent.builder().id("summary-input-window").instructions("Answer").model(model).build();
        try (var owner = HarnessAgent.builder(definition, AgentHarness.builder().clock(clock).build())
                .runnerOptions(AgentRunnerOptions.builder().clock(clock).build())
                .maxSessionUpdates(2)
                .context(context)
                .build()) {
            var access = owner.sessionAccess();
            var creation = accepted(get(access.createSession(
                    ParentScopeRef.of(get(access.creationScope()).scope()), CreateSessionRequest.defaults(),
                    CommandKey.of("create"))));
            try (var handle = access.session(((CommandReceipt.SessionCreated) creation.result()).sessionRef())) {
                for (int seed = 1; seed <= seedTurns; seed++) {
                    completed(handle, submit(handle, SubmitRequest.text("seed " + seed), "seed-" + seed));
                }
                if (originWindow != 0) updateWindow(handle, originWindow, "bound-origin-input");
                var origin = submit(handle, SubmitRequest.text("origin"), "origin");
                assertTrue(originEntered.await(5, TimeUnit.SECONDS));
                assertTrue(requests.get(originNumber).messages().stream()
                        .anyMatch(message -> message.providerContinuation().isPresent()),
                        "Ordinary replay retains the private continuation on the original assistant message");
                assertEquals(6, requests.get(originNumber).messages().size(),
                        "The real source is SYSTEM, two earlier USER/ASSISTANT pairs, and the origin input");
                if (originWindow != 0) {
                    assertEquals("seed 3", requests.get(originNumber).messages().get(1).requireTextOnly(),
                            "The selected source starts after older canonical history, not at Session genesis");
                }

                var cut = get(handle.contextState());
                var preparation = accepted(get(handle.prepareContext(new ContextPreparationRequest.Summary(
                        origin, cut.contextRevision(), cut.committedHistoryHead(), "summary", Optional.empty(), 64),
                        CommandKey.of("prepare"))));
                var ready = summaryReady(handle, preparation.commandRef());
                assertEquals(1, summaryCalls.get());
                var use = new ContextUse(preparation.commandRef(), ready.candidate().orElseThrow().materialRef(),
                        ready.request().expectedContextRevision());
                originReply.complete(response("answer-" + originNumber, "answer " + originNumber));
                completed(handle, origin);

                updateWindow(handle, maxInputMessages, "bound-next-input");
                assertEquals(maxInputMessages, get(handle.configuration()).configuration().runLimits().maxInputMessages());
                SubmitRequest next = SubmitRequest.text("adopt");
                if (selectSummary) next = next.withContext(use);
                var nextTurn = submit(handle, next, "adopt");
                if (!failureCode.equals("none")) {
                    var terminal = terminated(handle, nextTurn);
                    assertEquals(TurnView.Termination.Reason.FAILED, terminal.reason());
                    assertEquals(Optional.of(failureCode), terminal.code(),
                            "A valid Summary may still exceed the final request budget; do not truncate its suffix");
                    assertEquals(originNumber, ordinaryCalls.get(), "An over-budget request must not enter the provider");
                    return;
                }
                completed(handle, nextTurn);

                assertEquals(originNumber + 1, ordinaryCalls.get(), "The next Turn dispatches exactly once");
                var projected = requests.get(originNumber + 1).messages();
                assertEquals(4, projected.size(), "The complete provider request stays within its declared bound");
                assertEquals(List.of(MessageRole.SYSTEM, selectSummary ? MessageRole.CONTEXT : MessageRole.USER,
                                MessageRole.ASSISTANT, MessageRole.USER),
                        projected.stream().map(AgentMessage::role).toList());
                assertEquals(requests.get(originNumber).messages().get(0).content(), projected.get(0).content());
                assertEquals(selectSummary ? "summary facts" : "origin", projected.get(1).requireTextOnly());
                assertEquals(MessageId.of("answer-" + originNumber), projected.get(2).id());
                assertEquals("adopt", projected.get(3).requireTextOnly());
            }
        } finally {
            originReply.complete(response("answer-cleanup", "done"));
        }
    }

    @Test
    void aChangedSourceFactCannotBeReplacedByTheRetainedSummaryPrefix() {
        var system = AgentMessage.system(MessageId.of("instructions"), "Answer");
        var original = AgentMessage.user(MessageId.of("original-input"), "original fact");
        var candidate = ContextSummaryCandidate.fromResponse(List.of(system, original),
                response("summary", "summary facts"), 64);
        var changed = List.of(system, AgentMessage.user(original.id(), "different fact"));
        assertFalse(candidate.matchesPrefix(changed));
        assertThrows(IllegalArgumentException.class,
                () -> candidate.project(changed, MessageId.of("projection"), Map.of()));
    }

    @Test
    void selectedCanonicalWindowKeepsClosedToolPairsAndEveryLaterFact() {
        var input = AgentMessage.user(MessageId.of("source-input"), "source");
        var call = new ToolCall(ToolCallId.of("source-call"), "lookup", "{}");
        var intent = AgentMessage.assistant(MessageId.of("source-intent"), "", List.of(call));
        var result = ToolResult.success("observed");
        var observation = AgentMessage.tool(MessageId.of("source-result"), call.id(), result.payload(),
                ToolResultFact.from(call.toolName(), result), Map.of());
        var origin = AgentMessage.user(MessageId.of("origin-input"), "origin");
        var prefix = List.of(input, intent, observation, origin);
        var suffix = AgentMessage.assistant(MessageId.of("origin-answer"), "answer", List.of());
        var history = new ArrayList<AgentMessage>();
        history.add(AgentMessage.user(MessageId.of("older-input"), "older"));
        history.addAll(prefix);
        history.add(suffix);
        var actual = historyWindow(history, prefix, 2, 20);
        assertEquals(List.of(input, intent, observation, origin, suffix), actual);
        assertEquals(List.of(origin, suffix), historyWindow(history, List.of(), 2, 20),
                "Unselected Context retains the ordinary causal tail");
    }

    enum SourceMismatch { CHANGED, MISSING, INTERLEAVED, OUTSIDE_BOUND }

    @ParameterizedTest
    @EnumSource(SourceMismatch.class)
    void canonicalFactsMustMatchTheWholeOriginalWindow(SourceMismatch mismatch) {
        var input = AgentMessage.user(MessageId.of("source-input"), "source");
        var answer = AgentMessage.assistant(MessageId.of("source-answer"), "answer", List.of());
        var origin = AgentMessage.user(MessageId.of("origin-input"), "origin");
        var prefix = List.of(input, answer, origin);
        var history = new ArrayList<>(prefix);
        history.add(AgentMessage.assistant(MessageId.of("origin-answer"), "done", List.of()));
        switch (mismatch) {
            case CHANGED -> history.set(1, AgentMessage.assistant(answer.id(), "different fact", List.of()));
            case MISSING -> history.remove(0);
            case INTERLEAVED -> history.add(1, AgentMessage.assistant(MessageId.of("unexpected"), "inserted", List.of()));
            case OUTSIDE_BOUND -> { }
        }
        var failure = assertThrows(CausalCommitException.class,
                () -> historyWindow(history, prefix, 2, mismatch == SourceMismatch.OUTSIDE_BOUND ? 2 : 20));
        assertEquals("context.source-prefix-changed", failure.reasonCode());
        assertFalse(failure.outcomeUnknown());
    }

    @Test
    void canonicalOwnerRejectsDuplicateIdentitiesBeforeAWindowCanBecomeAmbiguous() {
        var clock = Clock.systemUTC();
        var session = SessionId.of("ambiguous-summary-source");
        var message = AgentMessage.user(MessageId.of("duplicated"), "source");
        var store = new InMemorySessionStore();
        var failure = assertThrows(CompletionException.class, () -> store.append(session, 0, List.of(
                new SessionEntry(1, RunId.of("original"), message, clock.instant(), Map.of()),
                new SessionEntry(2, RunId.of("original"), message, clock.instant(), Map.of())))
                .toCompletableFuture().join());
        assertEquals("session.duplicate-message-id",
                assertInstanceOf(SessionAppendRejectedException.class, failure.getCause()).reasonCode());
        assertEquals(0, store.head(session).toCompletableFuture().join().version());
    }

    @Test
    void selectedSummaryCannotHideAnUnresolvedToolRepair() {
        var clock = Clock.systemUTC();
        var session = SessionId.of("summary-repair");
        var original = AgentMessage.user(MessageId.of("source-input"), "source");
        var call = new ToolCall(ToolCallId.of("unsettled"), "write", "{}");
        var intent = AgentMessage.assistant(MessageId.of("unsettled-intent"), "", List.of(call));
        var store = new InMemorySessionStore();
        store.append(session, 0, List.of(
                new SessionEntry(1, RunId.of("original"), original, clock.instant(), Map.of()),
                new SessionEntry(2, RunId.of("original"), intent, clock.instant(), Map.of(
                        "causalBoundary", "tool-intent", "toolDispatchableCalls", "1", "toolParallelLinks", "0"))))
                .toCompletableFuture().join();
        var committer = new SessionCausalCommitter(session, store, RunId.of("adopting"),
                clock.instant().plusSeconds(30), () -> false, clock, new SessionBoundaryInvoker(Runnable::run),
                List.of(original));
        var failure = assertThrows(CausalCommitException.class, () -> committer.loadPrior(1, 20));
        assertEquals("session.unresolved-tool-outcome", failure.reasonCode());
        var entries = store.page(SessionCursor.start(session), 10).toCompletableFuture().join().entries();
        assertEquals(3, entries.size());
        assertEquals(ToolResult.Outcome.UNKNOWN, entries.get(2).message().toolResult().orElseThrow().outcome());
    }

    private static List<AgentMessage> historyWindow(List<AgentMessage> current, List<AgentMessage> original,
            int ordinaryLimit, int sourceLimit) {
        var clock = Clock.systemUTC();
        var session = SessionId.of("summary-source-window");
        var store = new InMemorySessionStore();
        var entries = new ArrayList<SessionEntry>();
        for (var message : current) entries.add(new SessionEntry(entries.size() + 1L, RunId.of("original"),
                message, clock.instant(), Map.of()));
        store.append(session, 0, entries).toCompletableFuture().join();
        var committer = new SessionCausalCommitter(session, store, RunId.of("adopting"),
                clock.instant().plusSeconds(30), () -> false, clock, new SessionBoundaryInvoker(Runnable::run), original);
        return committer.loadPrior(ordinaryLimit, sourceLimit);
    }

    private static void updateWindow(SessionHandle handle, int window, String key) throws Exception {
        var original = get(handle.configuration()).configuration();
        accepted(get(handle.updateSession(new UpdateSessionRequest(original.revision(), OptionalLong.empty(),
                OptionalLong.empty(), OptionalLong.empty(), OptionalLong.of(window), Set.of()), CommandKey.of(key))));
    }

    private static TurnRef submit(SessionHandle handle, SubmitRequest request, String key) throws Exception {
        return ((CommandReceipt.TurnAccepted) accepted(get(handle.submit(request, CommandKey.of(key)))).result()).turnRef();
    }

    private static void completed(SessionHandle handle, TurnRef turn) throws Exception {
        var termination = terminated(handle, turn);
        assertEquals(TurnView.Termination.Reason.COMPLETED, termination.reason(),
                () -> "Unexpected Turn termination: " + termination.reason() + " " + termination.code());
    }

    private static TurnView.Termination terminated(SessionHandle handle, TurnRef turn) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            var observed = get(handle.turn(turn)).turn();
            if (observed.progress().state() == TurnView.Progress.State.TERMINAL) {
                return observed.progress().termination().orElseThrow();
            }
            Thread.sleep(1);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("The real Session Turn did not terminate");
    }

    private static ContextWorkResponse summaryReady(SessionHandle handle, CommandRef preparation) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            var value = get(handle.contextWork(preparation));
            if (value.execution() == ContextWorkResponse.Execution.SUCCEEDED) return value;
            if (value.execution() == ContextWorkResponse.Execution.FAILED) fail("Original Summary failed: " + value.failureCode());
            Thread.sleep(1);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("The original Summary did not finish");
    }

    private static <T> T get(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static CommandReceipt accepted(CommandReply<?> reply) {
        return assertInstanceOf(CommandReply.Accepted.class, reply).receipt();
    }

    private static ModelResponse response(String id, String text) {
        return new ModelResponse(AgentMessage.assistant(MessageId.of(id), text, List.of()), Optional.of(id),
                ModelResponseStatus.COMPLETE, "stop", ModelUsage.tokens(17, 3), Map.of());
    }
}
