package io.github.ohyusu.longo.durable.child;

import io.github.ohyusu.longo.api.*;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.runtime.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.durable.*;
import io.github.ohyusu.longo.durable.binding.*;
import io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority.*;
import io.github.ohyusu.longo.durable.context.ContextNativeTestScope;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.evidence.*;
import io.github.ohyusu.longo.durable.protocol.*;
import io.github.ohyusu.longo.durable.runtime.*;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.wait.WaitOutcome;
import io.github.ohyusu.longo.durable.effect.DurableWaitObservation;

import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class DurableChildCollectTest {
    static final Instant NOW=Instant.parse("2026-10-29T00:00:00Z");
    static final String PREPARE="00000000-0000-0000-0000-000000000031",ACCEPT="00000000-0000-0000-0000-000000000032";
    @Test void acceptedNativeWaitBecomesOriginalToolObservationAndNextProviderInputWithoutHandler(){
        var f=new Fixture();var input=f.toolInput();var prepared=ContextNativeTestScope.run(input.runId(),PREPARE,()->f.actions.prepareChildCollect(input,PREPARE));
        var metadata=WaitOutcome.COMPLETED;
        var next=ContextNativeTestScope.run(input.runId(),ACCEPT,()->f.actions.acceptChildCollect(input,prepared,wake(prepared),metadata,ACCEPT));
        assertThat(next.route()).isEqualTo("STEP");assertThat(f.authority.accepts).isEqualTo(1);assertThat(f.toolCalls).hasValue(0);
        assertThat(f.store.receipts).containsKeys(input.runId()+"/"+PREPARE+"/tool",input.runId()+"/"+PREPARE+"/tool:result",input.runId()+"/"+ACCEPT+"/child-collect-accept");
        assertThat(f.restart(NOW.plusSeconds(3600)).acceptChildCollect(input,prepared,null,null,ACCEPT)).isEqualTo(next);
        assertThat(f.authority.accepts).isEqualTo(1);
        var step=f.actions.materialize(next,"next-step");f.actions.provider(step,"next-provider");
        var tool=f.model.requests().get(1).messages().stream().filter(m->m.role()==MessageRole.TOOL).findFirst().orElseThrow();
        assertThat(tool.inResponseTo().orElseThrow().value()).isEqualTo("original-collect-call");
        assertThat(tool.toolResultPayload().orElseThrow().requireTextOnly()).isEqualTo("ORIGINAL_CHILD_DELIVERY");
    }
    @Test void negativePreparationIsFrozenBeforeChangedBindingAndOrdinaryToolKeepsOriginalRecovery(){
        var f=new Fixture();f.authority.collect=false;var input=f.toolInput();
        assertThat(ContextNativeTestScope.run(input.runId(),PREPARE,()->f.actions.prepareChildCollect(input,PREPARE))).isNull();
        f.authority.collect=true;assertThat(f.actions.prepareChildCollect(input,PREPARE)).isNull();assertThat(f.authority.prepares).isEqualTo(1);
        assertThat(f.actions.recovery(input)).isEqualTo(input.recoveryPlan());
        f.actions.tool(input,"ordinary-tool");assertThat(f.toolCalls).hasValue(1);assertThat(f.authority.accepts).isZero();
    }
    @Test void wrongPreparedOccurrenceIsRejectedBeforeAuthorityAndExpiryIgnoresStalePayload(){
        var f=new Fixture();var input=f.toolInput();var prepared=ContextNativeTestScope.run(input.runId(),PREPARE,()->f.actions.prepareChildCollect(input,PREPARE));
        var wrong=new CollectWake(1,input.runId(),input.frameRef(),ACCEPT,prepared.requestRef(),"f".repeat(64));
        assertThatThrownBy(()->ContextNativeTestScope.run(input.runId(),ACCEPT,()->f.actions.acceptChildCollect(input,prepared,wrong,WaitOutcome.COMPLETED,ACCEPT))).hasMessageContaining("another original");
        assertThat(f.authority.accepts).isZero();
        ContextNativeTestScope.run(input.runId(),ACCEPT,()->f.restart(NOW.plusSeconds(3600)).acceptChildCollect(input,prepared,wrong,WaitOutcome.TIMED_OUT,ACCEPT));
        assertThat(f.authority.acceptedWake).isNull();assertThat(f.authority.acceptedDeadline).isEqualTo(prepared.deadline());assertThat(f.toolCalls).hasValue(0);
    }
    @Test void missingCommittedWaitOutcomeCannotAdoptChildCollection(){
        var f=new Fixture();var input=f.toolInput();
        var prepared=ContextNativeTestScope.run(input.runId(),PREPARE,()->f.actions.prepareChildCollect(input,PREPARE));
        assertThatThrownBy(()->ContextNativeTestScope.run(input.runId(),ACCEPT,()->f.restart(NOW.plusSeconds(3600))
                .acceptChildCollect(input,prepared,wake(prepared),null,ACCEPT)))
                .hasMessageContaining("Committed Wait outcome is unavailable");
        assertThat(f.authority.accepts).isZero();assertThat(f.toolCalls).hasValue(0);
        assertThat(f.store.receipt(input.runId(),ACCEPT,"child-collect-accept",input.frameRef())).isEmpty();
    }
    @Test void originalCollectReceiptRecoversWithoutFreshWaitArgumentsOrAnotherControllerCall(){
        var f=new Fixture();var input=f.toolInput();
        var prepared=ContextNativeTestScope.run(input.runId(),PREPARE,()->f.actions.prepareChildCollect(input,PREPARE));
        var metadata=WaitOutcome.COMPLETED;
        var expected=ContextNativeTestScope.run(input.runId(),ACCEPT,()->f.actions.acceptChildCollect(input,prepared,wake(prepared),metadata,ACCEPT));
        var original=f.store.receipt(input.runId(),ACCEPT,"child-collect-accept",input.frameRef()).orElseThrow();
        // Controlled crash cut: only the original collect observation is retained, not the tool publication.
        f.store.receipts.remove(input.runId()+"/"+prepared.toolEffectId()+"/tool");
        f.store.receipts.remove(input.runId()+"/"+prepared.toolEffectId()+"/tool:result");
        assertThat(f.restart(NOW.plusSeconds(3600)).acceptChildCollect(input,prepared,null,null,ACCEPT)).isEqualTo(expected);
        assertThat(f.store.receipt(input.runId(),ACCEPT,"child-collect-accept",input.frameRef())).contains(original);
        assertThat(f.authority.accepts).isEqualTo(1);assertThat(f.toolCalls).hasValue(0);
    }
    @Test void retainedCollectObservationStillRequiresOriginalPreparationAndWaitIdentity(){
        for(boolean changedPreparation:List.of(false,true)){
            var f=new Fixture();var input=f.toolInput();
            var prepared=ContextNativeTestScope.run(input.runId(),PREPARE,()->f.actions.prepareChildCollect(input,PREPARE));
            var metadata=WaitOutcome.COMPLETED;
            ContextNativeTestScope.run(input.runId(),ACCEPT,()->f.actions.acceptChildCollect(input,prepared,wake(prepared),metadata,ACCEPT));
            var documents=new EvidenceDocuments(f.store);
            var original=documents.read(f.store.receipt(input.runId(),ACCEPT,"child-collect-accept",input.frameRef()).orElseThrow(),DurableAgentProcessActions.CollectObservation.class);
            var wrongPrepared=changedPreparation?new PreparedCollect(1,prepared.runId(),prepared.inputFrameRef(),prepared.toolEffectId(),prepared.requestRef().startsWith("0")?"1".repeat(64):"0".repeat(64),prepared.deadline()):prepared;
            var wrongMetadata=changedPreparation?original.waitObservation():new DurableWaitObservation(ACCEPT,WaitOutcome.COMPLETED,NOW);
            var changed=new DurableAgentProcessActions.CollectObservation(wrongPrepared,wrongMetadata,original.result(),original.deliveryCutRef(),original.observedAt());
            f.store.receipts.put(input.runId()+"/"+ACCEPT+"/child-collect-accept",new TestEvidenceStore.Receipt(input.frameRef(),documents.save(changed)));
            f.store.receipts.remove(input.runId()+"/"+prepared.toolEffectId()+"/tool:result");
            assertThatThrownBy(()->f.restart(NOW.plusSeconds(3600)).acceptChildCollect(input,prepared,null,null,ACCEPT))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining(changedPreparation?"preparation":"another prepared request");
            assertThat(f.authority.accepts).isEqualTo(1);assertThat(f.toolCalls).hasValue(0);
        }
    }
    @Test void ordinaryProviderFinalCarriesExactSuccessFrameAndRequiredWorkStopPreservesObservation(){
        var f=new Fixture();var selections=new ArrayList<DurableAgentManagedRuntime.ResultSelection>();
        var managed=new DurableAgentManagedRuntime(){
            public boolean resultSelectionEnabled(DurableAgentFrame originalInput){return true;}
            public Optional<String> selectResult(ResultSelection selection){
                selections.add(selection);String ref=selection.successFrameRef()==null?selection.allowRef():selection.stopRefs().get("child.work-unsettled");
                f.store.confirm(selection.input().runId(),selection.effectId(),selection.operation()+":result",selection.input().frameRef(),ref);return Optional.of(ref);
            }
        };
        var input=f.toolInput();var prepared=ContextNativeTestScope.run(input.runId(),PREPARE,()->f.actions.prepareChildCollect(input,PREPARE));
        var metadata=WaitOutcome.COMPLETED;
        var next=ContextNativeTestScope.run(input.runId(),ACCEPT,()->f.actions.acceptChildCollect(input,prepared,wake(prepared),metadata,ACCEPT));
        var actions=new DurableAgentProcessActions(d->Optional.of(f.deployment),f.store,Clock.fixed(NOW,ZoneOffset.UTC),managed);
        var step=actions.materialize(next,"after-collect-step");var stopped=actions.provider(step,"original-final-provider");
        assertThat(actions.frame(stopped).outcome().reasonCode()).isEqualTo("child.work-unsettled");
        var selected=selections.get(selections.size()-1);assertThat(selected.operation()).isEqualTo("provider");assertThat(selected.successFrameRef()).isNotNull();
        var document=new EvidenceDocuments(f.store);var candidate=document.read(selected.allowRef(),DurableAgentContinuation.class);
        assertThat(candidate.frameRef()).isEqualTo(selected.successFrameRef());assertThat(actions.frame(candidate).outcome().termination()).isEqualTo(RunTermination.COMPLETED);
        assertThat(document.read(selected.observationRef(),DurableAgentProcessActions.Observation.class).frame().providerResponse()).isNotEmpty();
        assertThat(f.deployment.hostPolicy().finalizationGate()).isEmpty();assertThat(f.model.requests()).hasSize(2);
    }
    @Test void actualCompiledGraphWaitReloadAcceptsCollectionWithoutBlockingHandler()throws Exception {
        var f=new Fixture();var input=f.toolInput();
        String xml;try(var stream=getClass().getClassLoader().getResourceAsStream(DurableManagedProcess.DEFINITION.resourcePath())){xml=new String(stream.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);}
        var model=com.alibaba.compileflow.engine.tbbpm.parser.TbbpmXmlParser.getInstance().parse(com.alibaba.compileflow.engine.core.source.FlowSource.of(DurableManagedProcess.DEFINITION.code(),xml.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        var machine=new com.alibaba.compileflow.durable.runtime.machine.DurableProcessCompiler().lower(new com.alibaba.compileflow.engine.tbbpm.semantic.TbbpmSemanticFrontend().compile(model));
        var program=new com.alibaba.compileflow.durable.runtime.program.DurableJavaProgramCompiler(com.alibaba.compileflow.engine.config.JavaDiagnosticsConfig.defaults()).compile(machine,getClass().getClassLoader());
        var serializer=new com.alibaba.compileflow.durable.runtime.codec.DurableValueSerializer(machine);
        var childActions=new DurableChildProcessActions(f.authority,f.store,Clock.fixed(NOW,ZoneOffset.UTC));
        f.authority.selection=new Selection(SelectionKind.CLOSED,null,"e".repeat(64));
        var childInitial=childActions.initial(new Origin(1,input.runId(),input.frameRef(),f.actions.frame(input).deadlineBound()));
        var branches=new DurableManagedProcessActions(Optional.empty(),Optional.of(childActions));
        var resolver=new com.alibaba.compileflow.engine.spi.ProcessComponentResolver(){public <T>T resolve(String name,Class<T> type){return type.cast(switch(name){case DurableManagedProcessActions.BEAN_NAME->branches;
            case DurableChildProcessActions.BEAN_NAME->childActions;case DurableAgentProcessActions.BEAN_NAME->f.actions;
            default->throw new AssertionError("Disabled bean "+name);});}};
        var execution=new com.alibaba.compileflow.durable.runtime.program.DurableExecutionContext(machine,
                com.alibaba.compileflow.durable.runtime.mapping.DurableValueMappings.compile(machine,getClass().getClassLoader(),com.alibaba.compileflow.engine.config.JavaDiagnosticsConfig.defaults()),
                new com.alibaba.compileflow.durable.runtime.action.DurableActionInvoker(resolver,
                com.alibaba.compileflow.engine.core.runtime.script.ScriptExecutorRegistry.from(List.of()),getClass().getClassLoader()),
                new DurableManagedWaitDescriptionProvider(new io.github.ohyusu.longo.durable.admission.DurableAgentWaitDescriptionProvider()),
                serializer);
        var continuation=com.alibaba.compileflow.durable.runtime.kernel.ContinuationSnapshot.start(DurableManagedProcess.input(input,f.actions.frame(input).deadlineBound(),Optional.empty(),Optional.of(childInitial)));
        var pending=new ArrayList<com.alibaba.compileflow.durable.runtime.kernel.OccurrenceResult>();
        var deliveredWaits=new HashMap<String,com.alibaba.compileflow.durable.runtime.kernel.OccurrenceResult>();var budget=com.alibaba.compileflow.durable.runtime.kernel.TurnBudget.defaults();
        long seq=1;boolean waited=false,reachedNext=false;
        for(int i=0;i<80;i++){
            var turn=program.advance(serializer.decode(serializer.encode(continuation)),List.copyOf(pending),budget,execution);var consumed=turn.consumedOccurrences();pending.removeIf(v->consumed.contains(v.occurrence()));continuation=turn.continuation();
            if(turn.outcome() instanceof com.alibaba.compileflow.durable.runtime.kernel.FrontierStepResult.EffectWaiting effect){
                String node=effect.effectRequest().elementId(),id=UUID.randomUUID().toString();
                var data=serializer.decodeEffectInput(node,serializer.encodeEffectInput(node,effect.effectRequest().input()));Map<String,Object> result;
                if(node.equals("childCollectAccept"))io.github.ohyusu.longo.durable.runtime.NativeWaitTestSupport.assertCommittedOutcome(data.get("waitOutcome"),deliveredWaits.get(DurableManagedProcess.COLLECT_WAIT_NODE));
                if(node.equals("materialize")){
                    var resumed=(DurableAgentContinuation)data.get("input");assertThat(resumed.route()).isEqualTo("STEP");
                    assertThat(new tools.jackson.databind.json.JsonMapper().writeValueAsString(f.actions.frame(resumed).agentState())).contains("ORIGINAL_CHILD_DELIVERY");reachedNext=true;break;
                }
                if(node.equals("childLoad"))result=Map.of("childController",ContextNativeTestScope.run(input.runId(),id,()->childActions.load((DurableChildContinuation)data.get("input"),id)));
                else if(node.equals("projectSession"))result=Map.of("continuation",data.get("input"));
                else if(node.equals("childCollectPrepare"))result=Map.of("childCollect",ContextNativeTestScope.run(input.runId(),id,()->f.actions.prepareChildCollect((DurableAgentContinuation)data.get("input"),id)));
                else if(node.equals("childCollectAccept"))result=Map.of("continuation",ContextNativeTestScope.run(input.runId(),id,()->f.actions.acceptChildCollect((DurableAgentContinuation)data.get("input"),(PreparedCollect)data.get("prepared"),(CollectWake)data.get("wake"),(WaitOutcome)data.get("waitOutcome"),id)));
                else throw new AssertionError("Unexpected native Effect "+node);
                pending.add(new com.alibaba.compileflow.durable.runtime.kernel.OccurrenceResult(new com.alibaba.compileflow.durable.runtime.kernel.OccurrenceKey(com.alibaba.compileflow.durable.runtime.kernel.BoundaryKind.EFFECT,UUID.fromString(id)),turn.frontierId(),new com.alibaba.compileflow.durable.runtime.kernel.BoundaryCompletion.EffectSucceeded(seq++,node,result)));
            }
            if(!continuation.hasRunnableFrontier(budget.maxActiveIterations())&&pending.isEmpty()){
                var waiting=continuation.frontiers().stream().filter(v->v.resumePoint().elementId().equals(DurableManagedProcess.COLLECT_WAIT_NODE)).findFirst().orElseThrow();
                assertThat(waited).isFalse();waited=true;var prepared=(PreparedCollect)waiting.variables().get("childCollect");
                var nativeWait=io.github.ohyusu.longo.durable.runtime.NativeWaitTestSupport.completedWait(waiting.frontierId(),seq++,DurableManagedProcess.COLLECT_WAIT_NODE,"childCollected",serializer.decodeWaitPayload(DurableManagedProcess.COLLECT_WAIT_NODE,serializer.encodeWaitPayload(DurableManagedProcess.COLLECT_WAIT_NODE,wake(prepared).processVariables())),NOW.plusSeconds(1));
                deliveredWaits.put(DurableManagedProcess.COLLECT_WAIT_NODE,nativeWait);pending.add(nativeWait);
            }
        }
        assertThat(waited).isTrue();assertThat(reachedNext).isTrue();assertThat(f.toolCalls).hasValue(0);assertThat(f.authority.accepts).isEqualTo(1);
    }
    @Test void collectObservationSurvivesAuthorityCommitBeforeActionReceipt(){
        var f=new Fixture();var input=f.toolInput();
        var prepared=ContextNativeTestScope.run(input.runId(),PREPARE,()->f.actions.prepareChildCollect(input,PREPARE));
        f.authority.failAfterAccept=true;
        assertThatThrownBy(()->ContextNativeTestScope.run(input.runId(),ACCEPT,()->f.actions.acceptChildCollect(input,prepared,wake(prepared),WaitOutcome.COMPLETED,ACCEPT)))
                .hasMessageContaining("after collect receipt");
        var original=f.authority.observation;
        f.authority.failAfterAccept=false;
        ContextNativeTestScope.run(input.runId(),ACCEPT,()->f.restart(NOW.plusSeconds(3600)).acceptChildCollect(input,prepared,null,null,ACCEPT));
        assertThat(f.authority.observation).isEqualTo(original);
        assertThat(f.authority.observation.observedAt()).isEqualTo(NOW);
        assertThat(f.authority.acceptedWake).isEqualTo(wake(prepared));
    }
    static CollectWake wake(PreparedCollect p){return new CollectWake(1,p.runId(),p.inputFrameRef(),p.toolEffectId(),p.requestRef(),"f".repeat(64));}
    static class Authority extends DurableChildProcessActionsTest.FakeAuthority {
        boolean collect=true,failAfterAccept;DurableWaitObservation observation;int prepares,accepts;CollectWake acceptedWake;Instant acceptedDeadline;
        public CollectChoice prepareCollect(DurableAgentContinuation input,DurableAgentFrame frame,DurableEffectContext effect){prepares++;return new CollectChoice(collect?new PreparedCollect(1,input.runId(),input.frameRef(),effect.effectId(),"e".repeat(64),NOW.plusSeconds(30)):null);}
        public Collected acceptCollect(PreparedCollect p,DurableWaitObservation metadata,CollectWake wake,DurableEffectContext effect){accepts++;acceptedWake=wake;acceptedDeadline=effect.deadline();observation=metadata;
            if(failAfterAccept)throw new IllegalStateException("after collect receipt");
            return new Collected(metadata.outcome()==WaitOutcome.TIMED_OUT?ToolResult.failure("child.deadline","Original collection expired"):ToolResult.success("ORIGINAL_CHILD_DELIVERY"),"d".repeat(64),metadata.observedAt());}
    }
    static final class Fixture {
        final TestEvidenceStore store=new TestEvidenceStore();final AtomicInteger toolCalls=new AtomicInteger();final Authority authority=new Authority();
        final ScriptedModel model=new ScriptedModel("collect-model").enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("proposal"),"",
                List.of(new ToolCall(ToolCallId.of("original-collect-call"),"trusted_collect","{}")))))
                .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("answer"),"final",List.of())));
        final DurableAgentDeployment deployment;final DurableAgentManagedRuntime managed;final DurableAgentProcessActions actions;
        Fixture(){
            var tool=Tool.builder("trusted_collect").effect(EffectKind.READ_ONLY).description("original trusted binding").inputSchema("{\"type\":\"object\"}")
                    .synchronous((input,context)->{throw new AssertionError("ordinary handler must be owned by its Durable binding");}).build();
            var agent=Agent.builder().id("collect-agent").version("1").instructions("collect").model(model).tool(tool).build();
            var binding=DurableToolBinding.manual(new ResolvedTool(ContributionIdentity.of("harness.agent:"+agent.id().value(),agent.version()),tool),"b".repeat(64),
                    (input,context)->{toolCalls.incrementAndGet();return ToolResult.success("ORDINARY");});
            deployment=new DurableAgentDeployment(agent,AgentHarness.builder().clock(Clock.fixed(NOW,ZoneOffset.UTC)).build(),"a".repeat(64),
                    List.of(DurableModelBinding.agentDefault(agent,"c".repeat(64))),List.of(binding),new DurableAgentHostPolicy(Optional.empty(),Optional.empty(),"d".repeat(64)));
            managed=new DurableAgentManagedRuntime(){public Optional<DurableChildControllerAuthority> childController(){return Optional.of(authority);}};actions=restart(NOW);
        }
        DurableAgentProcessActions restart(Instant at){return new DurableAgentProcessActions(d->Optional.of(deployment),store,Clock.fixed(at,ZoneOffset.UTC),managed);}
        DurableAgentContinuation toolInput(){var input=actions.initial(DurableAgentProcess.initialFrame(deployment,AgentRequest.text("go"),RunId.of(UUID.randomUUID().toString()),NOW));return actions.provider(actions.materialize(input,"step"),"provider");}
    }
}
