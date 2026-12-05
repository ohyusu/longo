package io.github.ohyusu.longo.durable.runtime;

import static org.junit.jupiter.api.Assertions.*;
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
import io.github.ohyusu.longo.durable.protocol.*;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;

final class DurableResultSelectionScopeTest {
    static final Instant NOW=Instant.parse("2026-10-29T00:00:00Z");
    static final String PLAIN="00000000-0000-0000-0000-000000000001";
    static final String SELECTED="00000000-0000-0000-0000-000000000002";

    @Test void sharedRuntimeKeepsSourceFreeRunOnStandardReceiptsAndUsesOriginalInputForCapability(){
        var f=new Fixture();var managed=new ScopedRuntime(f.store);var actions=f.actions(managed,NOW);
        var initial=f.initial(actions,PLAIN);var original=actions.frame(initial);
        var provider=actions.materialize(initial,"materialize");
        assertEquals(List.of(original),managed.queried);
        assertTrue(f.store.receipt(PLAIN,"materialize","materialize:result",initial.frameRef()).isPresent());
        var providerInput=actions.frame(provider);var done=actions.provider(provider,"provider");
        assertTrue(done.done());assertEquals(List.of(original,providerInput),managed.queried);
        assertEquals(0,managed.selections);assertEquals(1,f.model.requests().size());
    }
    @Test void standardReceiptReplayAndRawObservationReconcileNeverCallSelection(){
        var f=new Fixture();var managed=new ScopedRuntime(f.store);var actions=f.actions(managed,NOW);
        var provider=actions.materialize(f.initial(actions,PLAIN),"materialize");var done=actions.provider(provider,"provider");
        var restarted=f.actions(managed,NOW.plusSeconds(3600));
        assertEquals(done,restarted.provider(provider,"provider"));
        assertEquals(new EffectReconcileOutcome.ConfirmedResult<>(done),restarted.reconcileProvider(provider,"provider"));
        f.store.receipts.remove(PLAIN+"/provider/provider:result");
        assertEquals(new EffectReconcileOutcome.ConfirmedResult<>(done),restarted.reconcileProvider(provider,"provider"));
        assertEquals(0,managed.selections);assertEquals(1,f.model.requests().size());
        assertTrue(f.store.receipt(PLAIN,"provider","provider:result",provider.frameRef()).isPresent());
    }
    @Test void sameRuntimeStillSelectsEnabledRunAndReplaysItsOriginalWinner(){
        var f=new Fixture();var managed=new ScopedRuntime(f.store);var actions=f.actions(managed,NOW);
        var plain=actions.materialize(f.initial(actions,PLAIN),"plain-materialize");
        assertNotNull(plain);assertEquals(0,managed.selections);
        var provider=actions.materialize(f.initial(actions,SELECTED),"materialize");var done=actions.provider(provider,"provider");
        assertEquals(2,managed.selections);assertEquals(List.of("materialize","provider"),managed.selectedOperations);
        assertEquals(done,f.actions(managed,NOW.plusSeconds(3600)).provider(provider,"provider"));
        assertEquals(2,managed.selections);assertEquals(1,f.model.requests().size());
    }
    @Test void defaultRuntimeKeepsEachRunOnItsStandardReceiptPath() {
        var f = new Fixture();
        var actions = f.actions(DurableAgentManagedRuntime.PREVIEW, NOW);
        for (String runId : List.of(PLAIN, SELECTED)) {
            var initial = f.initial(actions, runId);
            var provider = actions.materialize(initial, "materialize");
            assertTrue(f.store.receipt(runId, "materialize", "materialize:result", initial.frameRef()).isPresent());
            assertEquals(provider, actions.materialize(initial, "materialize"));
        }
        assertTrue(f.model.requests().isEmpty());
    }

    @Test void incompleteStopCandidatesCannotEnterResultSelection() {
        var f = new Fixture();
        var actions = f.actions(DurableAgentManagedRuntime.PREVIEW, NOW);
        var input = f.initial(actions, PLAIN);
        var incomplete = Map.of(
                "release.execution-revoked", input.frameRef(),
                "release.review-expired", input.frameRef(),
                "release.review-not-yet-valid", input.frameRef(),
                "budget.duration", input.frameRef());
        assertThrows(IllegalArgumentException.class, () -> new DurableAgentManagedRuntime.ResultSelection(
                input, "materialize", "materialize", input.frameRef(), actions.frame(input),
                input.frameRef(), incomplete, null));
    }
    static class RecordingRuntime implements DurableAgentManagedRuntime {
        final TestEvidenceStore store;int selections;final List<String> selectedOperations=new ArrayList<>();
        RecordingRuntime(TestEvidenceStore store){this.store=store;}
        public boolean resultSelectionEnabled(DurableAgentFrame originalInput){return true;}
        public Optional<String> selectResult(ResultSelection selection){
            selections++;selectedOperations.add(selection.operation());
            assertEquals(selection.observationRef(),store.receipt(selection.input().runId(),selection.effectId(),selection.operation(),selection.input().frameRef()).orElseThrow());
            store.confirm(selection.input().runId(),selection.effectId(),selection.operation()+":result",selection.input().frameRef(),selection.allowRef());
            return Optional.of(selection.allowRef());
        }
        public void verifyResult(DurableAgentContinuation input,String effect,String operation,String result){
            assertEquals(result,store.receipt(input.runId(),effect,operation+":result",input.frameRef()).orElseThrow());
        }
    }
    static final class ScopedRuntime extends RecordingRuntime {
        final List<DurableAgentFrame> queried=new ArrayList<>();
        ScopedRuntime(TestEvidenceStore store){super(store);}
        public boolean resultSelectionEnabled(DurableAgentFrame original){queried.add(original);return SELECTED.equals(original.agentRunId());}
        public Optional<String> selectResult(ResultSelection selection){
            assertEquals(SELECTED,selection.input().runId(),"Shared capability must not select a source-free original Run");
            return super.selectResult(selection);
        }
    }
    static final class Fixture {
        final TestEvidenceStore store=new TestEvidenceStore();
        final ScriptedModel model=new ScriptedModel("model").enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("answer"),"done",List.of())));
        final Agent agent=Agent.builder().id("selection-scope").version("1").instructions("Answer").model(model).build();
        final DurableAgentDeployment deployment=new DurableAgentDeployment(agent,AgentHarness.builder().clock(Clock.fixed(NOW,ZoneOffset.UTC)).build(),"0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent,"a".repeat(64))),List.of(),new DurableAgentHostPolicy(Optional.empty(),Optional.empty(),"c".repeat(64)));
        DurableAgentProcessActions actions(DurableAgentManagedRuntime managed,Instant at){return new DurableAgentProcessActions(d->Optional.of(deployment),store,Clock.fixed(at,ZoneOffset.UTC),managed);}
        DurableAgentContinuation initial(DurableAgentProcessActions actions,String run){return actions.initial(DurableAgentProcess.initialFrame(deployment,AgentRequest.text("go"),RunId.of(run),NOW));}
    }
}
