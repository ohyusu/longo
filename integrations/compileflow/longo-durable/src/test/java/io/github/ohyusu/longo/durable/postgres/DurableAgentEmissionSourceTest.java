package io.github.ohyusu.longo.durable.postgres;

import static org.assertj.core.api.Assertions.*;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.evidence.TestEvidenceStore;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class DurableAgentEmissionSourceTest {
    private static final Instant NOW = Instant.parse("2026-10-28T00:00:00Z");
    private static final UUID PROCESS = UUID.fromString("00000000-0000-0000-0000-000000000007");

    @Test
    void legacyGraphPreservesAcceptedPrefixAndDoesNotOptIntoEarlySeal() {
        Fixture f = new Fixture();
        var before = List.of(legacy(f.initial));
        var after = List.of(legacy(f.done));
        assertThat(f.emit(before, after, Map.of())).hasSize(1);
        assertThat(f.seal(before, after, Map.of())).isFalse();
        assertThat(f.emit(after, after, Map.of("result", f.done))).isEmpty();
        assertThat(f.seal(after, after, Map.of("result", f.done))).isFalse();
        assertThatThrownBy(() -> f.emit(List.of(legacy(f.initial), legacy(f.initial)), after, Map.of()))
                .hasMessageContaining("single root frontier");
    }

    @Test
    void identicalInitializationCopiesAndOwnerAssignmentDoNotPublish() {
        Fixture f = new Fixture();
        var input = List.of(marked(false, f.initial));
        var split = List.of(marked(false, f.initial), marked(false, f.initial));
        var owned = List.of(marked(false, f.initial), marked(true, f.initial));
        assertThat(f.emit(input, split, Map.of())).isEmpty();
        assertThat(f.seal(input, split, Map.of())).isFalse();
        assertThat(f.emit(split, owned, Map.of())).isEmpty();
        assertThat(f.seal(split, owned, Map.of())).isFalse();
    }

    @Test
    void uniqueForegroundPublishesConfirmedDoneWithoutWaitingForSideBranch() {
        Fixture f = new Fixture();
        var before = List.of(marked(false, f.initial), marked(true, f.initial));
        var after = List.of(marked(true, f.done), marked(false, f.provider));
        var emissions = f.emit(before, after, Map.of());
        assertThat(emissions).hasSize(1);
        var fact = JsonMapper.builder().build().readTree(emissions.get(0).payload().payload());
        assertThat(fact.path("sourceFrame").asString()).isEqualTo(f.done.frameRef());
        assertThat(fact.path("runId").asString()).isEqualTo(f.done.runId());
        assertThat(fact.path("outcome").path("terminal").asBoolean()).isTrue();
        assertThat(fact.path("messages").size()).isEqualTo(1);
        assertThat(f.seal(before, after, Map.of())).isTrue();
        assertThat(f.store.receipts).containsKey(f.done.runId() + (f.providerResult.done()
                ? "/provider/provider:result" : "/final/finalization:result"));
        assertThat(f.model.requests()).hasSize(1);
    }

    @Test
    void sideCompletionAndJoinedTerminalOutputCannotRepublishForeground() {
        Fixture f = new Fixture();
        var sealed = List.of(marked(true, f.done), marked(false, f.initial));
        var sideAdvanced = List.of(marked(false, f.provider), marked(true, f.done));
        var joined = List.of(marked(true, f.done));
        int documents = f.store.content.size();
        int receipts = f.store.receipts.size();
        assertThat(f.emit(sealed, sideAdvanced, Map.of())).isEmpty();
        assertThat(f.seal(sealed, sideAdvanced, Map.of())).isTrue();
        assertThat(f.emit(sideAdvanced, joined, Map.of())).isEmpty();
        assertThat(f.emit(joined, joined, Map.of("result", f.done))).isEmpty();
        assertThat(f.seal(joined, joined, Map.of("result", f.done))).isTrue();
        assertThat(f.store.content).hasSize(documents);
        assertThat(f.store.receipts).hasSize(receipts);
    }

    @Test
    void nativeTerminalOutputCarriesLastAdvanceWhenWorkerRepeatsItsOldRoots() {
        Fixture f = new Fixture();
        var oldRoots = List.of(marked(false, f.initial), marked(true, f.provider));
        // DurableTurnWorker uses oldRoots as nextRoots for SucceededTurn; result carries the last advance.
        var emissions = f.emit(oldRoots, oldRoots, Map.of("result", f.done));
        assertThat(emissions).hasSize(1);
        assertThat(JsonMapper.builder().build().readTree(emissions.get(0).payload().payload())
                .path("sourceFrame").asString()).isEqualTo(f.done.frameRef());
        assertThat(f.seal(oldRoots, oldRoots, Map.of("result", f.done))).isTrue();
        var sealed = List.of(marked(true, f.done));
        assertThat(f.emit(sealed, sealed, Map.of("result", f.done))).isEmpty();
    }

    @Test
    void twoOwnersRejectEvenWhenBothCarryTheSameExactContinuation() {
        Fixture f = new Fixture();
        f.reject(List.of(marked(true, f.initial)),
                List.of(marked(true, f.done), marked(true, f.done)), Map.of(), "exactly one foreground owner");
    }

    @Test
    void unassignedCopiesMustHaveTheSameFullCheckpointAndCannotAdvance() {
        Fixture f = new Fixture();
        var routeChanged = new DurableAgentContinuation(f.initial.runId(), f.initial.frameRef(),
                DurableAgentContinuation.Route.PROVIDER, f.initial.recoveryPlan(), Map.of());
        f.reject(List.of(marked(false, f.initial)),
                List.of(marked(false, f.initial), marked(false, routeChanged)), Map.of(), "identical publication baseline");
        f.reject(List.of(marked(false, f.initial)), List.of(marked(false, f.provider)), Map.of(),
                "cannot change its publication baseline");
        assertThat(f.seal(List.of(marked(false, f.done)), List.of(marked(false, f.done)), Map.of())).isFalse();
    }

    @Test
    void foregroundOwnershipCannotDisappearAfterAssignment() {
        Fixture f = new Fixture();
        var owned = List.of(marked(true, f.initial));
        f.reject(owned, List.of(marked(false, f.initial)), Map.of(), "cannot lose its foreground owner");
        f.reject(owned, List.of(legacy(f.initial)), Map.of(), "cannot lose its foreground owner");
    }

    @Test
    void malformedOrMixedMarkersFailClosed() {
        Fixture f = new Fixture();
        var old = List.of(marked(false, f.initial));
        f.reject(old, List.of(Map.of("publicationOwner", "true", "continuation", f.initial)), Map.of(),
                "typed marker and continuation");
        f.reject(old, List.of(marked(true, f.initial), legacy(f.initial)), Map.of(),
                "typed marker and continuation");
        f.reject(old, List.of(Map.of("publicationOwner", true)), Map.of(), "typed marker and continuation");
    }

    @Test
    void doneRouteAloneCannotSealAnActiveFrameAndTerminalFrameRequiresDoneRoute() {
        Fixture f = new Fixture();
        var forgedDone = new DurableAgentContinuation(f.initial.runId(), f.initial.frameRef(),
                DurableAgentContinuation.Route.DONE, f.initial.recoveryPlan(), Map.of());
        f.reject(List.of(marked(true, f.initial)), List.of(marked(true, forgedDone)), Map.of(),
                "DONE route and terminal frame disagree");
        var forgedActive = new DurableAgentContinuation(f.done.runId(), f.done.frameRef(),
                DurableAgentContinuation.Route.STEP, f.done.recoveryPlan(), Map.of());
        f.reject(List.of(marked(true, f.initial)), List.of(marked(true, forgedActive)), Map.of(),
                "DONE route and terminal frame disagree");
    }

    @Test
    void terminalOutputCannotChooseAStaleOrDifferentBranchResult() {
        Fixture f = new Fixture();
        var sealed = List.of(marked(true, f.done), marked(false, f.initial));
        f.reject(sealed, sealed, Map.of("result", f.initial), "Terminal result differs");
        f.reject(sealed, sealed, Map.of("result", "DONE"), "Terminal result differs");
        var changedState = new LinkedHashMap<>(f.actions.frame(f.done).agentState());
        changedState.put("lateFact", "replaced");
        var changedDone = f.checkpoint(f.actions.frame(f.done).withState(changedState), f.done);
        f.reject(sealed, sealed, Map.of("result", changedDone), "Terminal result differs");
        var active = List.of(marked(true, f.initial));
        f.reject(active, active, Map.of("result", f.initial), "Terminal result differs");
    }

    @Test
    void sealedForegroundCannotChangeEvenToAnotherTerminalFrame() {
        Fixture f = new Fixture();
        var state = new LinkedHashMap<>(f.actions.frame(f.done).agentState());
        state.put("lateFact", "not-part-of-accepted-result");
        var late = f.checkpoint(f.actions.frame(f.done).withState(state), f.done);
        f.reject(List.of(marked(true, f.done)), List.of(marked(true, late)), Map.of(),
                "Sealed foreground continuation is immutable");
    }

    @Test
    void rewrittenAcceptedPrefixCannotPublishOrSeal() {
        Fixture f = new Fixture();
        var state = new LinkedHashMap<>(f.actions.frame(f.done).agentState());
        state.put("messages", List.of(Map.of("id", "rewritten")));
        var rewrite = f.checkpoint(f.actions.frame(f.done).withState(state), f.done);
        f.reject(List.of(marked(true, f.initial)), List.of(marked(true, rewrite)), Map.of(),
                "cannot rewrite their prior prefix");
    }

    @Test
    void allMarkedFrontiersMustBelongToTheOriginalRun() {
        Fixture f = new Fixture();
        var other = new DurableAgentContinuation(UUID.randomUUID().toString(), f.initial.frameRef(),
                f.initial.route(), f.initial.recoveryPlan(), Map.of());
        f.reject(List.of(marked(true, f.initial)), List.of(marked(true, f.done), marked(false, other)),
                Map.of(), "another Run");
    }

    @Test
    void referencedFrameMustMatchRunAndRemainReadableBeforeASealCanBeProduced() {
        Fixture f = new Fixture();
        var wrong = new DurableAgentContinuation(f.initial.runId(), "a".repeat(64),
                DurableAgentContinuation.Route.DONE, f.done.recoveryPlan(), Map.of());
        f.reject(List.of(marked(true, f.initial)), List.of(marked(true, wrong)), Map.of(), "Missing evidence");
    }

    @Test
    void unrelatedProcessesRemainUnpublished() {
        var source = new DurableAgentEmissionSource(new TestEvidenceStore());
        ProcessRunId run = ProcessRunId.random();
        var state = List.<Map<String, Object>>of(Map.of("ordinary", 1));
        assertThat(source.deriveEmissions(run, PROCESS, state, state, Map.of())).isEmpty();
        assertThat(source.shouldSealEmissions(run, PROCESS, state, state, Map.of())).isFalse();
    }

    private static Map<String, Object> marked(boolean owner, DurableAgentContinuation continuation) {
        return Map.of("publicationOwner", owner, "continuation", continuation);
    }

    private static Map<String, Object> legacy(DurableAgentContinuation continuation) {
        return Map.of("continuation", continuation);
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
        final DurableAgentProcessActions actions = new DurableAgentProcessActions(digest -> Optional.of(deployment),
                store, Clock.fixed(NOW, ZoneOffset.UTC));
        final DurableAgentContinuation initial = actions.initial(DurableAgentProcess.initialFrame(deployment,
                AgentRequest.text("go"), RunId.of(UUID.randomUUID().toString()), NOW));
        final DurableAgentContinuation provider = actions.materialize(initial, "materialize");
        final DurableAgentContinuation providerResult = actions.provider(provider, "provider");
        final DurableAgentContinuation done = providerResult.done() ? providerResult
                : actions.finalization(providerResult, "final");
        final DurableAgentEmissionSource source = new DurableAgentEmissionSource(store);
        final ProcessRunId run = new ProcessRunId(initial.runId());

        Fixture() {
            assertThat(done.done()).isTrue();
            assertThat(actions.frame(done).done()).isTrue();
        }

        DurableAgentContinuation checkpoint(DurableAgentFrame frame, DurableAgentContinuation basis) {
            return new DurableAgentContinuation(frame.agentRunId(), new EvidenceDocuments(store).save(frame),
                    basis.route(), basis.recoveryPlan(), Map.of());
        }

        List<DurableStore.Emission> emit(List<Map<String, Object>> before, List<Map<String, Object>> after,
                Map<String, Object> terminal) {
            return source.deriveEmissions(run, PROCESS, before, after, terminal);
        }

        boolean seal(List<Map<String, Object>> before, List<Map<String, Object>> after, Map<String, Object> terminal) {
            return source.shouldSealEmissions(run, PROCESS, before, after, terminal);
        }

        void reject(List<Map<String, Object>> before, List<Map<String, Object>> after,
                Map<String, Object> terminal, String message) {
            assertThatThrownBy(() -> emit(before, after, terminal)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(message);
            assertThatThrownBy(() -> seal(before, after, terminal)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(message);
        }
    }
}
