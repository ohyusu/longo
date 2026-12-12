package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import java.util.LinkedHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.api.runtime.ControlResult;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AgentSessionContractTest {
    private static final AtomicInteger IDS = new AtomicInteger();

    @Test
    void receiptLookupIsReadOnlyPointInTimeAndRetainsOriginalAfterClose() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        try (HarnessAgent harness = simple((request, context) -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(answer("ok"));
        });
                AgentSession session = harness.openSession(1)) {
            SessionSnapshot empty = session.snapshot();
            assertThat(session.receipt("delayed")).isEmpty();
            assertThat(session.snapshot()).isEqualTo(empty);
            assertThat(calls).hasValue(0);
            // A missing lookup is a read, not a fence against a delayed submit.
            CommandReceipt accepted = session.submit("later", "delayed");
            assertThat(session.receipt("delayed")).containsSame(accepted);
            assertThat(await(session, accepted).status()).isEqualTo(TurnStatus.SUCCEEDED);
            assertThatThrownBy(() -> session.submit("over capacity", "new")).isInstanceOf(
                    SessionCapacityException.class);
            session.close();
            SessionSnapshot closed = session.snapshot();
            assertThat(session.receipt("delayed")).containsSame(accepted);
            assertThat(session.receipt("new")).isEmpty();
            assertThat(session.snapshot()).isEqualTo(closed);
            assertThat(calls).hasValue(1);
            assertThatThrownBy(() -> session.receipt(" ")).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void executesToolAndSecondConversationTurnThroughSharedRunner() throws Exception {
        AtomicInteger dispatches = new AtomicInteger();
        Tool tool = new Tool(ToolSpec
            .builder("lookup")
            .description("Look up an order")
            .inputSchema("{\"type\":\"object\"}")
            .build(), EffectKind.READ_ONLY, Duration.ofSeconds(2), (invocation, context) -> {
            dispatches.incrementAndGet();
            return CompletableFuture.completedFuture(ToolResult.success("paid"));
        });
        AgentModel model = model((request, context) -> {
            AgentMessage last = request.messages().get(request.messages().size() - 1);
            if (last.role() == MessageRole.USER) {
                return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(messageId(), "",
                        List.of(new ToolCall(ToolCallId.of("call_" + IDS.incrementAndGet()), "lookup", "{}")))));
            }
            long users = request
                .messages()
                .stream()
                .filter(message -> message.role() == MessageRole.USER)
                .count();
            return CompletableFuture.completedFuture(answer("paid; users=" + users));
        });
        Agent agent = Agent
            .builder()
            .id("orders")
            .instructions("Answer order queries")
            .model(model)
            .tool(tool)
            .build();
        try (HarnessAgent harness = HarnessAgent.of(agent, AgentHarness.builder().build());
                AgentSession session = harness.openSession()) {
            CommandReceipt first = session.submit("first", "key-1");
            CommandReceipt second = session.submit("second", "key-2");
            assertThat(await(session, first).text()).isEqualTo("paid; users=1");
            assertThat(await(session, second).text()).isEqualTo("paid; users=2");
            assertThat(dispatches).hasValue(2);
            assertThat(session.submit("first", "key-1")).isEqualTo(first);
            assertThat(session.outcome(second.targetTurn().orElseThrow().turnId()).orElseThrow().verification()).isEqualTo("NOT_REQUESTED");
            assertThat(session.snapshot().turns()).allMatch(turn -> turn.status() == TurnStatus.SUCCEEDED);
            var events = session.eventsAfter(0).events();
            assertThat(events).extracting(SessionEvent::sequence).containsExactlyElementsOf(
                    LongStream.rangeClosed(1, session.snapshot().watermark()).boxed().toList());
            // Binding and each authoritative input/intent/result/final commit advance the same
            // revision as lifecycle events; otherwise a cached running cut could hide new output.
            for (CommandReceipt turn : List.of(first, second)) {
                assertThat(events.stream().filter(event -> event.turnId().equals(turn.targetTurn().orElseThrow().turnId())))
                        .extracting(SessionEvent::type).containsExactly("turn.accepted", "turn.started", "turn.bound",
                                "turn.committed", "turn.committed", "turn.committed", "turn.committed", "turn.completed");
            }
        }
    }

    @Test
    void concurrentRetriesHaveOneReceiptAndDifferentPayloadConflicts() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        try (HarnessAgent harness = simple((request, context) -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(answer("ok"));
        });
                AgentSession session = harness.openSession()) {
            ExecutorService clients = Executors.newFixedThreadPool(8);
            try {
                List<CompletableFuture<CommandReceipt>> receipts = IntStream
                    .range(0, 32)
                    .mapToObj(ignored -> CompletableFuture.supplyAsync(() -> session.submit("same", "same-key"), clients))
                    .toList();
                CompletableFuture.allOf(receipts.toArray(CompletableFuture[]::new)).get(5, TimeUnit.SECONDS);
                CommandReceipt receipt = receipts.get(0).join();
                assertThat(receipts).allMatch(value -> value.join().equals(receipt));
                assertThat(await(session, receipt).status()).isEqualTo(TurnStatus.SUCCEEDED);
                assertThat(calls).hasValue(1);
                assertThatThrownBy(() -> session.submit("changed", "same-key")).isInstanceOf(
                        SessionCommandConflictException.class);
                assertThat(session.snapshot().turns()).hasSize(1);
            } finally {
                clients.shutdownNow();
            }
        }
    }

    @Test
    void observationCancellationAndSnapshotTailDoNotAffectExecution() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CompletableFuture<ModelResponse> response = new CompletableFuture<>();
        try (HarnessAgent harness = simple((request, context) -> {
            entered.countDown();
            return response;
        });
                AgentSession session = harness.openSession()) {
            CommandReceipt receipt = session.submit("input", "key");
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            CompletableFuture<TurnOutcome> detached = session.completion(receipt.targetTurn().orElseThrow().turnId()).toCompletableFuture();
            detached.cancel(true);
            SessionSnapshot before = session.snapshot();
            for (int index = 0; index < 20; index++) {
                assertThat(session.outcome(receipt.targetTurn().orElseThrow().turnId())).isEmpty();
                session.eventsAfter(before.watermark());
            }
            response.complete(answer("completed"));
            assertThat(await(session, receipt).status()).isEqualTo(TurnStatus.SUCCEEDED);
            SessionEventPage tail = session.eventsAfter(before.watermark());
            assertThat(tail.events()).extracting(SessionEvent::type).containsExactly("turn.committed", "turn.completed");
            assertThat(tail.events()).extracting(SessionEvent::status).containsExactly(TurnStatus.RUNNING, TurnStatus.SUCCEEDED);
            assertThat(tail.watermark()).isEqualTo(session.snapshot().watermark());
            assertThatThrownBy(() -> session.eventsAfter(-1)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> session.eventsAfter(tail.watermark() + 1)).isInstanceOf(
                    IllegalArgumentException.class);
            assertThatThrownBy(() -> session.outcome("unknown")).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void fatalProviderErrorIsPublishedAsUncaughtAfterSessionCleanup() throws Exception {
        var uncaught = new AtomicReference<Throwable>();
        var reported = new CountDownLatch(1);
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, failure) -> {
            uncaught.compareAndSet(null, failure);
            reported.countDown();
        });
        try (HarnessAgent harness = simple((request, context) -> {
            throw new AssertionError("fatal-provider");
        }); AgentSession session = harness.openSession()) {
            CommandReceipt receipt = session.submit("fatal", "fatal-key");
            TurnOutcome outcome = await(session, receipt);
            assertThat(outcome.status()).isEqualTo(TurnStatus.UNKNOWN);
            assertThat(reported.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(uncaught).hasValueSatisfying(value -> assertThat(value)
                    .isInstanceOf(AssertionError.class)
                    .hasMessage("fatal-provider"));
            assertThat(session.snapshot().turns()).allMatch(turn -> turn.status() == TurnStatus.UNKNOWN);
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous);
        }
    }

    @Test
    void bindingHookFailureCancelsTheAdmittedRunBeforeSessionCleanup() throws Exception {
        var queued = new java.util.concurrent.ArrayBlockingQueue<Runnable>(1);
        var hookEntered = new CountDownLatch(1);
        var bound = new AtomicReference<AgentRunHandle>();
        var calls = new AtomicInteger();
        Agent agent = Agent.builder().id("binding-hook-failure").instructions("Answer")
                .model(model((request, context) -> {
                    calls.incrementAndGet();
                    return CompletableFuture.completedFuture(answer("unexpected-model-call"));
                })).build();
        AgentSession.ControlHooks hooks = new AgentSession.ControlHooks() {
            @Override
            public void beforeHandleBinding(AgentRunHandle handle) {
                bound.set(handle);
                hookEntered.countDown();
                throw new IllegalStateException("binding-hook-failed");
            }
        };
        try (AgentSession session = new AgentSession(agent, AgentHarness.builder().build(),
                AgentRunnerOptions.builder().executor(queued::add).build(), 1, hooks)) {
            CommandReceipt receipt = session.submit("input", "binding-hook");
            assertThat(hookEntered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(await(session, receipt).status()).isEqualTo(TurnStatus.UNKNOWN);
            queued.remove().run();
            assertThat(bound).hasValueSatisfying(handle -> {
                try {
                    handle.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                    // Binding-hook failure is expected to make the admitted Run
                    // complete exceptionally after cancellation.
                }
                assertThat(handle.state().terminal()).isTrue();
            });
            assertThat(calls).hasValue(0);
        }
    }

    @Test
    void closeSettlesQueuedCommandsAndPreservesReceiptsAndBorrowedExecutor() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        ExecutorService borrowed = Executors.newSingleThreadExecutor();
        HarnessAgent harness = HarnessAgent.of(definition((request, context) -> {
                    calls.incrementAndGet();
                    entered.countDown();
                    return new CompletableFuture<>();
                }), AgentHarness.builder().build(), AgentRunnerOptions.builder().executor(borrowed).build());
        try {
            AgentSession session = harness.openSession();
            CommandReceipt first = session.submit("running", "one");
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            CommandReceipt queued = session.submit("queued", "two");
            harness.close();
            assertThat(await(session, queued).status()).isEqualTo(TurnStatus.CANCELLED);
            assertThat(await(session, first).status()).isEqualTo(TurnStatus.UNKNOWN);
            assertThat(session.outcome(first.targetTurn().orElseThrow().turnId()).orElseThrow().failureCode()).contains(
                    "model.cancelled-outcome-unknown");
            assertThat(session.submit("queued", "two")).isEqualTo(queued);
            assertThat(calls).hasValue(1);
            assertThat(session.snapshot().closed()).isTrue();
            assertThatThrownBy(() -> session.submit("new", "three")).isInstanceOf(IllegalStateException.class);
            assertThat(borrowed.isShutdown()).isFalse();
            assertThat(borrowed
                .submit(() -> "still available")
                .get(5, TimeUnit.SECONDS)).isEqualTo("still available");
        } finally {
            harness.close();
            borrowed.shutdownNow();
        }
    }

    @Test
    void staleCancelNeverCancelsSuccessorAndCapacityNeverEvictsReceipts() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch secondEntered = new CountDownLatch(1);
        try (HarnessAgent harness = simple((request, context) -> {
            if (calls.incrementAndGet() == 1) {
                return CompletableFuture.completedFuture(answer("first"));
            }
            secondEntered.countDown();
            return new CompletableFuture<>();
        });
                AgentSession session = harness.openSession(2)) {
            CommandReceipt first = session.submit("one", "one");
            assertThat(await(session, first).status()).isEqualTo(TurnStatus.SUCCEEDED);
            CommandReceipt second = session.submit("two", "two");
            assertThat(secondEntered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> session.cancel(first.targetTurn().orElseThrow().turnId(), "stale-cancel"))
                .isInstanceOf(SessionCommandRejectedException.class)
                .hasMessage("TARGET_TERMINAL");
            assertThat(session.outcome(second.targetTurn().orElseThrow().turnId())).isEmpty();
            assertThat(session.cancel(second.targetTurn().orElseThrow().turnId(), "cancel-second").kind()).isEqualTo(
                    CommandReceipt.Kind.CANCEL_TURN);
            assertThat(await(session, second).status()).isEqualTo(TurnStatus.UNKNOWN);
            assertThat(session.outcome(second.targetTurn().orElseThrow().turnId()).orElseThrow().failureCode()).contains(
                    "model.cancelled-outcome-unknown");
            assertThatThrownBy(() -> session.submit("third", "three")).isInstanceOf(SessionCapacityException.class);
            assertThat(session.submit("one", "one")).isEqualTo(first);
        }
    }

    @Test
    void blockingCompletionObserverCannotBlockSuccessorExecution() throws Exception {
        CompletableFuture<ModelResponse> firstResponse = new CompletableFuture<>();
        CountDownLatch observerEntered = new CountDownLatch(1);
        CountDownLatch releaseObserver = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        try (HarnessAgent harness = simple((request, context) -> calls.incrementAndGet() == 1
                ? firstResponse
                : CompletableFuture.completedFuture(answer("second")));
                AgentSession session = harness.openSession()) {
            CommandReceipt first = session.submit("one", "one");
            session.completion(first.targetTurn().orElseThrow().turnId()).thenRun(() -> {
                observerEntered.countDown();
                try {
                    releaseObserver.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
            CommandReceipt second = session.submit("two", "two");
            firstResponse.complete(answer("first"));
            assertThat(observerEntered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(await(session, second).status()).isEqualTo(TurnStatus.SUCCEEDED);
        } finally {
            releaseObserver.countDown();
        }
    }

    @Test
    void immediateSuccessorFromResultCallbackDoesNotRaceRunnerOwnershipCleanup() throws Exception {
        CompletableFuture<ModelResponse> response = new CompletableFuture<>();
        AtomicInteger calls = new AtomicInteger();
        Agent agent = definition((request, context) -> calls.incrementAndGet() == 1
                ? response
                : CompletableFuture.completedFuture(answer("second")));
        try (SessionAgentRunner runner = new SessionAgentRunner(SessionId.of("callback-race"),
                new InMemorySessionStore(), AgentRunnerOptions.defaults())) {
            var first = runner.start(agent, AgentRequest.text("first"));
            var second = first
                .result()
                .thenCompose(ignored -> runner
                    .start(agent, AgentRequest.text("second"))
                    .result());
            response.complete(answer("first"));
            assertThat(second.toCompletableFuture().get(5, TimeUnit.SECONDS).text()).isEqualTo("second");
        }
    }

    @Test
    void cancelSettlesOnlyNamedQueuedTurnWithoutStartingItsModelOrTool() throws Exception {
        CountDownLatch firstEntered = new CountDownLatch(1);
        CompletableFuture<ModelResponse> firstResponse = new CompletableFuture<>();
        var userInputs = new CopyOnWriteArrayList<String>();
        AtomicInteger toolCalls = new AtomicInteger();
        Tool tool = new Tool(ToolSpec
            .builder("lookup")
            .description("Look up an order")
            .inputSchema("{\"type\":\"object\"}")
            .build(), EffectKind.READ_ONLY, Duration.ofSeconds(2), (invocation, context) -> {
            toolCalls.incrementAndGet();
            return CompletableFuture.completedFuture(ToolResult.success("found"));
        });
        Agent agent = Agent
            .builder()
            .id("cancel-queued")
            .instructions("Answer accurately")
            .model(model((request, context) -> {
                AgentMessage last = request.messages().get(request.messages().size() - 1);
                if (last.role() == MessageRole.TOOL) {
                    return CompletableFuture.completedFuture(answer("third completed"));
                }
                userInputs.add(last.requireTextOnly());
                if (last.requireTextOnly().equals("first")) {
                    firstEntered.countDown();
                    return firstResponse;
                }
                return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(messageId(), "",
                        List.of(new ToolCall(ToolCallId.of("call_" + IDS.incrementAndGet()), "lookup", "{}")))));
            }))
            .tool(tool)
            .build();
        try (HarnessAgent harness = HarnessAgent.of(agent, AgentHarness.builder().build());
                AgentSession session = harness.openSession()) {
            CommandReceipt first = session.submit("first", "first-key");
            assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue();
            CommandReceipt queued = session.submit("cancel-me", "queued-key");
            CommandReceipt third = session.submit("third", "third-key");
            var cancellation = session.cancel(queued.targetTurn().orElseThrow().turnId(), "cancel-queued");
            assertThat(cancellation.kind()).isEqualTo(CommandReceipt.Kind.CANCEL_TURN);
            assertThat(disposition(session, "cancel-queued").status()).isEqualTo(ControlApplicationStatus.APPLIED);
            TurnOutcome cancelled = await(session, queued);
            assertThat(cancelled.status()).isEqualTo(TurnStatus.CANCELLED);
            assertThat(cancelled.failureCode()).contains("session.cancelled-before-start");
            assertThat(cancelled.termination()).isEmpty();
            assertThat(session.submit("cancel-me", "queued-key")).isEqualTo(queued);
            assertThat(session.snapshot().closed()).isFalse();
            long watermark = session.snapshot().watermark();
            assertThat(session.cancel(queued.targetTurn().orElseThrow().turnId(), "cancel-queued")).isSameAs(cancellation);
            assertThatThrownBy(() -> session.cancel("missing", "missing-control"))
                .isInstanceOf(SessionCommandRejectedException.class)
                .hasMessage("TARGET_NOT_FOUND");
            assertThat(session.snapshot().watermark()).isEqualTo(watermark);
            assertThat(session.outcome(first.targetTurn().orElseThrow().turnId())).isEmpty();
            firstResponse.complete(answer("first completed"));
            assertThat(await(session, first).status()).isEqualTo(TurnStatus.SUCCEEDED);
            assertThat(await(session, third).text()).isEqualTo("third completed");
            assertThat(userInputs).containsExactly("first", "third");
            assertThat(toolCalls).hasValue(1);
            assertThat(session
                .eventsAfter(0)
                .events()
                .stream()
                .filter(event -> event.turnId().equals(queued.targetTurn().orElseThrow().turnId()) && event.type().startsWith("turn.")))
                .extracting(SessionEvent::type)
                .containsExactly("turn.accepted", "turn.completed");
        }
    }

    @Test
    void activeCancelUsesInterruptionAndCannotPromiseKnownOutcomeOrCancelSuccessor() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        try (HarnessAgent harness = simple((request, context) -> {
            if (calls.incrementAndGet() == 1) {
                entered.countDown();
                return new CompletableFuture<>();
            }
            return CompletableFuture.completedFuture(answer("successor"));
        });
                AgentSession session = harness.openSession()) {
            CommandReceipt first = session.submit("running", "first");
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            CommandReceipt second = session.submit("successor", "second");
            CommandReceipt cancellation = session.cancel(first.targetTurn().orElseThrow().turnId(), "cancel-first");
            assertThat(cancellation.kind()).isEqualTo(CommandReceipt.Kind.CANCEL_TURN);
            assertThat(await(session, first).status()).isEqualTo(TurnStatus.UNKNOWN);
            assertThat(session.outcome(first.targetTurn().orElseThrow().turnId()).orElseThrow().failureCode()).contains(
                    "model.cancelled-outcome-unknown");
            assertThat(session.cancel(first.targetTurn().orElseThrow().turnId(), "cancel-first")).isSameAs(cancellation);
            assertThat(disposition(session, "cancel-first").status()).isEqualTo(ControlApplicationStatus.APPLIED);
            assertThatThrownBy(() -> session.cancel(first.targetTurn().orElseThrow().turnId(), "new-cancel"))
                .isInstanceOf(SessionCommandRejectedException.class)
                .hasMessage("TARGET_TERMINAL");
            assertThat(await(session, second).text()).isEqualTo("successor");
        }
    }

    @Test
    void queuedCancellationAndExecutionStartHaveOneLinearizedWinner() throws Exception {
        ExecutorService racers = Executors.newFixedThreadPool(2);
        try {
            for (int iteration = 0; iteration < 32; iteration++) {
                CountDownLatch firstEntered = new CountDownLatch(1);
                CountDownLatch race = new CountDownLatch(1);
                CompletableFuture<ModelResponse> firstResponse = new CompletableFuture<>();
                AtomicInteger secondCalls = new AtomicInteger();
                try (HarnessAgent harness = simple((request, context) -> {
                    AgentMessage last = request.messages().get(request.messages().size() - 1);
                    if (last.requireTextOnly().equals("first")) {
                        firstEntered.countDown();
                        return firstResponse;
                    }
                    secondCalls.incrementAndGet();
                    return new CompletableFuture<>();
                });
                        AgentSession session = harness.openSession()) {
                    CommandReceipt first = session.submit("first", "one");
                    assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue();
                    CommandReceipt second = session.submit("second", "two");
                    var release = racers.submit(() -> {
                        race.await();
                        firstResponse.complete(answer("first"));
                        return null;
                    });
                    var cancel = racers.submit(() -> {
                        race.await();
                        return session.cancel(second.targetTurn().orElseThrow().turnId(), "cancel-second");
                    });
                    race.countDown();
                    release.get(5, TimeUnit.SECONDS);
                    assertThat(cancel.get(5, TimeUnit.SECONDS).kind()).isEqualTo(CommandReceipt.Kind.CANCEL_TURN);
                    TurnOutcome outcome = await(session, second);
                    assertThat(await(session, first).status()).isEqualTo(TurnStatus.SUCCEEDED);
                    var committedInputs = session.journal.page(SessionCursor.start(session.id()), SessionStore.MAX_PAGE_ENTRIES)
                        .toCompletableFuture().get(5, TimeUnit.SECONDS).entries().stream()
                        .map(SessionEntry::message)
                        .filter(message -> message.role() == MessageRole.USER)
                        .map(AgentMessage::requireTextOnly)
                        .toList();
                    var events = session
                        .eventsAfter(0)
                        .events()
                        .stream()
                        .filter(event -> event.turnId().equals(second.targetTurn().orElseThrow().turnId()) && event.type().startsWith("turn."))
                        .toList();
                    if (outcome.failureCode().filter("session.cancelled-before-start"::equals).isPresent()) {
                        assertThat(committedInputs).containsExactly("first");
                        assertThat(secondCalls).hasValue(0);
                        assertThat(outcome.status()).isEqualTo(TurnStatus.CANCELLED);
                        assertThat(events).extracting(SessionEvent::type).containsExactly("turn.accepted",
                                "turn.completed");
                    } else {
                        assertThat(secondCalls.get()).isBetween(0, 1);
                        assertThat(outcome.status()).isIn(TurnStatus.CANCELLED, TurnStatus.UNKNOWN);
                        // Cancellation may arrive on either side of the input append, even before model dispatch.
                        if (committedInputs.equals(List.of("first"))) {
                            assertThat(secondCalls).hasValue(0);
                            assertThat(events).extracting(SessionEvent::type).containsExactly("turn.accepted",
                                    "turn.started", "turn.bound", "turn.completed");
                        } else {
                            assertThat(committedInputs).containsExactly("first", "second");
                            assertThat(events).extracting(SessionEvent::type).containsExactly("turn.accepted",
                                    "turn.started", "turn.bound", "turn.committed", "turn.completed");
                        }
                    }
                    assertThat(session.submit("second", "two")).isEqualTo(second);
                }
            }
        } finally {
            racers.shutdownNow();
        }
    }

    @Test
    void commandKeysAreExactAndAllKindsShareOneFingerprintNamespace() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        Agent agent = definition((request, context) -> {
            entered.countDown();
            return new CompletableFuture<>();
        });
        try (AgentSession session =
                new AgentSession(agent, AgentHarness.builder().build(), AgentRunnerOptions.defaults(), 4)) {
            for (String invalid : List.of("", " foo", "foo ", "é", "a/b", "a%b", "a:b", "a\nb", "x".repeat(257))) {
                assertThatThrownBy(() -> session.submit("input", invalid)).isInstanceOf(IllegalArgumentException.class);
                assertThatThrownBy(() -> session.receipt(invalid)).isInstanceOf(IllegalArgumentException.class);
            }
            CommandReceipt first = session.submit(" exact ", "Foo");
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            CommandReceipt queued = session.submit(" exact ", "foo");
            assertThat(first.kind()).isEqualTo(CommandReceipt.Kind.SUBMIT);
            assertThat(first.intentFingerprint().version()).isEqualTo("cfa.command-intent/1");
            assertThat(first.commandRef().commandId()).isNotEqualTo(queued.commandRef().commandId());
            assertThat(first.intentFingerprint().digest()).isEqualTo(queued.intentFingerprint().digest());
            assertThatThrownBy(() -> session.submit("exact", "Foo")).isInstanceOf(SessionCommandConflictException.class);
            assertThatThrownBy(() -> session.cancel(queued.targetTurn().orElseThrow().turnId(), "Foo")).isInstanceOf(
                    SessionCommandConflictException.class);
            CommandReceipt cancelled = session.cancel(queued.targetTurn().orElseThrow().turnId(), "control._~-1");
            assertThat(cancelled.targetTurn().orElseThrow().turnId()).isEqualTo(queued.targetTurn().orElseThrow().turnId());
            assertThat(cancelled.kind()).isEqualTo(CommandReceipt.Kind.CANCEL_TURN);
            assertThatThrownBy(() -> session.cancel(first.targetTurn().orElseThrow().turnId(), "control._~-1"))
                .isInstanceOf(SessionCommandConflictException.class);
            assertThatThrownBy(() -> session.submit("input", "control._~-1")).isInstanceOf(
                    SessionCommandConflictException.class);
            assertThat(session.snapshot().turns()).hasSize(2);
            assertThat(session.command("Foo").orElseThrow().controlDisposition()).isEmpty();
        }
    }

    @Test
    void pendingHandleHasStableReceiptAndConcurrentRetriesApplyOnlyOnce() throws Exception {
        CountDownLatch binding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger applications = new AtomicInteger();
        ExecutorService retries = Executors.newFixedThreadPool(4);
        AgentSession.ControlHooks hooks = new AgentSession.ControlHooks() {
            @Override
            public void beforeHandleBinding(AgentRunHandle handle) {
                binding.countDown();
                awaitLatch(release);
            }

            @Override
            public CompletionStage<ControlResult> apply(AgentRunHandle handle, String reason) {
                applications.incrementAndGet();
                return handle.cancel(reason);
            }
        };
        try (AgentSession session = new AgentSession(definition((request, context) -> new CompletableFuture<>()),
                AgentHarness.builder().build(), AgentRunnerOptions.defaults(), 1, hooks)) {
            CommandReceipt turn = session.submit("pending", "work");
            assertThat(binding.await(5, TimeUnit.SECONDS)).isTrue();
            var attempts = IntStream
                .range(0, 16)
                .mapToObj(i -> CompletableFuture.supplyAsync(() -> session.cancel(turn.targetTurn().orElseThrow().turnId(), "cancel"), retries))
                .toList();
            CompletableFuture.allOf(attempts.toArray(CompletableFuture[]::new)).get(5, TimeUnit.SECONDS);
            CommandReceipt receipt = attempts.get(0).join();
            assertThat(attempts).allMatch(value -> value.join() == receipt);
            assertThat(session.receipt("cancel")).containsSame(receipt);
            assertThat(disposition(session, "cancel").status()).isEqualTo(ControlApplicationStatus.PENDING);
            assertThat(applications).hasValue(0);
            release.countDown();
            assertThat(await(session, turn).status()).isIn(TurnStatus.CANCELLED, TurnStatus.UNKNOWN);
            assertThat(disposition(session, "cancel").status()).isEqualTo(ControlApplicationStatus.APPLIED);
            assertThat(applications).hasValue(1);
            session.close();
            assertThat(session.views.snapshot().lifecycle())
                .isEqualTo(io.github.ohyusu.longo.api.session.SessionSnapshot.Lifecycle.SEALED);
            assertThat(session.submit("pending", "work")).isSameAs(turn);
            assertThatThrownBy(() -> session.submit("new", "new-work"))
                .isInstanceOf(SessionCommandRejectedException.class)
                .hasMessage("SESSION_SEALED");
            assertThat(session.cancel(turn.targetTurn().orElseThrow().turnId(), "cancel")).isSameAs(receipt);
            assertThatThrownBy(() -> session.cancel(turn.targetTurn().orElseThrow().turnId(), "new-after-close"))
                .isInstanceOf(SessionCommandRejectedException.class)
                .hasMessage("SESSION_SEALED");
            assertThat(applications).hasValue(1);
        } finally {
            release.countDown();
            retries.shutdownNow();
        }
    }

    @Test
    void lateAcknowledgementRefinesUnknownWithoutRewritingReceiptOrSuccessor() throws Exception {
        CountDownLatch firstEntered = new CountDownLatch(1);
        CompletableFuture<ControlResult> ack = new CompletableFuture<>();
        AtomicInteger applications = new AtomicInteger();
        AtomicInteger modelCalls = new AtomicInteger();
        AgentSession.ControlHooks hooks = new AgentSession.ControlHooks() {
            @Override
            public CompletionStage<ControlResult> apply(AgentRunHandle handle, String reason) {
                applications.incrementAndGet();
                handle.cancel(reason);
                return ack;
            }
        };
        try (AgentSession session = new AgentSession(definition((request, context) -> {
                    if (modelCalls.incrementAndGet() == 1) {
                        firstEntered.countDown();
                        return new CompletableFuture<>();
                    }
                    return CompletableFuture.completedFuture(answer("successor"));
                }), AgentHarness.builder().build(), AgentRunnerOptions.defaults(), 2, hooks)) {
            CommandReceipt first = session.submit("one", "one");
            assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue();
            CommandReceipt second = session.submit("two", "two");
            CommandReceipt cancellation = session.cancel(first.targetTurn().orElseThrow().turnId(), "cancel");
            TurnOutcome outcome = await(session, first);
            assertThat(outcome.status()).isEqualTo(TurnStatus.UNKNOWN);
            assertThat(await(session, second).text()).isEqualTo("successor");
            assertThat(disposition(session, "cancel").status()).isEqualTo(ControlApplicationStatus.UNKNOWN);
            assertThat(session.cancel(first.targetTurn().orElseThrow().turnId(), "cancel")).isSameAs(cancellation);
            SessionSnapshot cut = session.snapshot();
            ack.complete(ControlResult.accepted("applied before response loss"));
            assertThat(disposition(session, "cancel").status()).isEqualTo(ControlApplicationStatus.APPLIED);
            assertThat(session.outcome(first.targetTurn().orElseThrow().turnId())).containsSame(outcome);
            assertThat(session.receipt("cancel")).containsSame(cancellation);
            assertThat(applications).hasValue(1);
            var reconstructed = new LinkedHashMap<String, CommandSnapshot>();
            cut
                .commands()
                .forEach(value -> reconstructed.put(value.receipt().commandRef().commandId(), value));
            session
                .eventsAfter(cut.watermark())
                .events()
                .forEach(event -> event
                    .command()
                    .ifPresent(value -> reconstructed.put(value.receipt().commandRef().commandId(), value)));
            assertThat(List.copyOf(reconstructed.values())).isEqualTo(session.snapshot().commands());
            var fullReplay = new LinkedHashMap<String, CommandSnapshot>();
            session
                .eventsAfter(0)
                .events()
                .forEach(event -> event
                    .command()
                    .ifPresent(value -> fullReplay.put(value.receipt().commandRef().commandId(), value)));
            assertThat(List.copyOf(fullReplay.values())).isEqualTo(session.snapshot().commands());
            assertThat(session
                .eventsAfter(0)
                .events()
                .stream()
                .filter(event -> event.type().equals("command.disposition"))
                .map(event -> event.command().orElseThrow().controlDisposition().orElseThrow().status()))
                .containsExactly(ControlApplicationStatus.UNKNOWN, ControlApplicationStatus.APPLIED);
            long watermark = session.snapshot().watermark();
            assertThat(ack.complete(ControlResult.rejected("late conflicting response"))).isFalse();
            assertThat(session.snapshot().watermark()).isEqualTo(watermark);
            assertThat(modelCalls).hasValue(2);
        }
    }

    @Test
    void applicationExceptionIsUnknownAndNeverBecomesARejectionOrRetry() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        AtomicInteger applications = new AtomicInteger();
        AgentSession.ControlHooks hooks = new AgentSession.ControlHooks() {
            @Override
            public CompletionStage<ControlResult> apply(AgentRunHandle handle, String reason) {
                applications.incrementAndGet();
                handle.cancel(reason);
                return CompletableFuture.failedFuture(new IllegalStateException("private transport details"));
            }
        };
        try (AgentSession session = new AgentSession(definition((request, context) -> {
                    entered.countDown();
                    return new CompletableFuture<>();
                }), AgentHarness.builder().build(), AgentRunnerOptions.defaults(), 1, hooks)) {
            CommandReceipt turn = session.submit("one", "work");
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            CommandReceipt receipt = session.cancel(turn.targetTurn().orElseThrow().turnId(), "cancel");
            assertThat(await(session, turn).status()).isEqualTo(TurnStatus.UNKNOWN);
            assertThat(disposition(session, "cancel").status()).isEqualTo(ControlApplicationStatus.UNKNOWN);
            assertThat(disposition(session, "cancel").code()).doesNotContain("private");
            assertThat(session.cancel(turn.targetTurn().orElseThrow().turnId(), "cancel")).isSameAs(receipt);
            assertThat(applications).hasValue(1);
        }
    }

    @Test
    void failureBeforeHandleBindingRetainsAdmissionButProvesControlWasNotApplied() throws Exception {
        CountDownLatch binding = new CountDownLatch(1);
        CountDownLatch fail = new CountDownLatch(1);
        AtomicInteger applications = new AtomicInteger();
        AgentSession.ControlHooks hooks = new AgentSession.ControlHooks() {
            @Override
            public void beforeHandleBinding(AgentRunHandle handle) {
                binding.countDown();
                awaitLatch(fail);
                throw new IllegalStateException("binding failed");
            }

            @Override
            public CompletionStage<ControlResult> apply(AgentRunHandle handle, String reason) {
                applications.incrementAndGet();
                return handle.cancel(reason);
            }
        };
        try (AgentSession session = new AgentSession(definition((request, context) -> new CompletableFuture<>()),
                AgentHarness.builder().build(), AgentRunnerOptions.defaults(), 1, hooks)) {
            CommandReceipt turn = session.submit("one", "work");
            assertThat(binding.await(5, TimeUnit.SECONDS)).isTrue();
            CommandReceipt receipt = session.cancel(turn.targetTurn().orElseThrow().turnId(), "cancel");
            fail.countDown();
            assertThat(await(session, turn).status()).isEqualTo(TurnStatus.UNKNOWN);
            assertThat(session.receipt("cancel")).containsSame(receipt);
            assertThat(disposition(session, "cancel").status()).isEqualTo(ControlApplicationStatus.NOT_APPLIED);
            assertThat(disposition(session, "cancel").code()).isEqualTo("TARGET_TERMINATED_BEFORE_APPLICATION");
            assertThat(applications).hasValue(0);
        } finally {
            fail.countDown();
        }
    }

    @Test
    void extraControlCapacityCannotConsumeTurnsOrTheirReservedFirstCancellation() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        AtomicInteger applications = new AtomicInteger();
        AgentSession.ControlHooks hooks = new AgentSession.ControlHooks() {
            @Override
            public CompletionStage<ControlResult> apply(AgentRunHandle handle, String reason) {
                applications.incrementAndGet();
                return new CompletableFuture<>();
            }
        };
        try (AgentSession session = new AgentSession(definition((request, context) -> {
                    entered.countDown();
                    return new CompletableFuture<>();
                }), AgentHarness.builder().build(), AgentRunnerOptions.defaults(), 2, hooks)) {
            CommandReceipt first = session.submit("running", "work-one");
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            CommandReceipt original = session.cancel(first.targetTurn().orElseThrow().turnId(), "first-control");
            session.cancel(first.targetTurn().orElseThrow().turnId(), "extra-one");
            session.cancel(first.targetTurn().orElseThrow().turnId(), "extra-two");
            assertThatThrownBy(() -> session.cancel(first.targetTurn().orElseThrow().turnId(), "extra-three"))
                .isInstanceOf(SessionCommandRejectedException.class)
                .hasMessage("CONTROL_CAPACITY");
            assertThat(session.receipt("extra-three")).isEmpty();
            CommandReceipt second = session.submit("queued", "work-two");
            session.cancel(second.targetTurn().orElseThrow().turnId(), "reserved-control");
            assertThat(await(session, second).status()).isEqualTo(TurnStatus.CANCELLED);
            assertThat(disposition(session, "reserved-control").status()).isEqualTo(ControlApplicationStatus.APPLIED);
            assertThat(session.snapshot().turns()).hasSize(2);
            assertThat(session.snapshot().commands()).hasSize(6);
            session.close();
            assertThat(session.cancel(first.targetTurn().orElseThrow().turnId(), "first-control")).isSameAs(original);
            assertThat(await(session, first).status()).isEqualTo(TurnStatus.UNKNOWN);
            assertThat(applications).hasValue(3);
        }
    }

    @Test
    void executorRefusalPreservesAdmissionAndASeparateNewIntentCanApply() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        AtomicInteger applications = new AtomicInteger();
        AgentSession.ControlHooks hooks = new AgentSession.ControlHooks() {
            @Override
            public CompletionStage<ControlResult> apply(AgentRunHandle handle, String reason) {
                return applications.incrementAndGet() == 1
                        ? CompletableFuture.completedFuture(ControlResult.rejected("not applied"))
                        : handle.cancel(reason);
            }
        };
        try (AgentSession session = new AgentSession(definition((request, context) -> {
                    entered.countDown();
                    return new CompletableFuture<>();
                }), AgentHarness.builder().build(), AgentRunnerOptions.defaults(), 1, hooks)) {
            CommandReceipt turn = session.submit("running", "work");
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            CommandReceipt first = session.cancel(turn.targetTurn().orElseThrow().turnId(), "refused-application");
            // Wait for the executor's explicit acknowledgement, without coupling it
            // to the stable admission return or assuming the handle was bound first.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (disposition(session, "refused-application").status() == ControlApplicationStatus.PENDING
                    && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertThat(disposition(session, "refused-application").status()).isEqualTo(
                    ControlApplicationStatus.NOT_APPLIED);
            assertThat(session.cancel(turn.targetTurn().orElseThrow().turnId(), "refused-application")).isSameAs(first);
            assertThat(session.outcome(turn.targetTurn().orElseThrow().turnId())).isEmpty();
            CommandReceipt second = session.cancel(turn.targetTurn().orElseThrow().turnId(), "new-intent");
            assertThat(second.commandRef().commandId()).isNotEqualTo(first.commandRef().commandId());
            assertThat(await(session, turn).status()).isEqualTo(TurnStatus.UNKNOWN);
            assertThat(disposition(session, "new-intent").status()).isEqualTo(ControlApplicationStatus.APPLIED);
            assertThat(disposition(session, "refused-application").status()).isEqualTo(
                    ControlApplicationStatus.NOT_APPLIED);
            assertThat(applications).hasValue(2);
        }
    }

    @Test
    void ownerCloseBeforeBindingDoesNotEraseAnAcceptedControlOrBorrowedExecutor() throws Exception {
        CountDownLatch binding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var handleRef = new AtomicReference<AgentRunHandle>();
        ExecutorService borrowed = Executors.newCachedThreadPool();
        AgentSession.ControlHooks hooks = new AgentSession.ControlHooks() {
            @Override
            public void beforeHandleBinding(AgentRunHandle handle) {
                handleRef.set(handle);
                binding.countDown();
                awaitLatch(release);
            }
        };
        try (AgentSession session = new AgentSession(definition((request, context) -> new CompletableFuture<>()),
                AgentHarness.builder().build(), AgentRunnerOptions.builder().executor(borrowed).build(), 1, hooks)) {
            CommandReceipt turn = session.submit("running", "work");
            assertThat(binding.await(5, TimeUnit.SECONDS)).isTrue();
            CommandReceipt cancellation = session.cancel(turn.targetTurn().orElseThrow().turnId(), "cancel");
            assertThat(disposition(session, "cancel").status()).isEqualTo(ControlApplicationStatus.PENDING);
            session.close();
            handleRef.get().result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            release.countDown();
            assertThat(await(session, turn).status()).isIn(TurnStatus.CANCELLED, TurnStatus.UNKNOWN);
            assertThat(session.cancel(turn.targetTurn().orElseThrow().turnId(), "cancel")).isSameAs(cancellation);
            assertThat(disposition(session, "cancel").status()).isEqualTo(ControlApplicationStatus.NOT_APPLIED);
            assertThat(disposition(session, "cancel").code()).isEqualTo("EXECUTOR_REJECTED_APPLICATION");
            assertThat(borrowed
                .submit(() -> "still borrowed")
                .get(5, TimeUnit.SECONDS)).isEqualTo("still borrowed");
        } finally {
            release.countDown();
            borrowed.shutdownNow();
        }
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting for controlled boundary");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static ControlDisposition disposition(AgentSession session, String key) {
        return session.command(key).orElseThrow().controlDisposition().orElseThrow();
    }

    private static TurnOutcome await(AgentSession session, CommandReceipt receipt) throws Exception {
        return session.completion(receipt.targetTurn().orElseThrow().turnId()).toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private static HarnessAgent simple(
            BiFunction<ModelRequest, ModelCallContext, CompletionStage<ModelResponse>> behavior) {
        return HarnessAgent.of(definition(behavior), AgentHarness.builder().build());
    }

    private static Agent definition(BiFunction<ModelRequest, ModelCallContext, CompletionStage<ModelResponse>> behavior) {
        return Agent
            .builder()
            .id("session-contract")
            .instructions("Answer accurately")
            .model(model(behavior))
            .build();
    }

    private static AgentModel model(BiFunction<ModelRequest, ModelCallContext, CompletionStage<ModelResponse>> behavior) {
        return new AgentModel() {
            @Override
            public String id() {
                return "test-session-model";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.toolCallingModel();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                return behavior.apply(request, context);
            }
        };
    }

    private static ModelResponse answer(String text) {
        return ModelResponse.completed(AgentMessage.assistant(messageId(), text, List.of()));
    }

    private static MessageId messageId() {
        return MessageId.of("answer_" + IDS.incrementAndGet());
    }
}
