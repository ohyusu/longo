package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import java.util.function.BiFunction;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.SessionConfigurationCodec;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class LocalSessionUpdateTest {
    private static final AtomicInteger IDS = new AtomicInteger();

    @Test
    void queuedTurnRetainsItsOriginalLimitsWhileLaterSubmitUsesUpdatedLimitsAndStepSource() throws Exception {
        AtomicInteger providers = new AtomicInteger(), tools = new AtomicInteger();
        CompletableFuture<ModelResponse> active = new CompletableFuture<>();
        CountDownLatch entered = new CountDownLatch(1);
        AgentModel model = model((request, context) -> {
            providers.incrementAndGet();
            AgentMessage last = request.messages().get(request.messages().size() - 1);
            if (last.role() == MessageRole.USER && last.requireTextOnly().equals("active")) {
                entered.countDown(); return active;
            }
            if (last.role() == MessageRole.USER) return CompletableFuture.completedFuture(ModelResponse.completed(
                    AgentMessage.assistant(id(), "", List.of(new ToolCall(ToolCallId.of("tool-" + IDS.incrementAndGet()), "lookup", "{}")))));
            return CompletableFuture.completedFuture(answer());
        });
        Tool tool = new Tool(ToolSpec.builder("lookup").description("Actual controlled read").inputSchema("{\"type\":\"object\"}").build(),
                EffectKind.READ_ONLY, Duration.ofSeconds(5), (invocation, context) -> {
                    tools.incrementAndGet(); return CompletableFuture.completedFuture(ToolResult.success("actual-read"));
                });
        try (AgentSession session = session(model, tool, 3)) {
            var original = session.configuration;
            var first = session.submit("active", "first");
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var queued = session.submit("old-queued", "queued");
            var update = session.updateSession(update(0, 0), "update", session.actor, () -> {});
            var later = session.submit("new-turn", "later");
            assertThat(session.turns.get(queued.targetTurn().orElseThrow().turnId()).configuration).isSameAs(original);
            assertThat(session.turns.get(later.targetTurn().orElseThrow().turnId()).configuration.digest())
                    .isEqualTo(((CommandReceipt.SessionUpdated) update.result()).configuration().digest());
            active.complete(answer());
            assertThat(await(session.completion(first.targetTurn().orElseThrow().turnId())).status()).isEqualTo(TurnStatus.SUCCEEDED);
            assertThat(await(session.completion(queued.targetTurn().orElseThrow().turnId())).status()).isEqualTo(TurnStatus.SUCCEEDED);
            assertThat(await(session.completion(later.targetTurn().orElseThrow().turnId())).status()).isEqualTo(TurnStatus.FAILED);
            assertThat(providers).hasValue(4);
            assertThat(tools).hasValue(1);
            synchronized (session.lock) {
                var old = session.turns.get(queued.targetTurn().orElseThrow().turnId());
                var fresh = session.turns.get(later.targetTurn().orElseThrow().turnId());
                assertThat(old.stepConfigurationRefs).hasSize(2);
                assertThat(fresh.stepConfigurationRefs).hasSize(1);
                for (String ref : old.stepConfigurationRefs) assertThat(new String(session.privateEvidence.get(ref), StandardCharsets.UTF_8))
                        .contains(original.digest(), "\"maxToolCalls\":\"" + original.runLimits().maxToolCalls() + "\"");
                assertThat(new String(session.privateEvidence.get(fresh.stepConfigurationRefs.get(0)), StandardCharsets.UTF_8))
                        .contains(fresh.configuration.digest(), "\"maxToolCalls\":\"0\"");
            }
            assertThat(session.updateSession(update(0, 0), "update", session.actor, () -> {})).isSameAs(update);
        } finally { active.complete(answer()); }
    }

    @Test
    void updateAllowanceDoesNotConsumeControlsAndCloseNewWorkStillAllowsConfiguration() {
        try (AgentSession session = session(model((request, context) -> CompletableFuture.completedFuture(answer())), null, 2)) {
            var initial = session.configuration;
            session.boundary(false, "close", () -> {});
            var update = session.updateSession(update(0, 0), "update", session.actor, () -> {});
            assertThat(session.turns).isEmpty();
            var reset = new UpdateSessionRequest(1, OptionalLong.empty(), OptionalLong.empty(), OptionalLong.empty(),
                    OptionalLong.empty(), Set.of(UpdateSessionRequest.Field.MAX_TOOL_CALLS));
            session.updateSession(reset, "reset", session.actor, () -> {});
            assertThat(SessionConfigurationCodec.limits(session.configuration.runLimits()))
                    .isEqualTo(SessionConfigurationCodec.limits(initial.runLimits()));
            assertRejected(session, update(2, 0), "full", "COMMAND_CAPACITY");
            session.boundary(true, "seal", () -> {});
            assertThat(session.updateSession(update(0, 0), "update", session.actor, () -> {})).isSameAs(update);
            assertRejected(session, update(2, 0), "sealed-new", "SESSION_SEALED");
            assertThat(session.turns).isEmpty();
            assertThat(session.commands).hasSize(4);
        }
    }

    @Test
    void sameRevisionCompetitionUsesOriginalLockAndOriginalKeyBeforeCasButAfterAuthorization() throws Exception {
        try (AgentSession session = session(model((request, context) -> CompletableFuture.completedFuture(answer())), null, 4)) {
            CountDownLatch start = new CountDownLatch(1);
            AtomicInteger admitted = new AtomicInteger(), refused = new AtomicInteger();
            Runnable race = () -> {
                try { start.await(); session.updateSession(update(0, 0), Thread.currentThread().getName(), session.actor, () -> {}); admitted.incrementAndGet(); }
                catch (SessionCommandRejectedException expected) { refused.incrementAndGet(); }
                catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
            };
            Thread a = new Thread(race, "update-a"), b = new Thread(race, "update-b"); a.start(); b.start(); start.countDown();
            a.join(5_000); b.join(5_000);
            assertThat(a.isAlive()).isFalse(); assertThat(b.isAlive()).isFalse();
            assertThat(admitted).hasValue(1); assertThat(refused).hasValue(1);
            String key = session.commands.keySet().iterator().next();
            assertThat(session.updateSession(update(0, 0), key, session.actor, () -> {})).isSameAs(session.commands.get(key).original);
            assertThatThrownBy(() -> session.updateSession(update(0, 0), key, session.actor, () -> { throw new SecurityException("revoked"); }))
                    .isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> session.submit("cross-kind", key)).isInstanceOf(SessionCommandConflictException.class);
            assertThat(session.turns).isEmpty();
        }
    }

    @Test
    void inputMessageLimitIsAppliedBeforeRealProviderAndV1DoesNotAcquireUpdateSupport() throws Exception {
        AtomicInteger providers = new AtomicInteger();
        AgentModel model = model((request, context) -> { providers.incrementAndGet(); return CompletableFuture.completedFuture(answer()); });
        try (AgentSession session = session(model, null, 2)) {
            session.updateSession(new UpdateSessionRequest(0, OptionalLong.empty(), OptionalLong.empty(), OptionalLong.empty(),
                    OptionalLong.of(1), Set.of()), "input-limit", session.actor, () -> {});
            var work = session.submit("system plus user exceeds one message", "work");
            var outcome = await(session.completion(work.targetTurn().orElseThrow().turnId()));
            assertThat(outcome.status()).isEqualTo(TurnStatus.FAILED);
            assertThat(outcome.failureCode()).contains("budget.input-messages");
            assertThat(providers).hasValue(0);
        }
        try (AgentSession withoutUpdates = new AgentSession(agent(model, null), AgentHarness.builder().build(), AgentRunnerOptions.defaults(), 4)) {
            assertThat(withoutUpdates.configuration).isNull();
            assertRejected(withoutUpdates, update(0, 0), "unsupported", "REQUIRED_GUARANTEE_UNSUPPORTED");
            assertThat(withoutUpdates.commands).isEmpty();
            assertThat(withoutUpdates.profile.value().capabilities()).isEmpty();
        }
    }

    private static void assertRejected(AgentSession session, UpdateSessionRequest request, String key, String code) {
        assertThatThrownBy(() -> session.updateSession(request, key, session.actor, () -> {}))
                .isInstanceOfSatisfying(SessionCommandRejectedException.class, failure -> assertThat(failure.code()).isEqualTo(code));
    }
    private static UpdateSessionRequest update(long revision, long toolCalls) {
        return new UpdateSessionRequest(revision, OptionalLong.empty(), OptionalLong.of(toolCalls), OptionalLong.empty(), OptionalLong.empty(), Set.of());
    }
    private static AgentSession session(AgentModel model, Tool tool, int updates) {
        AgentSession value = new AgentSession(agent(model, tool), AgentHarness.builder().build(), AgentRunnerOptions.defaults(), 8);
        value.bindPublic("update-incarnation", "update-assembly", value.actor,
                LocalProfiles.create("update-incarnation", 8, 8, 262_144, updates));
        return value;
    }
    private static Agent agent(AgentModel model, Tool tool) {
        var builder = Agent.builder().id("local-update").instructions("Use lookup before answering").model(model);
        if (tool != null) builder.tool(tool);
        return builder.build();
    }
    private static AgentModel model(BiFunction<ModelRequest, ModelCallContext, CompletionStage<ModelResponse>> behavior) {
        return new AgentModel() {
            @Override public String id() { return "update-model"; }
            @Override public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
            @Override public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> events) { return behavior.apply(request, context); }
        };
    }
    private static MessageId id() { return MessageId.of("message-" + IDS.incrementAndGet()); }
    private static ModelResponse answer() { return ModelResponse.completed(AgentMessage.assistant(id(), "done", List.of())); }
    private static <T> T await(CompletionStage<T> value) throws Exception { return value.toCompletableFuture().get(10, TimeUnit.SECONDS); }
}
