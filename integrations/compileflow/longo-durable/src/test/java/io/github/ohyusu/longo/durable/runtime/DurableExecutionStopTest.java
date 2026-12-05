package io.github.ohyusu.longo.durable.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.evidence.TestEvidenceStore;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import io.github.ohyusu.longo.durable.protocol.DurableAgentStateCodec;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Regression oracles for pure STOP construction; the selector here does not claim database concurrency. */
class DurableExecutionStopTest {
    private static final Instant NOW = Instant.parse("2026-10-27T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void unusedStopCandidatesCannotTurnKnownProviderFailureIntoMissingResult() {
        var fixture = new Fixture(ModelResponse.completed(AgentMessage.user(MessageId.of("invalid"), "wrong role")));
        var actions = fixture.actions(new DurableAgentManagedRuntime() {
            @Override public boolean resultSelectionEnabled(DurableAgentFrame originalInput) { return true; }
            @Override public Optional<String> selectResult(ResultSelection selection) {
                fixture.store.confirm(selection.input().runId(), selection.effectId(), selection.operation() + ":result",
                        selection.input().frameRef(), selection.allowRef());
                return Optional.of(selection.allowRef());
            }
        });
        var pending = fixture.pending(actions, RunLimits.defaults());
        var result = actions.provider(pending, "provider");
        var terminal = actions.frame(result);
        assertThat(terminal.outcome().termination()).isEqualTo(RunTermination.MODEL_FAILURE);
        assertThat(terminal.outcome().reasonCode()).isEqualTo("model.invalid-message-role");
        assertThat(fixture.store.receipts).containsKey(pending.runId() + "/provider/provider:result");
        assertThat(actions.provider(pending, "provider")).isEqualTo(result);
        assertThat(fixture.model.requests()).hasSize(1);
    }

    @Test
    void stopRetainsReportedUsageBeyondBudgetWithoutAdoptingFinalAnswer() {
        var usage = ModelUsage.tokens(3, 11);
        var response = new ModelResponse(AgentMessage.assistant(MessageId.of("answer"), "unadopted", List.of()),
                Optional.of("provider-original"), ModelResponseStatus.COMPLETE, "stop", usage, Map.of());
        var fixture = new Fixture(response);
        var limits = RunLimits.builder().maxOutputTokens(10).build();
        var actions = fixture.actions(DurableAgentManagedRuntime.PREVIEW);
        var pending = fixture.pending(actions, limits);
        var observed = actions.frame(pending).withProviderResponse(AgentObservationCodec.encodeResponse(response));
        var stopped = fixture.bridge().stopAdoption(observed, "release.execution-revoked");
        var retained = DurableAgentStateCodec.decode(stopped.agentState(), limits);
        assertThat(retained.usage()).isEqualTo(usage);
        assertThat(stopped.outcome().termination()).isEqualTo(RunTermination.REJECTED);
        assertThat(stopped.outcome().reasonCode()).isEqualTo("release.execution-revoked");
        assertThat(retained.messages()).noneMatch(message -> message.id().equals(MessageId.of("answer")));
        assertThat(fixture.model.requests()).isEmpty();
    }

    @Test
    void stopDoesNotRewriteAlreadyTerminalOutcome() {
        var fixture = new Fixture(ModelResponse.completed(AgentMessage.user(MessageId.of("invalid"), "wrong role")));
        var actions = fixture.actions(DurableAgentManagedRuntime.PREVIEW);
        var result = actions.provider(fixture.pending(actions, RunLimits.defaults()), "provider");
        DurableAgentFrame terminal = actions.frame(result);
        assertThat(terminal.done()).isTrue();
        assertThat(fixture.bridge().stopAdoption(terminal, "budget.duration")).isSameAs(terminal);
        assertThat(terminal.outcome().termination()).isEqualTo(RunTermination.MODEL_FAILURE);
    }

    private static final class Fixture {
        final TestEvidenceStore store = new TestEvidenceStore();
        final ScriptedModel model;
        final DurableAgentDeployment deployment;

        Fixture(ModelResponse response) {
            model = new ScriptedModel("model").enqueue(response);
            var agent = Agent.builder().id("stop-regression").version("1").instructions("Answer").model(model).build();
            deployment = new DurableAgentDeployment(agent, AgentHarness.builder().clock(CLOCK).build(), "0".repeat(64),
                    List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(),
                    new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
        }

        DurableAgentProcessActions actions(DurableAgentManagedRuntime managed) {
            return new DurableAgentProcessActions(digest -> Optional.of(deployment), store, CLOCK, managed);
        }

        DurableAgentContinuation pending(DurableAgentProcessActions actions, RunLimits limits) {
            var initial = actions.initial(DurableAgentProcess.initialFrame(deployment, AgentRequest.text("go").withLimits(limits),
                    RunId.of(UUID.randomUUID().toString()), NOW));
            return actions.materialize(initial, "materialize");
        }

        DurableAgentActionBridge bridge() {
            return new DurableAgentActionBridge(digest -> Optional.of(deployment), CLOCK);
        }
    }
}
