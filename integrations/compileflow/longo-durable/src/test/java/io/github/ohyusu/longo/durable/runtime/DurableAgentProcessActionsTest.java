package io.github.ohyusu.longo.durable.runtime;

import tools.jackson.databind.json.JsonMapper;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.harness.model.ResolvedModel;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import java.time.Duration;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.evidence.TestEvidenceStore;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class DurableAgentProcessActionsTest {
    private static final Instant NOW = Instant.parse("2026-09-15T00:00:00Z");

    @Test
    void missingReceiptAfterDeadlineRemainsUnknownAndNeverDispatches() {
        Fixture fixture = new Fixture();
        var initial = fixture.initial();
        var provider = fixture.actions(NOW).materialize(initial, "materialize");
        var late = fixture.actions(NOW.plusSeconds(3600));
        assertThatThrownBy(() -> late.provider(provider, "provider"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("without a confirmed Effect receipt");
        assertThat(late.reconcileProvider(provider, "provider")).isInstanceOf(EffectReconcileOutcome.StillUnknown.class);
        assertThat(fixture.model.requests()).isEmpty();
    }

    @Test
    void rawObservationRecoversUsingItsOriginalTimeAfterDeadline() {
        Fixture fixture = new Fixture();
        var actions = fixture.actions(NOW);
        var provider = actions.materialize(fixture.initial(), "materialize");
        var expected = actions.provider(provider, "provider");
        fixture.store.receipts.remove(provider.runId() + "/provider/provider:result");
        var recovered = fixture.actions(NOW.plusSeconds(3600)).reconcileProvider(provider, "provider");
        assertThat(recovered).isEqualTo(new EffectReconcileOutcome.ConfirmedResult<>(expected));
        assertThat(fixture.model.requests()).hasSize(1);
    }

    @Test
    void completedReceiptIsStableAcrossRestartAndDoesNotRepeatProvider() {
        Fixture fixture = new Fixture();
        var actions = fixture.actions(NOW);
        var provider = actions.materialize(fixture.initial(), "materialize");
        var expected = actions.provider(provider, "provider");
        assertThat(fixture.actions(NOW.plusSeconds(3600)).provider(provider, "provider")).isEqualTo(expected);
        assertThat(fixture.model.requests()).hasSize(1);
    }

    @Test
    void continuationRemainsSmallForLargeInitialConversation() {
        Fixture fixture = new Fixture();
        var input = DurableAgentProcess.initialFrame(fixture.deployment,
                new AgentRequest(List.of(AgentMessage.user(MessageId.of("large"), "context".repeat(50_000))), Map.of()),
                RunId.of(UUID.randomUUID().toString()), NOW);
        var continuation = fixture.actions(NOW).initial(input);
        byte[] serialized = JsonMapper.builder().build().writeValueAsBytes(continuation);
        assertThat(serialized.length).isLessThan(2048);
        assertThat(fixture.actions(NOW).frame(continuation).agentState()).isNotEmpty();
    }

    @Test
    void confirmedNonExecutionAfterDeadlineTerminatesWithoutDispatchAndCanStillReconcile() {
        var model = new ScriptedModel("model");
        var agent = Agent.builder().id("test").version("1").instructions("Answer").model(model).build();
        Instant recoveryTime = NOW.plusSeconds(3600);
        var binding = DurableModelBinding.reconcile(new ResolvedModel(ContributionIdentity.of("h"
                                + "arness.agent-model:test", "1"), model), "a".repeat(64),
                EffectRecoveryPlan.reconcile(2, 3,
                        Duration.ofMillis(1), Duration.ofSeconds(30)),
                (request, context, effect) -> {
                    throw new AssertionError("Must not dispatch");
                },
                (request, context, effect) -> {
                    assertThat(context.deadline()).isEqualTo(recoveryTime.plusSeconds(30));
                    assertThat(context.cancellationToken().isCancellationRequested()).isFalse();
                    return new EffectReconcileOutcome.ConfirmedNotExecuted<>();
                });
        var deployment = new DurableAgentDeployment(agent,
                AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build(), "0".repeat(64), List.of(binding),
                List.of(), new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
        var store = new TestEvidenceStore();
        var active =
                new DurableAgentProcessActions(digest -> Optional.of(deployment), store,
                        Clock.fixed(NOW, ZoneOffset.UTC));
        var initial = active.initial(DurableAgentProcess.initialFrame(deployment, AgentRequest.text("go"),
                RunId.of(UUID.randomUUID().toString()), NOW));
        var provider = active.materialize(initial, "materialize");
        var recovery = new DurableAgentProcessActions(digest -> Optional.of(deployment), store,
                Clock.fixed(recoveryTime, ZoneOffset.UTC));
        var result = recovery.reconcileProvider(provider, "provider");
        assertThat(result).isInstanceOf(EffectReconcileOutcome.ConfirmedResult.class);
        var continuation = ((EffectReconcileOutcome.ConfirmedResult<DurableAgentContinuation>) result).value();
        assertThat(continuation.done()).isTrue();
        assertThat(recovery.frame(continuation).outcome().termination())
            .isEqualTo(RunTermination.LIMIT_REACHED);
    }

    @Test
    void missingMaterializationReceiptStaysUnknownWithoutReenteringTheSource() {
        Fixture fixture = new Fixture();
        var initial = fixture.initial();
        var forbiddenReentry = new DurableAgentManagedRuntime() {
            @Override public io.github.ohyusu.longo.harness.step.PreparedSourceContext materializationSources(
                    io.github.ohyusu.longo.durable.protocol.DurableAgentFrame frame, String effectId,
                    io.github.ohyusu.longo.harness.step.HarnessStepContext original) {
                throw new AssertionError("Absence is not permission to repeat materialization");
            }
        };
        var actions = new DurableAgentProcessActions(digest -> Optional.of(fixture.deployment), fixture.store,
                Clock.fixed(NOW, ZoneOffset.UTC), forbiddenReentry);

        assertThat(actions.reconcileMaterialize(initial, "materialize"))
                .isInstanceOf(EffectReconcileOutcome.StillUnknown.class);
        assertThat(fixture.store.receipts).isEmpty();
    }

    @Test
    void originalMaterializationReceiptRecoversWithoutRepeatingCaptureOrSourceLookup() {
        Fixture fixture = new Fixture();
        var initial = fixture.initial();
        var captures = new java.util.concurrent.atomic.AtomicInteger();
        var sources = new java.util.concurrent.atomic.AtomicInteger();
        var managed = new DurableAgentManagedRuntime() {
            @Override public io.github.ohyusu.longo.harness.step.PreparedSourceContext materializationSources(
                    io.github.ohyusu.longo.durable.protocol.DurableAgentFrame frame, String effectId,
                    io.github.ohyusu.longo.harness.step.HarnessStepContext original) {
                sources.incrementAndGet();
                return DurableAgentManagedRuntime.super.materializationSources(frame, effectId, original);
            }
            @Override public Optional<String> captureMaterialization(DurableAgentContinuation input, String effectId,
                    io.github.ohyusu.longo.durable.protocol.DurableAgentFrame observed,
                    io.github.ohyusu.longo.durable.effect.DurableEffectContext actual) {
                captures.incrementAndGet();
                return Optional.empty();
            }
        };
        var actions = new DurableAgentProcessActions(digest -> Optional.of(fixture.deployment), fixture.store,
                Clock.fixed(NOW, ZoneOffset.UTC), managed);
        var original = actions.materialize(initial, "materialize");
        var originalReceipt = fixture.store.receipt(initial.runId(), "materialize", "materialize", initial.frameRef());
        assertThat(originalReceipt).isPresent();
        // Lose only the selected-result acknowledgement; the original observation remains authoritative.
        assertThat(fixture.store.receipts.remove(initial.runId() + "/materialize/materialize:result")).isNotNull();

        var recovered = actions.reconcileMaterialize(initial, "materialize");
        assertThat(recovered).isInstanceOf(EffectReconcileOutcome.ConfirmedResult.class);
        assertThat(((EffectReconcileOutcome.ConfirmedResult<DurableAgentContinuation>) recovered).value())
                .isEqualTo(original);
        assertThat(actions.materialize(initial, "materialize")).isEqualTo(original);
        assertThat(fixture.store.receipt(initial.runId(), "materialize", "materialize", initial.frameRef()))
                .isEqualTo(originalReceipt);
        assertThat(captures).hasValue(1);
        assertThat(sources).hasValue(1);
    }

    private static final class Fixture {
        final TestEvidenceStore store = new TestEvidenceStore();
        final ScriptedModel model = new ScriptedModel("model")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("answer"), "done", List.of())));
        final Agent agent = Agent.builder().id("test").version("1").instructions("Answer").model(model).build();
        final DurableAgentDeployment deployment = new DurableAgentDeployment(agent,
                AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build(), "0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(),
                new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));

        DurableAgentProcessActions actions(Instant time) {
            return new DurableAgentProcessActions(digest -> Optional.of(deployment), store,
                    Clock.fixed(time, ZoneOffset.UTC));
        }

        DurableAgentContinuation initial() {
            return actions(NOW)
                .initial(DurableAgentProcess.initialFrame(deployment,
                        new AgentRequest(List.of(AgentMessage.user(MessageId.of("question"), "go")), Map.of()),
                        RunId.of(UUID.randomUUID().toString()), NOW));
        }
    }
}
