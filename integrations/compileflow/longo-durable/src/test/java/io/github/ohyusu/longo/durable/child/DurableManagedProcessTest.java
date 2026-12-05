package io.github.ohyusu.longo.durable.child;

import io.github.ohyusu.longo.durable.runtime.DurableManagedProcess;
import io.github.ohyusu.longo.durable.runtime.DurableManagedProcessActions;
import io.github.ohyusu.longo.durable.runtime.DurableManagedWaitDescriptionProvider;
import io.github.ohyusu.longo.durable.admission.DurableAgentWaitDescriptionProvider;
import io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority.*;
import io.github.ohyusu.longo.durable.context.*;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.evidence.TestEvidenceStore;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import com.alibaba.compileflow.durable.api.wait.WaitOutcome;
import io.github.ohyusu.longo.durable.effect.DurableWaitObservation;
import com.alibaba.compileflow.durable.runtime.action.DurableActionInvoker;
import com.alibaba.compileflow.durable.runtime.codec.DurableValueSerializer;
import com.alibaba.compileflow.durable.runtime.kernel.*;
import com.alibaba.compileflow.durable.runtime.machine.*;
import com.alibaba.compileflow.durable.runtime.program.*;
import com.alibaba.compileflow.engine.config.JavaDiagnosticsConfig;
import com.alibaba.compileflow.engine.core.runtime.script.ScriptExecutorRegistry;
import com.alibaba.compileflow.engine.core.semantic.plan.ActionInvocation;
import com.alibaba.compileflow.engine.core.semantic.plan.ActionPlan;
import com.alibaba.compileflow.engine.core.semantic.plan.ProcessSemanticPlan;
import com.alibaba.compileflow.engine.core.source.FlowSource;
import com.alibaba.compileflow.engine.spi.ProcessComponentResolver;
import com.alibaba.compileflow.engine.tbbpm.parser.TbbpmXmlParser;
import com.alibaba.compileflow.engine.tbbpm.semantic.TbbpmSemanticFrontend;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class DurableManagedProcessTest {
    static final String RUN=DurableChildProcessActionsTest.RUN;
    static final Instant NOW=DurableChildProcessActionsTest.NOW;
    static String source()throws Exception{try(var in=DurableManagedProcessTest.class.getClassLoader().getResourceAsStream(DurableManagedProcess.DEFINITION.resourcePath())){return new String(Objects.requireNonNull(in).readAllBytes(),StandardCharsets.UTF_8);}}
    @Test void fixedGraphLowersToThreeBranchesWithOriginalEffectsAndWaits()throws Exception{
        var semantics=semantics();var machine=new DurableProcessCompiler().lower(semantics);new DurableValueSerializer(machine);
        for(var node:List.of("childLoad","childRead","childRecord","childAcceptWake"))assertThat(machine.requireStep(node)).isInstanceOf(DurableMachinePlan.Step.Effect.class);
        var childRead=(ActionPlan)semantics.requireNode("childRead").operation();
        assertThat(childRead.invocation()).isEqualTo(new ActionInvocation.Bean(
                DurableChildProcessActions.BEAN_NAME,DurableChildProcessActions.class.getName(),"dispatch"));
        assertThat(childRead.effectPolicy().reconcileAction().invocation()).isEqualTo(new ActionInvocation.Bean(
                DurableChildProcessActions.BEAN_NAME,DurableChildProcessActions.class.getName(),"reconcileDispatch"));
        assertThat(machine.requireStep(DurableManagedProcess.CHILD_WAIT_NODE)).isInstanceOf(DurableMachinePlan.Step.Await.class);
        assertThat(source()).contains("managedBranches.enabledMask()==1","managedBranches.enabledMask()==2","method=\"foregroundOwner\"");
    }
    @Test void noControllersUseThePlainGraphInsteadOfAnotherManagedShape(){
        assertThatThrownBy(()->new DurableManagedProcess.Branches(1,RUN,"a".repeat(64),NOW,0,null,null))
                .isInstanceOf(IllegalArgumentException.class);
    }
    @Test void contextOnlyWaitSurvivesCompiledReloadWithoutChildAuthority()throws Exception{run(1);}
    @Test void childOnlyWaitSurvivesActualCompiledReloadAndForegroundWaitsAtJoin()throws Exception{run(2);}
    @Test void contextAndChildWaitsKeepSeparateStateAndBothMustJoin()throws Exception{run(3);}
    @Test void originAndEnabledMaskAreExactBeforeFork(){
        var store=new TestEvidenceStore();var authority=new DurableChildProcessActionsTest.FakeAuthority();
        var child=new DurableChildProcessActions(authority,store,Clock.fixed(NOW,ZoneOffset.UTC));
        var foreground=new DurableAgentContinuation(RUN,"a".repeat(64),"DONE",EffectRecoveryPlan.manual(),Map.of());
        var original=child.initial(new Origin(1,RUN,"b".repeat(64),NOW.plusSeconds(90)));
        var input=DurableManagedProcess.input(foreground,NOW.plusSeconds(90),Optional.empty(),Optional.of(original));
        assertThatThrownBy(()->new DurableManagedProcessActions(Optional.empty(),Optional.of(child)).initialize(foreground,
                (DurableManagedProcess.Branches)input.get("managedBranches"),null,original)).hasMessageContaining("origin changed");
        assertThatThrownBy(()->new DurableManagedProcess.Branches(1,RUN,"a".repeat(64),NOW,1,"b".repeat(64),"c".repeat(64))).hasMessageContaining("Disabled");
    }
    private static ProcessSemanticPlan semantics()throws Exception{
        var model=TbbpmXmlParser.getInstance().parse(FlowSource.of(DurableManagedProcess.DEFINITION.code(),source().getBytes(StandardCharsets.UTF_8)));
        return new TbbpmSemanticFrontend().compile(model);
    }
    private static DurableMachinePlan machine()throws Exception{
        return new DurableProcessCompiler().lower(semantics());
    }
    private void run(int mask)throws Exception{
        var machine=machine();var program=new DurableJavaProgramCompiler(JavaDiagnosticsConfig.defaults()).compile(machine,getClass().getClassLoader());
        var serializer=new DurableValueSerializer(machine);var store=new TestEvidenceStore();
        var childAuthority=new DurableChildProcessActionsTest.FakeAuthority();childAuthority.selection=new Selection(SelectionKind.WAIT,null,null);
        var child=new DurableChildProcessActions(childAuthority,store,Clock.fixed(NOW,ZoneOffset.UTC));var contextAuthority=new ContextAuthority();
        var context=new DurableContextProcessActions(contextAuthority,store,Clock.fixed(NOW,ZoneOffset.UTC));
        var managed=new DurableManagedProcessActions((mask&1)!=0?Optional.of(context):Optional.empty(),(mask&2)!=0?Optional.of(child):Optional.empty());
        var resolver=new ProcessComponentResolver(){public <T>T resolve(String name,Class<T> type){return type.cast(switch(name){
            case DurableManagedProcessActions.BEAN_NAME->managed;case DurableChildProcessActions.BEAN_NAME->{
                if((mask&2)==0)throw new AssertionError("Disabled Child bean");yield child;}
            case DurableContextProcessActions.BEAN_NAME->{if((mask&1)==0)throw new AssertionError("Disabled Context bean");yield context;}default->throw new AssertionError("Unexpected bean "+name);});}};
        var waits=new DurableManagedWaitDescriptionProvider(new DurableAgentWaitDescriptionProvider());
        var execution=new DurableExecutionContext(machine,
                com.alibaba.compileflow.durable.runtime.mapping.DurableValueMappings.compile(machine,getClass().getClassLoader(),com.alibaba.compileflow.engine.config.JavaDiagnosticsConfig.defaults()),
                new DurableActionInvoker(resolver,ScriptExecutorRegistry.from(List.of()),getClass().getClassLoader()),
                waits,
                serializer);
        var foreground=new DurableAgentContinuation(RUN,"a".repeat(64),"DONE",EffectRecoveryPlan.manual(),Map.of());
        var childInitial=child.initial(new Origin(1,RUN,foreground.frameRef(),NOW.plusSeconds(90)));
        var contextInitial=context.initial(new DurableContextControllerAuthority.Origin(1,RUN,foreground.frameRef(),NOW.plusSeconds(90)));
        var continuation=ContinuationSnapshot.start(DurableManagedProcess.input(foreground,NOW.plusSeconds(90),
                (mask&1)!=0?Optional.of(contextInitial):Optional.empty(),(mask&2)!=0?Optional.of(childInitial):Optional.empty()));
        var pending=new ArrayList<OccurrenceResult>();var deliveredWaits=new HashMap<String,OccurrenceResult>();var budget=TurnBudget.defaults();long sequence=1;boolean foregroundObserved=false;var woken=new HashSet<String>();MachineTurnResult turn=null;
        for(int step=0;step<100;step++){
            turn=program.advance(serializer.decode(serializer.encode(continuation)),List.copyOf(pending),budget,execution);
            var consumed=turn.consumedOccurrences();pending.removeIf(r->consumed.contains(r.occurrence()));continuation=turn.continuation();
            if(turn.outcome() instanceof FrontierStepResult.EffectWaiting effect){
                String node=effect.effectRequest().elementId(),id=UUID.randomUUID().toString();Map<String,Object> result;
                if(node.equals("finish")){result=Map.of("result",foreground);foregroundObserved=true;}
                else {
                    var input=serializer.decodeEffectInput(node,serializer.encodeEffectInput(node,effect.effectRequest().input()));
                    if(input.containsKey("waitOutcome")) {
                        var resolution=(WaitOutcome)input.get("waitOutcome");
                        io.github.ohyusu.longo.durable.runtime.NativeWaitTestSupport.assertCommittedOutcome(resolution,deliveredWaits.get(node.equals("childAcceptWake") ? DurableManagedProcess.CHILD_WAIT_NODE : DurableManagedProcess.CONTEXT_WAIT_NODE));
                    }
                    Object value=ContextNativeTestScope.run(RUN,id,()->switch(node){
                        case "childLoad"->child.load((DurableChildContinuation)input.get("input"),id);
                        case "childAcceptWake"->child.wake((DurableChildContinuation)input.get("input"),(Wake)input.get("wake"),(WaitOutcome)input.get("waitOutcome"),id);
                        case "contextLoad"->context.load((DurableContextContinuation)input.get("input"),id);
                        case "contextAcceptWake"->context.wake((DurableContextContinuation)input.get("input"),(DurableContextControllerAuthority.Wake)input.get("wake"),(WaitOutcome)input.get("waitOutcome"),id);
                        default->throw new AssertionError("Unexpected effect "+node);
                    });result=Map.of(node.startsWith("child")?"childController":"contextController",value);
                }
                pending.add(new OccurrenceResult(new OccurrenceKey(BoundaryKind.EFFECT,UUID.fromString(id)),turn.frontierId(),new BoundaryCompletion.EffectSucceeded(sequence++,node,result)));
            }
            if(turn.outcome() instanceof FrontierStepResult.Waiting waiting){
                assertThat(waiting.waitRequest().deadlineAt()).isEqualTo(NOW.plusSeconds(90));
                assertThat(waiting.waitRequest().attributes().get("deadline")).isEqualTo(waiting.waitRequest().deadlineAt().toString());
            }
            if(turn.outcome() instanceof FrontierStepResult.Completed)break;
            if(!continuation.hasRunnableFrontier(budget.maxActiveIterations())&&pending.isEmpty()){
                assertThat(foregroundObserved).isTrue();assertThat(continuation.frontiers()).hasSize(3);
                var owners=continuation.frontiers().stream().filter(f->Boolean.TRUE.equals(f.variables().get("publicationOwner"))).toList();
                assertThat(owners).hasSize(1);assertThat(owners.get(0).resumePoint().elementId()).isEqualTo("managedJoin");
                for(var frontier:continuation.frontiers()){
                    String node=frontier.resumePoint().elementId();Map<String,Object> payload;String event;
                    if(node.equals(DurableManagedProcess.CHILD_WAIT_NODE)){
                        var value=(DurableChildContinuation)frontier.variables().get("childController");
                        payload=new Wake(1,RUN,value.frameRef(),"c".repeat(64),value.waitRequestId()).processVariables();event="childChanged";
                        childAuthority.selection=new Selection(SelectionKind.CLOSED,null,"e".repeat(64));
                    }else if(node.equals(DurableManagedProcess.CONTEXT_WAIT_NODE)){
                        var value=(DurableContextContinuation)frontier.variables().get("contextController");
                        payload=new DurableContextControllerAuthority.Wake(1,RUN,value.frameRef(),"d".repeat(64),value.waitRequestId()).processVariables();event="contextChanged";contextAuthority.closed=true;
                    }else continue;
                    assertThat(woken.add(node)).isTrue();assertThat(frontier.variables().get("publicationOwner")).isEqualTo(false);
                    var nativeWait=io.github.ohyusu.longo.durable.runtime.NativeWaitTestSupport.completedWait(frontier.frontierId(),sequence++,node,event,serializer.decodeWaitPayload(node,serializer.encodeWaitPayload(node,payload)),NOW.plusSeconds(1));
                    deliveredWaits.put(node,nativeWait);pending.add(nativeWait);
                }
            }
        }
        assertThat(turn.outcome()).isInstanceOf(FrontierStepResult.Completed.class);
        assertThat(((FrontierStepResult.Completed)turn.outcome()).output()).containsEntry("result",foreground);
        assertThat(childAuthority.loads.get()).isEqualTo((mask&2)!=0?2:0);assertThat(childAuthority.wakes.get()).isEqualTo((mask&2)!=0?1:0);
        assertThat(contextAuthority.loads).isEqualTo((mask&1)!=0?2:0);
    }
    static final class ContextAuthority implements DurableContextControllerAuthority {
        boolean closed;int loads;
        public Selection load(Origin origin,String ref,DurableEffectContext effect){loads++;return new Selection(closed?SelectionKind.CLOSED:SelectionKind.WAIT,null,closed?"f".repeat(64):null);}
        public Observation dispatch(Origin origin,Work work,DurableEffectContext effect){throw new AssertionError("No source dispatch");}
        public void record(Origin origin,Work work,String id,String ref,DurableEffectContext effect){throw new AssertionError("No source record");}
        public void wakeAccepted(Origin origin,DurableWaitObservation metadata,Wake wake,DurableEffectContext effect){}
    }
}
