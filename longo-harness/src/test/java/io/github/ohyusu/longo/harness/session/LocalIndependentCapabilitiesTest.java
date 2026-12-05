package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.profile.EffectiveProfile.Capability;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.ChildWorkCodec;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.api.wire.ProfileCodec;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import io.github.ohyusu.longo.protocol.decode.ChildWorkReader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LocalIndependentCapabilitiesTest {
    private static final AtomicInteger IDS = new AtomicInteger();

    @Test
    void pauseAndResumeWithoutUpdatesGateTheActualToolAndRetainTheOriginalFacts() throws Exception {
        AtomicInteger providers = new AtomicInteger(), tools = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CompletableFuture<ModelResponse> held = new CompletableFuture<>();
        AgentModel model = model((request, context) -> {
            if (providers.incrementAndGet() == 1) {
                entered.countDown();
                return held;
            }
            return CompletableFuture.completedFuture(answer());
        });
        Tool read = new Tool(ToolSpec.builder("lookup").description("Actual read")
                .inputSchema("{\"type\":\"object\"}").build(), EffectKind.READ_ONLY, Duration.ofSeconds(10),
                (invocation, context) -> {
                    tools.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.success("original result"));
                });
        try (HarnessAgent owner = HarnessAgent.builder(Agent.builder().id("pause-only").instructions("Read once")
                    .model(model).tool(read).build(), AgentHarness.builder().build())
                .maxSessionPauseCauses(1)
                .build();
                SessionHandle handle = open(owner, Capability.TURN_PAUSE)) {
            assertConfigurationUnavailable(handle);
            var work = accepted(await(handle.submit(SubmitRequest.text("work"), CommandKey.of("work"))));
            var originalProfile = work.receipt().effectiveProfile();
            assertEquals(0, originalProfile.value().limits().session().maxSessionUpdates());
            byte[] originalProfileBytes = ProfileCodec.encode(originalProfile.value()).bytes();
            var turn = work.result().turnRef();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var request = new PauseTurnRequest("retain exact cause");
            var pause = accepted(await(handle.pauseTurn(turn, request, CommandKey.of("pause"))));
            byte[] originalPause = CommandReceiptCodec.encode(pause.receipt()).bytes();
            held.complete(tool("lookup", "{}"));
            until(() -> handle.pauseState(turn), state -> state.gate() == TurnPauseResponse.Gate.PAUSED);
            assertEquals(0, tools.get());
            assertEquals(1, providers.get());
            var resume = new ResumeTurnRequest(pause.result().causeRef());
            accepted(await(handle.resumeTurn(turn, resume, CommandKey.of("resume"))));
            var terminal = until(() -> handle.turn(turn),
                    view -> view.turn().progress().state() == TurnView.Progress.State.TERMINAL);
            assertEquals(TurnView.Termination.Reason.COMPLETED, terminal.turn().progress().termination().orElseThrow().reason());
            assertEquals(1, tools.get());
            assertEquals(2, providers.get());
            assertArrayEquals(originalPause, CommandReceiptCodec.encode(
                    accepted(await(handle.pauseTurn(turn, request, CommandKey.of("pause")))).receipt()).bytes());
            assertArrayEquals(originalProfileBytes, ProfileCodec.encode(
                    accepted(await(handle.submit(SubmitRequest.text("work"), CommandKey.of("work"))))
                            .receipt().effectiveProfile().value()).bytes());
            assertConfigurationUnavailable(handle);
        } finally {
            held.complete(answer());
        }
    }

    @Test
    void childOnlyParentAdoptsOriginalDeliveryFromAnUpdateOnlyTarget() throws Exception {
        AtomicInteger childProviders = new AtomicInteger(), parentProviders = new AtomicInteger();
        AtomicReference<CommandRef> work = new AtomicReference<>();
        try (HarnessAgent child = HarnessAgent.builder(Agent.builder().id("independent-child").instructions("answer")
                    .model(model((request, context) -> {
                        childProviders.incrementAndGet();
                        return CompletableFuture.completedFuture(answer());
                    })).build(), AgentHarness.builder().build())
                .maxSessionUpdates(1)
                .build()) {
            var target = target(child);
            AgentModel parentModel = model((request, context) -> {
                int call = parentProviders.incrementAndGet();
                if (call == 1) return CompletableFuture.completedFuture(tool("child_submit", json(Map.of(
                        "destination", Map.of("kind", "NEW_SESSION", "target", ChildWorkCodec.target(target.ref())),
                        "input", "goal"))));
                if (call == 2) {
                    var result = request.messages().stream().filter(message -> message.role() == MessageRole.TOOL)
                            .reduce((left, right) -> right).orElseThrow();
                    var view = ChildWorkReader.read(result.toolResultPayload().orElseThrow().structuredJson()
                            .orElseThrow().getBytes(StandardCharsets.UTF_8));
                    work.set(view.workCommand());
                    return CompletableFuture.completedFuture(tool("child_collect", json(Map.of(
                            "workCommand", ChildWorkCodec.command(view.workCommand()), "goalRevision", "1"))));
                }
                assertTrue(request.messages().stream().flatMap(message -> message.toolResultPayload().stream())
                        .anyMatch(payload -> payload.structuredJson().orElse("").contains("outputText")));
                return CompletableFuture.completedFuture(answer());
            });
            try (HarnessAgent parent = HarnessAgent.builder(Agent.builder().id("child-only-parent").instructions("delegate")
                        .model(parentModel).build(), AgentHarness.builder().build())
                .children(new ChildSessionOptions(List.of(target), 2, 4))
                .build();
                    SessionHandle handle = open(parent, Capability.CHILD_SESSIONS)) {
                assertConfigurationUnavailable(handle);
                var started = accepted(await(handle.submit(SubmitRequest.text("work"), CommandKey.of("work"))));
                byte[] original = CommandReceiptCodec.encode(started.receipt()).bytes();
                var limits = started.receipt().effectiveProfile().value().limits().session();
                assertEquals(0, limits.maxSessionUpdates());
                assertEquals(0, limits.maxSessionPauseCauses());
                var terminal = until(() -> handle.turn(started.result().turnRef()),
                        view -> view.turn().progress().state() == TurnView.Progress.State.TERMINAL);
                assertEquals(TurnView.Termination.Reason.COMPLETED, terminal.turn().progress().termination().orElseThrow().reason());
                assertEquals(3, parentProviders.get());
                assertEquals(1, childProviders.get());
                var observed = await(handle.childWork(work.get()));
                assertTrue(observed.configuration().isPresent());
                assertTrue(observed.delivery().isPresent());
                assertTrue(observed.adoption().isPresent());
                assertTrue(observed.settlement().isEmpty());
                assertEquals(0, observed.creation().orElseThrow().effectiveProfile().value()
                        .limits().session().maxSessionPauseCauses());
                assertArrayEquals(original, CommandReceiptCodec.encode(
                        accepted(await(handle.submit(SubmitRequest.text("work"), CommandKey.of("work")))).receipt()).bytes());
                assertConfigurationUnavailable(handle);
            }
        }
    }

    @Test
    void unavailableTargetConfigurationRetainsAcceptedWorkAndNeverSubmitsToTheChild() throws Exception {
        AtomicInteger childProviders = new AtomicInteger(), childSubmissions = new AtomicInteger();
        AtomicReference<SessionRef> createdChild = new AtomicReference<>();
        CountDownLatch entered = new CountDownLatch(1);
        CompletableFuture<ModelResponse> held = new CompletableFuture<>();
        try (HarnessAgent child = HarnessAgent.of(Agent.builder().id("unconfigured-child").instructions("answer")
                    .model(model((request, context) -> {
                        childProviders.incrementAndGet();
                        return CompletableFuture.completedFuture(answer());
                    })).build(), AgentHarness.builder().build(), AgentRunnerOptions.defaults())) {
            SessionAccess real = child.sessionAccess();
            SessionAccess source = new SessionAccess() {
                public CompletionStage<ParentScopeView> creationScope() { return real.creationScope(); }
                public CompletionStage<CommandReply<CommandReceipt.SessionCreated>> createSession(
                        ParentScopeRef scope, CreateSessionRequest request, CommandKey key) {
                    return real.createSession(scope, request, key).thenApply(reply -> {
                        if (reply instanceof CommandReply.Accepted<CommandReceipt.SessionCreated> accepted)
                            createdChild.set(accepted.result().sessionRef());
                        return reply;
                    });
                }
                public CompletionStage<CommandLookup> creationCommand(CommandLookupRef lookup) {
                    return real.creationCommand(lookup);
                }
                public SessionHandle session(SessionRef ref) {
                    SessionHandle delegate = real.session(ref);
                    return (SessionHandle) Proxy.newProxyInstance(SessionHandle.class.getClassLoader(),
                            new Class<?>[] { SessionHandle.class }, (proxy, method, arguments) -> {
                                if (method.getName().equals("submit")) childSubmissions.incrementAndGet();
                                try { return method.invoke(delegate, arguments); }
                                catch (InvocationTargetException failure) { throw failure.getCause(); }
                            });
                }
            };
            var target = ChildSessionTarget.of("child", source, ParentScopeRef.of(await(source.creationScope()).scope()),
                    CreateSessionRequest.defaults(), RunLimits.defaults());
            try (HarnessAgent parent = HarnessAgent.builder(Agent.builder().id("child-only-parent").instructions("delegate")
                        .model(model((request, context) -> { entered.countDown(); return held; })).build(), AgentHarness.builder().build())
                .children(new ChildSessionOptions(List.of(target), 2, 4))
                .build();
                    SessionHandle handle = open(parent, Capability.CHILD_SESSIONS)) {
                var turn = accepted(await(handle.submit(SubmitRequest.text("work"), CommandKey.of("work")))).result().turnRef();
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var request = new ChildSubmitRequest(new ChildDestination.NewSession(target.ref()), SubmitRequest.text("goal"));
                var acceptedWork = accepted(await(handle.submitChild(turn, request, CommandKey.of("child"))));
                byte[] original = CommandReceiptCodec.encode(acceptedWork.receipt()).bytes();
                // Observation rechecks the target's current configuration permission; its failure is not rejection.
                Throwable unavailable = until(() -> handle.childWork(acceptedWork.receipt().commandRef())
                        .handle((observation, failure) -> failure), Objects::nonNull);
                while (unavailable instanceof CompletionException && unavailable.getCause() != null)
                    unavailable = unavailable.getCause();
                var denied = assertInstanceOf(ReadFailure.class, unavailable);
                assertEquals("OBSERVATION_UNAVAILABLE", denied.errorDeclaration().orElseThrow().code());
                assertNotNull(createdChild.get());
                try (SessionHandle targetHandle = child.sessionAccess().session(createdChild.get())) {
                    assertConfigurationUnavailable(targetHandle);
                }
                assertArrayEquals(original, CommandReceiptCodec.encode(
                        accepted(await(handle.submitChild(turn, request, CommandKey.of("child")))).receipt()).bytes());
                assertArrayEquals(original, CommandReceiptCodec.encode(
                        await(handle.command(CommandKey.of("child"))).commandView().orElseThrow().receipt()).bytes());
                accepted(await(handle.cancelTurn(turn, CommandKey.of("cancel"))));
                held.complete(answer());
                var terminal = until(() -> handle.turn(turn),
                        view -> view.turn().progress().state() == TurnView.Progress.State.TERMINAL);
                // Accepted cancellation and final child-barrier failure are distinct possible terminal observations.
                assertNotEquals(TurnView.Termination.Reason.COMPLETED, terminal.turn().progress().termination().orElseThrow().reason());
                assertEquals(0, childProviders.get());
                assertEquals(0, childSubmissions.get());
            }
        } finally {
            held.complete(answer());
        }
        assertEquals(0, childSubmissions.get());
    }

    private static SessionHandle open(HarnessAgent owner, Capability capability) throws Exception {
        var access = owner.sessionAccess();
        var scope = await(access.creationScope());
        assertEquals(List.of(capability), scope.supportedProfiles().get(0).capabilities());
        var created = accepted(await(access.createSession(ParentScopeRef.of(scope.scope()),
                CreateSessionRequest.defaults(), CommandKey.of("create"))));
        assertEquals(List.of(capability), created.receipt().effectiveProfile().value().capabilities());
        return access.session(created.result().sessionRef());
    }

    private static ChildSessionTarget target(HarnessAgent owner) throws Exception {
        var access = owner.sessionAccess();
        return ChildSessionTarget.of("child", access, ParentScopeRef.of(await(access.creationScope()).scope()),
                CreateSessionRequest.defaults(), RunLimits.defaults());
    }

    private static void assertConfigurationUnavailable(SessionHandle handle) {
        var failure = assertThrows(ExecutionException.class, () -> await(handle.configuration()));
        var read = assertInstanceOf(ReadFailure.class, failure.getCause());
        assertEquals("OBSERVATION_UNAVAILABLE", read.errorDeclaration().orElseThrow().code());
    }

    private static AgentModel model(BiFunction<ModelRequest, ModelCallContext, CompletionStage<ModelResponse>> behavior) {
        return new AgentModel() {
            public String id() { return "independent-capabilities-model"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> events) { return behavior.apply(request, context); }
        };
    }

    private static ModelResponse answer() {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of("answer-" + IDS.incrementAndGet()), "done", List.of()));
    }

    private static ModelResponse tool(String name, String input) {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of("proposal-" + IDS.incrementAndGet()), "",
                List.of(new ToolCall(ToolCallId.of("call-" + IDS.incrementAndGet()), name, input))));
    }

    private static String json(Map<String, ?> value) {
        return new String(InternalMaterialCodec.encode(value, 1048576).bytes(), StandardCharsets.UTF_8);
    }

    private static <R extends CommandReceipt.Result> CommandReply.Accepted<R> accepted(CommandReply<R> reply) {
        assertInstanceOf(CommandReply.Accepted.class, reply);
        return (CommandReply.Accepted<R>) reply;
    }

    private static <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(8, TimeUnit.SECONDS);
    }

    private static <T> T until(Supplier<CompletionStage<T>> source, Predicate<T> ready) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        do {
            T observed = await(source.get());
            if (ready.test(observed)) return observed;
            Thread.sleep(2);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Original capability operation did not settle");
    }
}
