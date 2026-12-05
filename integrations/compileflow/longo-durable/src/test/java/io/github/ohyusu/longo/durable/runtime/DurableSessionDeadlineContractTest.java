package io.github.ohyusu.longo.durable.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.DurableAgentInvocationHistory;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.evidence.TestEvidenceStore;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import io.github.ohyusu.longo.harness.AgentHarness;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** Tests persisted Session lifetime separately from the finite physical provider window. */
class DurableSessionDeadlineContractTest {
    private static final Instant ACCEPTED = Instant.parse("2026-10-01T00:00:00Z");

    @Test
    void absentDeadlineSurvivesQueueAndRecoveryBeyondLegacyDurationAndDispatchesWithFiniteWindow() {
        Fixture fixture = new Fixture();
        var queued = fixture.initial(null);
        Instant recoveredAt = ACCEPTED.plus(Duration.ofDays(8));
        var recovered = fixture.actions(recoveredAt);
        assertThat(recovered.frame(queued).deadline()).isNull();
        assertThat(recovered.frame(queued).budgetOrigin()).isEqualTo(ACCEPTED);

        var provider = recovered.materialize(queued, "materialize");
        assertThat(provider.done()).isFalse();
        var observed = recovered.provider(provider, "provider");

        assertThat(fixture.contexts).hasSize(1);
        assertThat(fixture.contexts.get(0).deadline()).isEqualTo(recoveredAt.plusSeconds(30));
        assertThat(recovered.frame(observed).deadline()).isNull();
        assertThat(recovered.frame(observed).budgetOrigin()).isEqualTo(ACCEPTED);
    }

    @Test
    void explicitDeadlineIsRetainedAcrossQueuedRecoveryAndCapsThePhysicalWindow() {
        Fixture fixture = new Fixture();
        Instant deadline = ACCEPTED.plusSeconds(600);
        var queued = fixture.initial(deadline);
        var recovered = fixture.actions(ACCEPTED.plusSeconds(590));

        assertThat(Instant.parse(recovered.frame(queued).deadline())).isEqualTo(deadline);
        var provider = recovered.materialize(queued, "materialize");
        assertThat(provider.done()).isFalse();
        var observed = recovered.provider(provider, "provider");

        assertThat(fixture.contexts).hasSize(1);
        assertThat(fixture.contexts.get(0).deadline()).isEqualTo(deadline);
        assertThat(Instant.parse(recovered.frame(observed).deadline())).isEqualTo(deadline);
        assertThat(recovered.frame(observed).budgetOrigin()).isEqualTo(ACCEPTED);
    }

    @Test
    void expiredUnconfirmedEffectStaysUnknownWhilePureStepBoundaryRecognizesTheOriginalDeadline() {
        Fixture fixture = new Fixture();
        Instant deadline = ACCEPTED.plusSeconds(600);
        var queued = fixture.initial(deadline);
        var recovered = fixture.actions(deadline);

        assertThatThrownBy(() -> recovered.materialize(queued, "materialize"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("without a confirmed Effect receipt");
        assertThat(recovered.reconcileMaterialize(queued, "materialize"))
                .isInstanceOf(EffectReconcileOutcome.StillUnknown.class);
        var bridge = new DurableAgentActionBridge(digest -> Optional.of(fixture.deployment),
                Clock.fixed(deadline, ZoneOffset.UTC));
        var expired = bridge.prepareStep(recovered.frame(queued));
        assertThat(expired.done()).isTrue();
        assertThat(expired.outcome().termination()).isEqualTo(RunTermination.LIMIT_REACHED);
        assertThat(Instant.parse(expired.deadline())).isEqualTo(deadline);
        assertThat(expired.budgetOrigin()).isEqualTo(ACCEPTED);
        assertThat(fixture.contexts).isEmpty();
    }

    private static final class Fixture {
        final TestEvidenceStore store = new TestEvidenceStore();
        final List<ModelCallContext> contexts = new ArrayList<>();
        final AgentModel model = new AgentModel() {
            @Override
            public String id() {
                return "deadline-capture";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.toolCallingModel();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                contexts.add(context);
                return CompletableFuture.completedFuture(ModelResponse.completed(
                        AgentMessage.assistant(MessageId.of("answer"), "done", List.of())));
            }
        };
        final Agent agent = Agent.builder().id("session-deadline-test").version("1")
                .instructions("Answer").model(model).build();
        final DurableAgentDeployment deployment = new DurableAgentDeployment(agent,
                AgentHarness.builder().clock(Clock.fixed(ACCEPTED, ZoneOffset.UTC)).build(), "0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))
                        .withResponseWindow(Duration.ofSeconds(30))), List.of(),
                new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));

        DurableAgentProcessActions actions(Instant now) {
            return new DurableAgentProcessActions(digest -> Optional.of(deployment), store,
                    Clock.fixed(now, ZoneOffset.UTC));
        }

        DurableAgentContinuation initial(Instant deadline) {
            var request = AgentRequest.text("go").withLimits(
                    RunLimits.builder().maxDuration(Duration.ofSeconds(1)).build());
            var history = new DurableAgentInvocationHistory(SessionId.of("deadline-session"), 0, List.of());
            var queued = actions(ACCEPTED).initial(DurableAgentProcess.initialSessionFrame(deployment, request,
                    RunId.of(UUID.randomUUID().toString()), ACCEPTED, deadline, history));
            var json = JsonMapper.builder().build();
            return json.readValue(json.writeValueAsBytes(queued), DurableAgentContinuation.class);
        }
    }
}
