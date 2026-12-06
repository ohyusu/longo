package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.api.runtime.ControlResult;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.PublicContentCodec;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalAuthorityEvidenceTest {
    private static final AtomicInteger IDS = new AtomicInteger();

    @Test
    void originalStringAndTypedAdmissionShareOneReceiptAndCrossKindKeyNamespace() throws Exception {
        AtomicInteger models = new AtomicInteger();
        try (AgentSession session = session(definition((request, context) -> {
            models.incrementAndGet(); return CompletableFuture.completedFuture(answer("done"));
        }))) {
            CommandReceipt direct = session.submit("same", "one-key");
            await(session.completion(direct.targetTurn().orElseThrow().turnId()));
            var typed = session.submit(SubmitRequest.text("same"), "one-key", session.actor, () -> {});
            assertThat(session.submit("same", "one-key")).isSameAs(direct);
            assertThat(typed).isSameAs(session.commands.get("one-key").original);
            assertThat(typed).isSameAs(direct);
            assertThat(session.commands).hasSize(1);
            assertThatThrownBy(() -> session.boundary(false, "one-key", () -> {}))
                    .isInstanceOf(SessionCommandConflictException.class);
            assertThatThrownBy(() -> session.submit(SubmitRequest.text("changed"), "one-key", session.actor, () -> {}))
                    .isInstanceOf(SessionCommandConflictException.class);
            session.boundary(false, "close", () -> {});
            session.boundary(true, "seal", () -> {});
            assertThat(session.submit("same", "one-key")).isSameAs(direct);
            assertThat(models).hasValue(1);
        }
    }

    @Test
    void unsupportedCapabilitiesAndWideLimitsStillRespectOriginalAdmissionKnowledge() throws Exception {
        AtomicInteger models = new AtomicInteger();
        try (HarnessAgent harness = HarnessAgent.of(definition((request, context) -> {
            models.incrementAndGet(); return CompletableFuture.completedFuture(answer("unused"));
        }), AgentHarness.builder().build())) {
            var access = harness.sessionAccess();
            var scope = ParentScopeRef.of(await(access.creationScope()).scope());
            var impossible = CreateSessionRequest.of(Optional.empty(), Optional.empty(), Optional.of(
                    CreateSessionRequest.Limits.of(OptionalLong.of(Long.MAX_VALUE), OptionalLong.empty(), OptionalLong.empty())));
            var rejected = await(access.createSession(scope, impossible, CommandKey.of("wide")));
            assertThat(rejected).isInstanceOf(CommandReply.Rejected.class);
            assertThat(((CommandReply.Rejected<?>) rejected).error().code()).isEqualTo("PRECONDITION_FAILED");
            assertThat(await(access.creationCommand(CommandLookupRef.of(scope.value(), CommandKey.of("wide")))).status())
                    .isEqualTo(CommandLookup.Status.ABSENT_AT_READ);
            var created = await(access.createSession(scope, CreateSessionRequest.defaults(), CommandKey.of("create")));
            var accepted = (CommandReply.Accepted<CommandReceipt.SessionCreated>) created;
            try (var handle = access.session(accepted.result().sessionRef())) {
                var close = await(handle.closeNewWork(CommandKey.of("occupied")));
                assertThat(close).isInstanceOf(CommandReply.Accepted.class);
                var interaction = InteractionRef.of(TurnRef.of(handle.ref(), "unadmitted-turn"), "unadmitted-interaction");
                var conflict = await(handle.respond(interaction, RespondRequest.reject(1, "no"), CommandKey.of("occupied")));
                assertThat(conflict).isInstanceOf(CommandReply.Rejected.class);
                assertThat(((CommandReply.Rejected<?>) conflict).error().code()).isEqualTo("COMMAND_CONFLICT");
                var unsupported = await(handle.respond(interaction, RespondRequest.reject(1, "no"), CommandKey.of("new-response")));
                assertThat(unsupported).isInstanceOf(CommandReply.Rejected.class);
                assertThat(((CommandReply.Rejected<?>) unsupported).error().code()).isEqualTo("REQUIRED_GUARANTEE_UNSUPPORTED");
                assertThat(await(handle.command(CommandKey.of("new-response"))).status()).isEqualTo(CommandLookup.Status.ABSENT_AT_READ);
            }
            assertThat(models).hasValue(0);
        }
    }

    @Test
    void negativeAckStaysPublicUnknownAndPositiveAckRetainsActualHandleResult() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        AtomicInteger deliveries = new AtomicInteger();
        AtomicReference<String> execution = new AtomicReference<>();
        AgentSession.ControlHooks hooks = new AgentSession.ControlHooks() {
            @Override public CompletionStage<ControlResult> apply(AgentRunHandle handle, String reason) {
                execution.set(handle.id().value());
                return deliveries.incrementAndGet() == 1
                        ? CompletableFuture.completedFuture(ControlResult.rejected("original negative result"))
                        : handle.cancel(reason);
            }
        };
        try (AgentSession session = new AgentSession(definition((request, context) -> {
                entered.countDown(); return new CompletableFuture<>();
            }), AgentHarness.builder().build(), AgentRunnerOptions.defaults(), 2, hooks)) {
            var turn = session.submit("running", "work");
            latch(entered);
            var rejected = session.cancel(turn.targetTurn().orElseThrow().turnId(), "negative");
            eventually(() -> application(session, "negative").state() == ControlObservation.Application.State.UNKNOWN);
            var negative = application(session, "negative");
            assertThat(negative.reasonCode()).contains("LOCAL_CANCEL_REJECTED_WITHOUT_PRECLUSION");
            assertThat(negative.evidenceRef()).isEmpty();
            synchronized (session.lock) {
                assertThat(session.commands.get("negative").authorityResult).isEqualTo(ControlResult.rejected("original negative result"));
                assertThat(session.commands.get("negative").evidenceRef).isNull();
            }
            assertThat(session.cancel(turn.targetTurn().orElseThrow().turnId(), "negative")).isSameAs(rejected);
            assertThat(deliveries).hasValue(1);
            session.cancel(turn.targetTurn().orElseThrow().turnId(), "positive");
            eventually(() -> application(session, "positive").state() == ControlObservation.Application.State.APPLIED);
            var positive = application(session, "positive");
            assertThat(positive.basis()).contains(ControlObservation.Application.Basis.CONTROL_AUTHORITY_ACK);
            synchronized (session.lock) {
                var entry = session.commands.get("positive");
                assertThat(entry.authorityResult.accepted()).isTrue();
                String bytes = evidence(session, positive);
                assertThat(bytes).contains("\"schema\":\"cfa.control-authority-ack/1\"",
                        "\"commandId\":\"" + entry.original.commandRef().commandId() + "\"",
                        "\"turnId\":\"" + turn.targetTurn().orElseThrow().turnId() + "\"", "\"executionId\":\"" + execution.get() + "\"",
                        "\"deliveryNo\":\"1\"", "\"factSource\":\"LOCAL_HANDLE_CANCEL_ACK\"",
                        "\"accepted\":true", "\"observedCut\":", "\"revision\":\"" + entry.disposition.updatedRevision() + "\"");
                assertThat(entry.deliveryNo).isEqualTo(1);
                assertThat(entry.deliveryExecutionId).isEqualTo(execution.get());
            }
            assertThat(application(session, "negative")).isEqualTo(negative);
            assertThat(deliveries).hasValue(2);
        }
    }

    @Test
    void queuedCancellationAndSessionBoundariesRetainOriginalAtomicDecisions() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        AtomicInteger models = new AtomicInteger();
        try (AgentSession session = session(definition((request, context) -> {
            models.incrementAndGet(); entered.countDown(); return new CompletableFuture<>();
        }))) {
            session.submit("running", "running"); latch(entered);
            var queued = session.submit("queued", "queued");
            session.cancel(queued.targetTurn().orElseThrow().turnId(), "cancel");
            assertThat(await(session.completion(queued.targetTurn().orElseThrow().turnId())).status()).isEqualTo(TurnStatus.CANCELLED);
            var atomic = application(session, "cancel");
            assertThat(atomic.basis()).contains(ControlObservation.Application.Basis.SESSION_ATOMIC);
            String bytes = evidence(session, atomic);
            assertThat(bytes).contains("\"schema\":\"cfa.session-atomic-control/1\"", "\"operation\":\"QUEUED_CANCEL\"",
                    "\"beforeRevision\":", "\"afterRevision\":", "\"deliverySeq\":\"0\"", "\"wasUnbound\":true",
                    "\"termination\":", "\"reason\":\"CANCELLED\"", "\"result\":\"APPLIED\"");
            session.boundary(false, "close", () -> {});
            session.boundary(true, "seal", () -> {});
            assertThat(evidence(session, application(session, "close"))).contains("\"operation\":\"CLOSE_NEW_WORK\"", "\"kind\":\"SESSION_BOUNDARY\"");
            assertThat(evidence(session, application(session, "seal"))).contains("\"operation\":\"SEAL_COMMANDS\"");
            assertThat(evidence(session, application(session, "cancel"))).isEqualTo(bytes);
            assertThat(models).hasValue(1);
        }
    }

    @Test
    void neverClaimedClosureReferencesActualLocalTerminalFactWithoutPretendingRunStopped() throws Exception {
        CountDownLatch binding = new CountDownLatch(1), fail = new CountDownLatch(1);
        CountDownLatch modelStarted = new CountDownLatch(1);
        AtomicInteger deliveries = new AtomicInteger();
        AtomicReference<String> execution = new AtomicReference<>();
        AgentSession.ControlHooks hooks = new AgentSession.ControlHooks() {
            @Override public void beforeHandleBinding(AgentRunHandle handle) {
                execution.set(handle.id().value()); binding.countDown(); latch(fail);
                throw new IllegalStateException("controlled original binding failure");
            }
            @Override public CompletionStage<ControlResult> apply(AgentRunHandle handle, String reason) {
                deliveries.incrementAndGet(); return handle.cancel(reason);
            }
        };
        Agent agent = definition((request, context) -> {
            modelStarted.countDown();
            return new CompletableFuture<>();
        });
        try (AgentSession session = new AgentSession(agent, AgentHarness.builder().build(), AgentRunnerOptions.defaults(), 2, hooks)) {
            var submit = session.submit("running", "work");
            latch(binding);
            latch(modelStarted);
            session.cancel(submit.targetTurn().orElseThrow().turnId(), "cancel"); fail.countDown();
            assertThat(await(session.completion(submit.targetTurn().orElseThrow().turnId())).status()).isEqualTo(TurnStatus.UNKNOWN);
            var application = application(session, "cancel");
            assertThat(application.state()).isEqualTo(ControlObservation.Application.State.NOT_APPLIED);
            assertThat(application.basis()).contains(ControlObservation.Application.Basis.NEVER_CLAIMED_CLOSED);
            String closure = evidence(session, application);
            assertThat(closure).contains("\"deliverySeq\":\"0\"", "\"claimClosed\":true", "\"terminalTargetEvidenceRef\":");
            synchronized (session.lock) {
                var terminal = session.privateEvidence.entrySet().stream()
                        .filter(e -> new String(e.getValue(), StandardCharsets.UTF_8).contains("\"schema\":\"cfa.local-terminal-target/1\""))
                        .findFirst().orElseThrow();
                String original = new String(terminal.getValue(), StandardCharsets.UTF_8);
                assertThat(closure).contains(terminal.getKey());
                assertThat(original).contains("\"outcomeScope\":\"LOCAL_TURN\"", "\"status\":\"UNKNOWN\"",
                        "\"turnId\":\"" + submit.targetTurn().orElseThrow().turnId() + "\"", "\"commandId\":\"" + submit.commandRef().commandId() + "\"",
                        "\"executionId\":\"" + execution.get() + "\"", "\"observedCut\":");
                assertThat(session.commands.get("cancel").claimClosed).isTrue();
                assertThat(session.commands.get("cancel").deliveryNo).isZero();
            }
            assertThat(deliveries).hasValue(0);
        } finally { fail.countDown(); }
    }

    @Test
    void closingBeforeExecutionBindsLeavesTheTerminalTurnUnbound() throws Exception {
        BlockingQueue<Runnable> runs = new LinkedBlockingQueue<>();
        AgentRunnerOptions options = AgentRunnerOptions.builder().executor(runs::add).build();
        CompletableFuture<AgentRunHandle> started = new CompletableFuture<>();
        CountDownLatch fail = new CountDownLatch(1);
        AtomicInteger modelCalls = new AtomicInteger();
        AgentSession.ControlHooks hooks = new AgentSession.ControlHooks() {
            @Override public void beforeHandleBinding(AgentRunHandle handle) {
                started.complete(handle);
                latch(fail);
                throw new IllegalStateException("controlled handle binding failure");
            }
        };
        Agent agent = definition((request, context) -> {
            modelCalls.incrementAndGet();
            return CompletableFuture.completedFuture(answer("completed"));
        });
        try (AgentSession session = new AgentSession(agent, AgentHarness.builder().build(), options, 2, hooks)) {
            var submit = session.submit("running", "work");
            String turnId = submit.targetTurn().orElseThrow().turnId();
            AgentRunHandle handle = await(started);
            session.cancel(turnId, "cancel");
            fail.countDown();
            assertThat(await(session.completion(turnId)).status()).isEqualTo(TurnStatus.UNKNOWN);

            var terminal = turn(session, submit).turn();
            assertThat(terminal.binding().executionRef()).isEmpty();
            assertThat(application(session, "cancel").state()).isEqualTo(ControlObservation.Application.State.NOT_APPLIED);
            runs.remove().run();
            await(handle.result());

            var afterRun = turn(session, submit).turn();
            assertThat(afterRun.binding()).isEqualTo(terminal.binding());
            assertThat(afterRun.revision()).isEqualTo(terminal.revision());
            assertThat(afterRun.progress()).isEqualTo(terminal.progress());
            assertThat(modelCalls).hasValue(0);
        } finally { fail.countDown(); }
    }

    @Test
    void missingActualToolBindingIsPartialButKnownReadAndWriteBindingsDoNotInventWriteSuccess() throws Exception {
        AtomicInteger reads = new AtomicInteger(), writes = new AtomicInteger();
        Tool read = tool("read", EffectKind.READ_ONLY, reads), write = tool("write", EffectKind.WRITE, writes);
        AgentModel model = model((request, context) -> {
            var last = request.messages().get(request.messages().size() - 1);
            if (last.role() == MessageRole.USER) {
                String text = last.requireTextOnly();
                return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(messageId(), "",
                    text.equals("missing") ? List.of(call("unregistered")) : List.of(call("read"), call("write")))));
            }
            return CompletableFuture.completedFuture(answer("done"));
        });
        Agent definition = Agent.builder().id("local-evidence").instructions("Use declared tools").model(model).tool(read).tool(write).build();
        try (AgentSession session = session(definition)) {
            var first = session.submit("known", "known"); await(session.completion(first.targetTurn().orElseThrow().turnId()));
            var known = turn(session, first);
            assertThat(known.turn().effects().coverage()).isEqualTo(TurnView.EffectCollection.Coverage.COMPLETE);
            EffectPage effects;
            synchronized (session.lock) { effects = session.views.effects(known.turn().turnRef(), known.turn().effects().collectionRef(), PageReadLimits.maximum()); }
            assertThat(effects.items()).hasSize(2);
            assertThat(effects.items()).anySatisfy(e -> {
                assertThat(e.effectKind()).isEqualTo(EffectObservation.EffectKind.READ);
                assertThat(e.effectKnowledge()).isEqualTo(EffectObservation.EffectKnowledge.APPLIED);
            });
            assertThat(effects.items()).anySatisfy(e -> {
                assertThat(e.effectKind()).isEqualTo(EffectObservation.EffectKind.WRITE);
                assertThat(e.effectKnowledge()).isEqualTo(EffectObservation.EffectKnowledge.UNKNOWN);
            });
            var payload = PublicContentCodec.toolResultPayload(ToolResult.successStructured("actual", "{\"value\":\"kept\"}").payload());
            synchronized (session.lock) { assertThat(session.views.bytes(payload.digest())).containsExactly(payload.bytes()); }
            assertThat(reads).hasValue(1); assertThat(writes).hasValue(1);
            var second = session.submit("missing", "missing"); await(session.completion(second.targetTurn().orElseThrow().turnId()));
            var missing = turn(session, second);
            assertThat(missing.turn().effects().coverage()).isEqualTo(TurnView.EffectCollection.Coverage.PARTIAL);
            synchronized (session.lock) {
                assertThat(session.views.effects(missing.turn().turnRef(), missing.turn().effects().collectionRef(), PageReadLimits.maximum()).items()).isEmpty();
                assertThat(session.committed.stream().filter(e -> e.runId().value().equals(session.turns.get(second.targetTurn().orElseThrow().turnId()).executionId))
                        .anyMatch(e -> e.message().toolResult().map(r -> r.errorCode().equals("TOOL_NOT_FOUND")).orElse(false))).isTrue();
            }
            assertThat(reads).hasValue(1); assertThat(writes).hasValue(1);
        }
    }

    @Test
    void createAdmissionLinearizesWithTheOriginalHarnessLifecycleMonitor() throws Exception {
        CountDownLatch admitting = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger models = new AtomicInteger();
        HarnessAgent harness = HarnessAgent.of(definition((request, context) -> {
            models.incrementAndGet(); return CompletableFuture.completedFuture(answer("unused"));
        }), AgentHarness.builder().build());
        var access = harness.sessionAccess(new CommandIntentInput.IntentActor("local-test", "operator", CommandIntentInput.ActorKind.SERVICE),
                "trusted-binding", permission -> {
                    if (permission == LocalSessionAccess.Permission.CREATE_SESSION) { admitting.countDown(); latch(release); }
                    return true;
                });
        ParentScopeRef scope = ParentScopeRef.of(await(access.creationScope()).scope());
        AtomicReference<CommandReply<CommandReceipt.SessionCreated>> reply = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread creator = new Thread(() -> {
            try { reply.set(await(access.createSession(scope, CreateSessionRequest.defaults(), CommandKey.of("create")))); }
            catch (Throwable problem) { failure.set(problem); }
        });
        Thread closer = new Thread(harness::close);
        try {
            creator.start(); latch(admitting); closer.start();
            eventually(() -> closer.getState() == Thread.State.BLOCKED);
            release.countDown(); creator.join(5_000); closer.join(5_000);
            assertThat(creator.isAlive()).isFalse(); assertThat(closer.isAlive()).isFalse();
            assertThat(failure.get()).isNull();
            assertThat(reply.get()).isInstanceOf(CommandReply.Accepted.class);
            assertThat(await(access.createSession(scope, CreateSessionRequest.defaults(), CommandKey.of("after-close"))))
                    .isInstanceOf(CommandReply.AcceptanceUnconfirmed.class);
            assertThat(models).hasValue(0);
        } finally { release.countDown(); harness.close(); creator.join(5_000); closer.join(5_000); }
    }

    private static Tool tool(String name, EffectKind kind, AtomicInteger calls) {
        return new Tool(ToolSpec.builder(name).description("Controlled actual tool").inputSchema("{\"type\":\"object\"}").build(),
                kind, Duration.ofSeconds(5), (invocation, context) -> {
                    calls.incrementAndGet(); return CompletableFuture.completedFuture(ToolResult.successStructured("actual", "{\"value\":\"kept\"}"));
                });
    }
    private static ToolCall call(String name) { return new ToolCall(ToolCallId.of("call_" + IDS.incrementAndGet()), name, "{}"); }
    private static AgentSession session(Agent agent) { return new AgentSession(agent, AgentHarness.builder().build(), AgentRunnerOptions.defaults(), 4); }
    private static Agent definition(BiFunction<ModelRequest, ModelCallContext, CompletionStage<ModelResponse>> behavior) {
        return Agent.builder().id("local-authority-evidence").instructions("Answer").model(model(behavior)).build();
    }
    private static AgentModel model(BiFunction<ModelRequest, ModelCallContext, CompletionStage<ModelResponse>> behavior) {
        return new AgentModel() {
            @Override public String id() { return "local-authority-evidence-model"; }
            @Override public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
            @Override public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink) {
                return behavior.apply(request, context);
            }
        };
    }
    private static MessageId messageId() { return MessageId.of("message_" + IDS.incrementAndGet()); }
    private static ModelResponse answer(String text) { return ModelResponse.completed(AgentMessage.assistant(messageId(), text, List.of())); }
    private static ControlObservation.Application application(AgentSession session, String key) {
        synchronized (session.lock) { return session.views.command(key).commandView().orElseThrow().control().orElseThrow().application(); }
    }
    private static String evidence(AgentSession session, ControlObservation.Application application) {
        synchronized (session.lock) {
            byte[] bytes = session.privateEvidence.get(application.evidenceRef().orElseThrow());
            assertThat(bytes).isNotNull(); return new String(bytes, StandardCharsets.UTF_8);
        }
    }
    private static TurnResponse turn(AgentSession session, io.github.ohyusu.longo.api.session.CommandReceipt submit) {
        synchronized (session.lock) { return session.views.turn(TurnRef.of(session.publicRef, submit.targetTurn().orElseThrow().turnId())); }
    }
    private static <T> T await(CompletionStage<T> future) throws Exception { return future.toCompletableFuture().get(10, TimeUnit.SECONDS); }
    private static void latch(CountDownLatch latch) {
        try { if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("Controlled boundary timed out"); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new AssertionError(interrupted); }
    }
    private static void eventually(BooleanSupplier ready) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!ready.getAsBoolean() && System.nanoTime() < deadline) LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        assertThat(ready.getAsBoolean()).isTrue();
    }
}
