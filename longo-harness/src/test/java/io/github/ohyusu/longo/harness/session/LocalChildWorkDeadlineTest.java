package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.content.MessageContent;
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
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.wire.ChildWorkCodec;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises the original full-delivery cutoff through real Session reads and child_collect. */
class LocalChildWorkDeadlineTest {
    private static final AtomicInteger IDS = new AtomicInteger();

    @Test
    void completeDeliveryAcceptedOneMicrosecondBeforeDeadlineCanBeCollectedRepeatedlyAfterIt() throws Exception {
        try (var fixture = new Fixture(-1)) {
            TurnRef parent = fixture.start();
            var work = fixture.admit(parent);
            var original = fixture.delivery(work.commandRef());
            fixture.assertFullDeliveryBoundary();

            // Reading after D does not turn an originally eligible delivery into a late one.
            fixture.clock.set(fixture.deadline.plusSeconds(1));
            assertEquals(original, fixture.read(work.commandRef()).delivery().orElseThrow());
            assertEquals(original, fixture.read(work.commandRef()).delivery().orElseThrow());
            fixture.firstProvider.response().complete(collect(work.commandRef()));
            var secondProvider = fixture.nextProvider();
            var firstCollection = lastCollection(secondProvider.request());
            assertEquals(ToolResult.Outcome.SUCCEEDED, firstCollection.toolResult().orElseThrow().outcome());
            var firstAdoption = fixture.read(work.commandRef()).adoption().orElseThrow();

            // Re-reading and collecting never replace the original delivery or its eligibility.
            fixture.clock.set(fixture.deadline.minusSeconds(1));
            assertEquals(original, fixture.read(work.commandRef()).delivery().orElseThrow());
            fixture.clock.set(fixture.deadline.plusSeconds(2));
            secondProvider.response().complete(collect(work.commandRef()));
            var thirdProvider = fixture.nextProvider();
            var secondCollection = lastCollection(thirdProvider.request());
            assertEquals(ToolResult.Outcome.SUCCEEDED, secondCollection.toolResult().orElseThrow().outcome());
            assertNotEquals(firstCollection.id(), secondCollection.id());
            assertEquals(firstCollection.toolResultPayload(), secondCollection.toolResultPayload());
            assertEquals(firstAdoption, fixture.read(work.commandRef()).adoption().orElseThrow());
            assertEquals(original, fixture.read(work.commandRef()).delivery().orElseThrow());
            thirdProvider.response().complete(answer());

            assertEquals(TurnStatus.SUCCEEDED, await(fixture.parent.completion(parent.turnId())).status());
            assertEquals(2, fixture.collectionMessages().size());
        }
    }

    @Test
    void firstCompleteDeliveryExactlyAtDeadlineCannotBeAdopted() throws Exception {
        assertLateDeliveryCannotBeAdopted(0, false);
    }

    @Test
    void firstCompleteDeliveryOneMicrosecondAfterDeadlineCannotBeAdopted() throws Exception {
        assertLateDeliveryCannotBeAdopted(1, false);
    }

    @Test
    void lateDeliveryDoesNotBecomeEligibleWhenClockMovesBackBeforeDeadline() throws Exception {
        assertLateDeliveryCannotBeAdopted(1, true);
    }

    private void assertLateDeliveryCannotBeAdopted(long acceptedMicrosFromDeadline,
            boolean regressBeforeCollect) throws Exception {
        try (var fixture = new Fixture(acceptedMicrosFromDeadline)) {
            TurnRef parent = fixture.start();
            var work = fixture.admit(parent);
            var original = fixture.delivery(work.commandRef());
            fixture.assertFullDeliveryBoundary();
            assertFalse(fixture.fullDeliveryReadAt.get().isBefore(fixture.deadline));
            assertEquals(original, fixture.read(work.commandRef()).delivery().orElseThrow());
            assertEquals(original, fixture.read(work.commandRef()).delivery().orElseThrow());

            // The regression occurs after the parent accepted the complete original delivery.
            if (regressBeforeCollect) fixture.clock.set(fixture.deadline.minusSeconds(1));
            assertEquals(original, fixture.read(work.commandRef()).delivery().orElseThrow());
            fixture.firstProvider.response().complete(collect(work.commandRef()));
            until(() -> !fixture.collectionMessages().isEmpty());

            var result = fixture.collectionMessages().get(0).toolResult().orElseThrow();
            assertEquals(ToolResult.Outcome.KNOWN_FAILURE, result.outcome(),
                    "A terminal child Turn observed before D is insufficient when full delivery arrives at/after D");
            assertEquals(ToolResult.Disposition.STOP, result.disposition());
            assertEquals("CHILD_SOURCE_UNAVAILABLE", result.errorCode());
            assertTrue(fixture.read(work.commandRef()).adoption().isEmpty());
            assertEquals(original, fixture.read(work.commandRef()).delivery().orElseThrow(),
                    "Late evidence remains available for explicit settlement");
            until(() -> fixture.parent.outcome(parent.turnId()).isPresent());
            assertFalse(fixture.parent.completion(parent.turnId()).toCompletableFuture().isDone(),
                    "Required work remains behind the explicit settlement barrier");

            fixture.settle(parent, work.commandRef());
            assertEquals(TurnStatus.FAILED, await(fixture.parent.completion(parent.turnId())).status());
            var settled = fixture.read(work.commandRef());
            assertTrue(settled.adoption().isEmpty());
            assertEquals(ChildSettlementRequest.Disposition.NOT_ADOPTED,
                    settled.settlement().orElseThrow().disposition());
            assertEquals(original, settled.delivery().orElseThrow());
        }
    }

    private static final class Fixture implements AutoCloseable {
        final Instant initial = Instant.now().truncatedTo(ChronoUnit.MICROS);
        final Instant deadline = initial.plusSeconds(60);
        final MutableClock clock = new MutableClock(initial);
        final Instant acceptedAt;
        final AtomicReference<Instant> terminalReadAt = new AtomicReference<>();
        final AtomicReference<Instant> fullDeliveryReadAt = new AtomicReference<>();
        final AtomicInteger contentReads = new AtomicInteger();
        final AtomicBoolean shiftedAtFinalEffectPage = new AtomicBoolean();
        final BlockingQueue<ProviderCall> providerCalls = new LinkedBlockingQueue<>();
        final Queue<CompletableFuture<ModelResponse>> pendingResponses = new ConcurrentLinkedQueue<>();
        final HarnessAgent child;
        final ChildSessionTarget target;
        final ChildSessionRuntime runtime;
        final AgentSession parent;
        ProviderCall firstProvider;

        Fixture(long acceptedMicrosFromDeadline) throws Exception {
            acceptedAt = deadline.plus(acceptedMicrosFromDeadline, ChronoUnit.MICROS);
            child = HarnessAgent.builder(Agent.builder().id("deadline-child").instructions("child")
                    .model(model((request, context) -> CompletableFuture.completedFuture(answer()))).build(), AgentHarness.builder().build())
                .maxSessionUpdates(2)
                .maxSessionPauseCauses(4)
                .build();
            SessionAccess real = child.sessionAccess();
            SessionAccess source = new SessionAccess() {
                @Override public CompletionStage<ParentScopeView> creationScope() {
                    return real.creationScope();
                }
                @Override public CompletionStage<CommandReply<CommandReceipt.SessionCreated>> createSession(
                        ParentScopeRef scope, CreateSessionRequest request, CommandKey key) {
                    return real.createSession(scope, request, key);
                }
                @Override public CompletionStage<CommandLookup> creationCommand(CommandLookupRef lookup) {
                    return real.creationCommand(lookup);
                }
                @Override public SessionHandle session(SessionRef ref) {
                    SessionHandle delegate = real.session(ref);
                    return (SessionHandle) Proxy.newProxyInstance(SessionHandle.class.getClassLoader(),
                            new Class<?>[]{SessionHandle.class}, (proxy, method, arguments) -> {
                        Object response;
                        try { response = method.invoke(delegate, arguments); }
                        catch (InvocationTargetException failure) { throw failure.getCause(); }
                        if (method.getName().equals("turn")) {
                            @SuppressWarnings("unchecked")
                            var original = (CompletionStage<TurnResponse>) response;
                            return original.thenApply(value -> {
                                if (value.turn().progress().state() == TurnView.Progress.State.TERMINAL)
                                    terminalReadAt.compareAndSet(null, clock.instant());
                                return value;
                            });
                        }
                        if (method.getName().equals("content")) contentReads.incrementAndGet();
                        if (!method.getName().equals("effects")) return response;
                        @SuppressWarnings("unchecked")
                        var original = (CompletionStage<EffectPage>) response;
                        return original.thenApply(value -> {
                            if (value.nextPageRef().isEmpty() && shiftedAtFinalEffectPage.compareAndSet(false, true)) {
                                // The terminal Turn and all output material were read at the earlier time.
                                // Advance only the parent's clock at the last public collection response.
                                clock.set(acceptedAt);
                                fullDeliveryReadAt.set(clock.instant());
                            }
                            return value;
                        });
                    });
                }
            };
            target = ChildSessionTarget.of("deadline-child", source,
                    ParentScopeRef.of(await(source.creationScope()).scope()),
                    CreateSessionRequest.defaults(), RunLimits.defaults());
            runtime = new ChildSessionRuntime(new ChildSessionOptions(List.of(target), 2, 4));
            parent = new AgentSession(Agent.builder().id("deadline-parent").instructions("parent")
                    .model(model((request, context) -> {
                        var response = new CompletableFuture<ModelResponse>();
                        pendingResponses.add(response);
                        providerCalls.add(new ProviderCall(request, response));
                        return response;
                    })).build(), AgentHarness.builder().build(),
                    AgentRunnerOptions.builder().clock(clock).build(), 4);
            String incarnation = "deadline-incarnation-" + IDS.incrementAndGet();
            parent.bindPublic(incarnation, "deadline-parent", parent.actor,
                    LocalProfiles.create(incarnation, 4, 4, 262144, 2, 2, 2, 4));
            parent.childWork = new LocalChildWork(parent, runtime);
        }

        TurnRef start() throws Exception {
            var receipt = parent.submit(SubmitRequest.text("parent work"), "parent", parent.actor, () -> {}, () -> {});
            var turn = ((CommandReceipt.TurnAccepted) receipt.result()).turnRef();
            firstProvider = nextProvider();
            return turn;
        }

        CommandReceipt admit(TurnRef parentTurn) {
            var submission = SubmitRequest.of(List.of(MessageContent.text("child work")),
                    Optional.empty(), Optional.empty(), OptionalLong.empty(), Optional.of(deadline));
            return parent.childWork.submit(parentTurn,
                    new ChildSubmitRequest(new ChildDestination.NewSession(target.ref()), submission),
                    "original-child", parent.actor, () -> {});
        }

        ChildWorkResponse.Delivery delivery(CommandRef work) throws Exception {
            until(() -> parent.childWork.observe(work).delivery().isPresent());
            return read(work).delivery().orElseThrow();
        }

        ChildWorkResponse read(CommandRef work) throws Exception {
            return await(parent.childWork.authorizedObservation(work, () -> {}));
        }

        void assertFullDeliveryBoundary() {
            assertTrue(shiftedAtFinalEffectPage.get());
            assertEquals(acceptedAt, fullDeliveryReadAt.get());
            assertNotNull(terminalReadAt.get());
            assertTrue(terminalReadAt.get().isBefore(deadline),
                    "The earlier terminal Turn must not be confused with full delivery acceptance");
            assertTrue(contentReads.get() > 0, "The test must read real child output material");
        }

        ProviderCall nextProvider() throws Exception {
            var call = providerCalls.poll(8, TimeUnit.SECONDS);
            assertNotNull(call, "The next real provider Step did not start");
            return call;
        }

        List<AgentMessage> collectionMessages() {
            synchronized (parent.lock) {
                return parent.committed.stream().map(SessionEntry::message)
                        .filter(LocalChildWorkDeadlineTest::isCollection).toList();
            }
        }

        void settle(TurnRef parentTurn, CommandRef command) throws Exception {
            var view = read(command);
            var request = new ChildSettlementRequest(view.workRevision(), List.of(
                    new ChildSettlementRequest.Item(command, view.delivery().map(ChildWorkResponse.Delivery::deliveryRef),
                            ChildSettlementRequest.Disposition.NOT_ADOPTED, "EXPLICIT_NOT_ADOPTED")));
            parent.childWork.settle(parentTurn, request, "settle-original", parent.actor, () -> {});
        }

        @Override public void close() {
            pendingResponses.forEach(response -> response.complete(answer()));
            parent.close();
            runtime.close();
            child.close();
        }
    }

    private record ProviderCall(ModelRequest request, CompletableFuture<ModelResponse> response) {}

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;
        private final ZoneId zone;
        MutableClock(Instant initial) { this(new AtomicReference<>(initial), ZoneOffset.UTC); }
        private MutableClock(AtomicReference<Instant> current, ZoneId zone) {
            this.current = current;
            this.zone = zone;
        }
        void set(Instant instant) { current.set(instant); }
        @Override public ZoneId getZone() { return zone; }
        @Override public Clock withZone(ZoneId zone) { return new MutableClock(current, zone); }
        @Override public Instant instant() { return current.get(); }
    }

    private static AgentModel model(
            BiFunction<ModelRequest, ModelCallContext, CompletionStage<ModelResponse>> callback) {
        return new AgentModel() {
            @Override public String id() { return "child-deadline-model"; }
            @Override public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
            @Override public CompletionStage<ModelResponse> generate(ModelRequest request,
                    ModelCallContext context, Consumer<ModelStreamEvent> events) {
                return callback.apply(request, context);
            }
        };
    }

    private static ModelResponse answer() {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of("deadline-message-" + IDS.incrementAndGet()),
                "done", List.of()));
    }

    private static ModelResponse collect(CommandRef command) {
        String input = new String(InternalMaterialCodec.encode(Map.of(
                "workCommand", ChildWorkCodec.command(command), "goalRevision", "1"), 16384).bytes(),
                StandardCharsets.UTF_8);
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of("deadline-message-" + IDS.incrementAndGet()),
                "", List.of(new ToolCall(ToolCallId.of("deadline-call-" + IDS.incrementAndGet()), "child_collect", input))));
    }

    private static boolean isCollection(AgentMessage message) {
        return message.role() == MessageRole.TOOL
                && message.toolResult().filter(fact -> fact.toolName().equals("child_collect")).isPresent();
    }

    private static AgentMessage lastCollection(ModelRequest request) {
        return request.messages().stream().filter(LocalChildWorkDeadlineTest::isCollection)
                .reduce((first, last) -> last).orElseThrow();
    }

    private static <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(8, TimeUnit.SECONDS);
    }

    private static void until(BooleanSupplier condition) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) throw new AssertionError("Original child deadline boundary did not settle");
            Thread.sleep(2);
        }
    }
}
