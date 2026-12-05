package io.github.ohyusu.longo.harness.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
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
import io.github.ohyusu.longo.api.session.ChildDestination;
import io.github.ohyusu.longo.api.session.ChildSettlementRequest;
import io.github.ohyusu.longo.api.session.ChildSubmitRequest;
import io.github.ohyusu.longo.api.session.CommandKey;
import io.github.ohyusu.longo.api.session.CommandLookup;
import io.github.ohyusu.longo.api.session.CommandLookupRef;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.CommandReply;
import io.github.ohyusu.longo.api.session.CreateSessionRequest;
import io.github.ohyusu.longo.api.session.ParentScopeRef;
import io.github.ohyusu.longo.api.session.ParentScopeView;
import io.github.ohyusu.longo.api.session.SessionAccess;
import io.github.ohyusu.longo.api.session.SessionHandle;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.SubmitRequest;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.session.TurnResponse;
import io.github.ohyusu.longo.api.session.TurnView;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Exercises a local business Tool, then loses only the real cancellation receipt. */
@Timeout(20)
class ChildEffectLostControlReceiptTest {
    @Test
    void lostCancellationReceiptAfterToolEffectReconcilesOriginalKeyWithoutBusinessReplay() throws Exception {
        try (var fixture = new Fixture()) {
            TurnRef parent = fixture.startParent();
            ChildSubmitRequest request = new ChildSubmitRequest(
                    new ChildDestination.NewSession(fixture.target.ref()), SubmitRequest.text("perform one effect"));
            CommandReceipt work = fixture.parent.childWork.submit(
                    parent, request, "original-work", fixture.parent.actor, () -> {});
            assertTrue(fixture.afterEffectEntered.await(5, TimeUnit.SECONDS));
            TurnRef child = await(fixture.childTurn);
            assertTrue(fixture.committedToolResultObserved.get());
            assertEquals(1, fixture.businessEffects.get());
            assertEquals(2, fixture.childModelCalls.get());

            var parentCancel = fixture.parent.cancel(parent.turnId(), "original-parent-cancel");
            CommandReply<CommandReceipt.TurnTargeted> originalReply = await(fixture.originalCancelReply);
            assertTrue(originalReply instanceof CommandReply.Accepted<?>);
            CommandReceipt receipt = ((CommandReply.Accepted<?>) originalReply).receipt();
            CommandLookup recovered = await(fixture.reconciledCancel);
            String originalKey = "child-cancel-" + work.commandRef().commandId();

            assertEquals(CommandReceipt.Kind.CANCEL_TURN, receipt.kind());
            assertEquals(child, ((CommandReceipt.TurnTargeted) receipt.result()).turnRef());
            assertEquals(CommandLookupRef.of(child.sessionRef().scope(), CommandKey.of(originalKey)),
                    originalReply.lookupRef());
            assertEquals(CommandLookup.Status.FOUND, recovered.status());
            assertEquals(receipt, recovered.commandView().orElseThrow().receipt());
            assertEquals(Set.of(originalKey), fixture.cancelKeys);
            assertEquals(Set.of(originalKey), fixture.lookupKeys);

            try (SessionHandle source = fixture.child.sessionAccess().session(child.sessionRef())) {
                TurnResponse terminal = awaitTerminal(source, child);
                assertEquals(TurnView.Progress.State.TERMINAL, terminal.turn().progress().state());
                // Reading the exact receipt again is recovery, not another business admission.
                assertEquals(receipt, await(source.command(CommandKey.of(originalKey)))
                        .commandView().orElseThrow().receipt());
            }
            assertSame(parentCancel, fixture.parent.cancel(parent.turnId(), "original-parent-cancel"));
            assertSame(work, fixture.parent.childWork.submit(
                    parent, request, "original-work", fixture.parent.actor, () -> {}));

            var finalWork = fixture.parent.childWork.observe(work.commandRef());
            assertEquals(ChildSettlementRequest.Disposition.NOT_ADOPTED,
                    finalWork.settlement().orElseThrow().disposition());
            assertTrue(finalWork.adoption().isEmpty());
            assertEquals(1, fixture.businessEffects.get(), "an applied Tool effect survives a lost control receipt");
            assertEquals(1, fixture.creates.get());
            assertEquals(1, fixture.submits.get());
            assertEquals(1, fixture.cancels.get());
            assertEquals(2, fixture.childModelCalls.get(), "reconciliation must not restart the child Run");
            assertNotNull(await(fixture.child.sessionAccess().creationScope()), "borrowed authority remains open");
        }
    }

    private static final class Fixture implements AutoCloseable {
        final AtomicInteger businessEffects = new AtomicInteger();
        final AtomicInteger childModelCalls = new AtomicInteger();
        final AtomicInteger creates = new AtomicInteger();
        final AtomicInteger submits = new AtomicInteger();
        final AtomicInteger cancels = new AtomicInteger();
        final AtomicBoolean committedToolResultObserved = new AtomicBoolean();
        final CountDownLatch parentEntered = new CountDownLatch(1);
        final CountDownLatch afterEffectEntered = new CountDownLatch(1);
        final CompletableFuture<ModelResponse> parentResponse = new CompletableFuture<>();
        final CompletableFuture<ModelResponse> afterEffectResponse = new CompletableFuture<>();
        final CompletableFuture<TurnRef> childTurn = new CompletableFuture<>();
        final CompletableFuture<CommandReply<CommandReceipt.TurnTargeted>> originalCancelReply =
                new CompletableFuture<>();
        final CompletableFuture<CommandLookup> reconciledCancel = new CompletableFuture<>();
        final Set<String> cancelKeys = ConcurrentHashMap.newKeySet();
        final Set<String> lookupKeys = ConcurrentHashMap.newKeySet();
        final HarnessAgent child;
        final ChildSessionTarget target;
        final ChildSessionRuntime runtime;
        final AgentSession parent;

        Fixture() throws Exception {
            Tool effect = Tool.builder("record_effect").description("Record one local fixture effect")
                    .inputSchema("{\"type\":\"object\",\"additionalProperties\":false}")
                    .effect(EffectKind.WRITE).handler((invocation, context) -> {
                        businessEffects.incrementAndGet();
                        return CompletableFuture.completedFuture(ToolResult.success("effect recorded"));
                    }).build();
            child = HarnessAgent.builder(Agent.builder().id("child-effect-receipt").instructions("perform one effect")
                    .tool(effect).model(model((request, context) -> {
                        if (childModelCalls.incrementAndGet() == 1) {
                            return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(
                                    MessageId.of("child-effect-request"), "", List.of(new ToolCall(
                                            ToolCallId.of("original-effect-call"), "record_effect", "{}")))));
                        }
                        committedToolResultObserved.set(request.messages().stream().anyMatch(message ->
                                message.role() == MessageRole.TOOL && message.inResponseTo()
                                        .filter(id -> id.equals(ToolCallId.of("original-effect-call"))).isPresent()));
                        afterEffectEntered.countDown();
                        return afterEffectResponse;
                    })).build(), AgentHarness.builder().build())
                .maxSessionUpdates(8)
                .maxSessionPauseCauses(8)
                .build();
            SessionAccess real = child.sessionAccess();
            SessionAccess intercepted = new SessionAccess() {
                @Override public CompletionStage<ParentScopeView> creationScope() { return real.creationScope(); }
                @Override public CompletionStage<CommandReply<CommandReceipt.SessionCreated>> createSession(
                        ParentScopeRef scope, CreateSessionRequest request, CommandKey key) {
                    creates.incrementAndGet();
                    return real.createSession(scope, request, key);
                }
                @Override public CompletionStage<CommandLookup> creationCommand(CommandLookupRef lookup) {
                    return real.creationCommand(lookup);
                }
                @Override public SessionHandle session(SessionRef reference) {
                    SessionHandle delegate = real.session(reference);
                    return (SessionHandle) Proxy.newProxyInstance(SessionHandle.class.getClassLoader(),
                            new Class<?>[]{SessionHandle.class}, (proxy, method, arguments) -> {
                                Object result;
                                try { result = method.invoke(delegate, arguments); }
                                catch (InvocationTargetException failure) { throw failure.getCause(); }
                                if (method.getName().equals("submit")) {
                                    submits.incrementAndGet();
                                    @SuppressWarnings("unchecked")
                                    var submission = (CompletionStage<CommandReply<CommandReceipt.TurnAccepted>>) result;
                                    return submission.thenApply(reply -> {
                                        if (reply instanceof CommandReply.Accepted<?> accepted) {
                                            childTurn.complete(((CommandReceipt.TurnAccepted) accepted.receipt().result()).turnRef());
                                        }
                                        return reply;
                                    });
                                }
                                if (method.getName().equals("cancelTurn")) {
                                    cancels.incrementAndGet();
                                    cancelKeys.add(((CommandKey) arguments[1]).value());
                                    @SuppressWarnings("unchecked")
                                    var cancellation = (CompletionStage<CommandReply<CommandReceipt.TurnTargeted>>) result;
                                    return cancellation.thenCompose(reply -> {
                                        originalCancelReply.complete(reply);
                                        return CompletableFuture.failedFuture(new IllegalStateException("Control receipt lost"));
                                    });
                                }
                                if (method.getName().equals("command")
                                        && ((CommandKey) arguments[0]).value().startsWith("child-cancel-")) {
                                    lookupKeys.add(((CommandKey) arguments[0]).value());
                                    @SuppressWarnings("unchecked")
                                    var lookup = (CompletionStage<CommandLookup>) result;
                                    return lookup.thenApply(value -> { reconciledCancel.complete(value); return value; });
                                }
                                return result;
                            });
                }
            };
            target = ChildSessionTarget.of("child", intercepted,
                    ParentScopeRef.of(await(intercepted.creationScope()).scope()),
                    CreateSessionRequest.defaults(), RunLimits.defaults());
            runtime = new ChildSessionRuntime(new ChildSessionOptions(List.of(target), 4, 8));
            parent = new AgentSession(Agent.builder().id("parent-effect-receipt").instructions("delegate once")
                    .model(model((request, context) -> { parentEntered.countDown(); return parentResponse; })).build(),
                    AgentHarness.builder().build(), AgentRunnerOptions.defaults(), 8);
            parent.bindPublic("effect-receipt-incarnation", "effect-receipt-assembly", parent.actor,
                    LocalProfiles.create("effect-receipt-incarnation", 8, 8, 262144, 2, 2, 4, 8));
            parent.childWork = new LocalChildWork(parent, runtime);
        }

        TurnRef startParent() throws Exception {
            CommandReceipt receipt = parent.submit(SubmitRequest.text("delegate"), "parent",
                    parent.actor, () -> {}, () -> {});
            assertTrue(parentEntered.await(5, TimeUnit.SECONDS));
            return ((CommandReceipt.TurnAccepted) receipt.result()).turnRef();
        }

        @Override public void close() {
            parentResponse.complete(answer("parent-cleanup"));
            afterEffectResponse.complete(answer("child-cleanup"));
            try { parent.close(); }
            finally { try { runtime.close(); } finally { child.close(); } }
        }
    }

    private static <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static TurnResponse awaitTerminal(SessionHandle source, TurnRef turn) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (true) {
            TurnResponse response = await(source.turn(turn));
            assertEquals(turn, response.turn().turnRef());
            if (response.turn().progress().state() == TurnView.Progress.State.TERMINAL) return response;
            if (System.nanoTime() >= deadline) throw new AssertionError("Original child Turn did not terminate");
            Thread.sleep(2);
        }
    }

    private static ModelResponse answer(String id) {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of(id), "cleanup", List.of()));
    }

    private static AgentModel model(BiFunction<ModelRequest, ModelCallContext, CompletionStage<ModelResponse>> action) {
        return new AgentModel() {
            @Override public String id() { return "effect-receipt-fixture"; }
            @Override public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
            @Override public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) { return action.apply(request, context); }
        };
    }
}
