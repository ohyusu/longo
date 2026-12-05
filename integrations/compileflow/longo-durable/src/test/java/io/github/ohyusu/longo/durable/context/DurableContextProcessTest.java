package io.github.ohyusu.longo.durable.context;

import io.github.ohyusu.longo.durable.runtime.DurableManagedProcess;
import io.github.ohyusu.longo.durable.runtime.DurableManagedProcessActions;
import io.github.ohyusu.longo.durable.runtime.DurableManagedWaitDescriptionProvider;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import com.alibaba.compileflow.durable.runtime.program.DurableInterpretedProgramCompiler;
import com.alibaba.compileflow.durable.runtime.program.DurableProgram;
import com.alibaba.compileflow.durable.api.wait.WaitOutcome;
import io.github.ohyusu.longo.durable.effect.DurableWaitObservation;
import com.alibaba.compileflow.durable.runtime.action.DurableActionInvoker;
import com.alibaba.compileflow.durable.runtime.kernel.BoundaryCompletion;
import com.alibaba.compileflow.durable.runtime.kernel.BoundaryKind;
import com.alibaba.compileflow.durable.runtime.kernel.ContinuationSnapshot;
import com.alibaba.compileflow.durable.runtime.kernel.FrontierStepResult;
import com.alibaba.compileflow.durable.runtime.kernel.MachineTurnResult;
import com.alibaba.compileflow.durable.runtime.kernel.OccurrenceKey;
import com.alibaba.compileflow.durable.runtime.kernel.OccurrenceResult;
import com.alibaba.compileflow.durable.runtime.kernel.TurnBudget;
import com.alibaba.compileflow.durable.runtime.program.DurableExecutionContext;
import com.alibaba.compileflow.durable.runtime.program.DurableJavaProgramCompiler;
import com.alibaba.compileflow.engine.config.JavaDiagnosticsConfig;
import com.alibaba.compileflow.engine.core.runtime.script.ScriptExecutorRegistry;
import com.alibaba.compileflow.engine.spi.ProcessComponentResolver;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority.*;
import io.github.ohyusu.longo.durable.admission.DurableAgentWaitDescriptionProvider;
import io.github.ohyusu.longo.durable.evidence.TestEvidenceStore;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import com.alibaba.compileflow.durable.runtime.machine.*;
import com.alibaba.compileflow.durable.runtime.codec.DurableValueSerializer;
import com.alibaba.compileflow.durable.spi.wait.*;
import com.alibaba.compileflow.engine.core.source.FlowSource;
import com.alibaba.compileflow.engine.tbbpm.parser.TbbpmXmlParser;
import com.alibaba.compileflow.engine.tbbpm.semantic.TbbpmSemanticFrontend;
import com.alibaba.compileflow.engine.core.semantic.plan.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class DurableContextProcessTest {
 static final Instant NOW=DurableContextProcessActionsTest.NOW;
 static String source() throws Exception {try(var in=DurableContextProcessTest.class.getClassLoader().getResourceAsStream(DurableManagedProcess.DEFINITION.resourcePath())) {return new String(Objects.requireNonNull(in).readAllBytes(),StandardCharsets.UTF_8);}}
 @Test void newDefinitionLowersToOriginalNativeEffectsWaitAndStructuredForkJoin() throws Exception {
  String xml=source();var model=TbbpmXmlParser.getInstance().parse(FlowSource.of(DurableManagedProcess.DEFINITION.code(),xml.getBytes(StandardCharsets.UTF_8)));
  var semantics=new TbbpmSemanticFrontend().compile(model);var machine=new DurableProcessCompiler().lower(semantics);
  assertThat(DurableManagedProcess.DEFINITION.code()).isEqualTo("durable-agent-managed-v1");
  for(var id:List.of("contextLoad","contextRead","contextRecord","contextAcceptWake"))
   assertThat(machine.requireStep(id)).isInstanceOf(DurableMachinePlan.Step.Effect.class);
  assertThat(machine.requireStep(DurableManagedProcess.CONTEXT_WAIT_NODE)).isInstanceOf(DurableMachinePlan.Step.Await.class);
  assertThat(machine.requireStep("managedFork")).isNotNull();assertThat(machine.requireStep("managedJoin")).isNotNull();
  var contextRead=(ActionPlan)semantics.requireNode("contextRead").operation();
  assertThat(contextRead.invocation()).isEqualTo(new ActionInvocation.Bean(
          DurableContextProcessActions.BEAN_NAME,DurableContextProcessActions.class.getName(),"dispatch"));
  assertThat(contextRead.effectPolicy().reconcileAction().invocation()).isEqualTo(new ActionInvocation.Bean(
          DurableContextProcessActions.BEAN_NAME,DurableContextProcessActions.class.getName(),"reconcileDispatch"));
  assertThat(contextRead.effectPolicy().recoveryPlanVariable()).isEqualTo("contextRecoveryPlan");
  assertThat(xml).contains("method=\"foregroundOwner\"","method=\"initialize\"","<transition to=\"managedJoin\"/>");
  // The existing serializer must accept every new native controller value, including nullable Wait payloads.
  new DurableValueSerializer(machine);
 }
 @Test void actualCompiledProgramKeepsForegroundAtJoinUntilOriginalControllerWakeCloses() throws Exception { run(false); }
 @Test void actualInterpretedProgramKeepsForegroundAtJoinUntilOriginalControllerWakeCloses() throws Exception { run(true); }
 private void run(boolean interpreted) throws Exception {
  var model=TbbpmXmlParser.getInstance().parse(FlowSource.of(DurableManagedProcess.DEFINITION.code(),source().getBytes(StandardCharsets.UTF_8)));
  var machine=new DurableProcessCompiler().lower(new TbbpmSemanticFrontend().compile(model));
  DurableProgram program=interpreted?new DurableInterpretedProgramCompiler().compile(machine,getClass().getClassLoader()):new DurableJavaProgramCompiler(JavaDiagnosticsConfig.defaults()).compile(machine,getClass().getClassLoader());
  var serializer=new DurableValueSerializer(machine);
  var store=new TestEvidenceStore();var authority=new DurableContextProcessActionsTest.FakeAuthority();
  authority.selection=new Selection(SelectionKind.WAIT,null,null);
  var actions=new DurableContextProcessActions(authority,store,Clock.fixed(NOW,ZoneOffset.UTC));
  var managed=new DurableManagedProcessActions(Optional.of(actions),Optional.empty());
   var resolver=new ProcessComponentResolver(){public <T>T resolve(String name,Class<T> type){return type.cast(switch(name){
    case DurableContextProcessActions.BEAN_NAME->actions;case DurableManagedProcessActions.BEAN_NAME->managed;
    default->throw new AssertionError("Disabled bean "+name);});}};
  var execution=new DurableExecutionContext(machine,
                com.alibaba.compileflow.durable.runtime.mapping.DurableValueMappings.compile(machine,getClass().getClassLoader(),com.alibaba.compileflow.engine.config.JavaDiagnosticsConfig.defaults()),
                new DurableActionInvoker(resolver,ScriptExecutorRegistry.from(List.of()),getClass().getClassLoader()),
                new DurableManagedWaitDescriptionProvider(new DurableAgentWaitDescriptionProvider()),
                serializer);
  var foreground=new DurableAgentContinuation(DurableContextProcessActionsTest.RUN,"a".repeat(64),"DONE",EffectRecoveryPlan.manual(),Map.of());
  var context=actions.initial(DurableContextProcessActionsTest.ORIGIN);
  var continuation=ContinuationSnapshot.start(DurableManagedProcess.input(foreground,DurableContextProcessActionsTest.ORIGIN.deadline(),Optional.of(context),Optional.empty()));
  var pending=new ArrayList<OccurrenceResult>();
   var deliveredWaits=new HashMap<String,OccurrenceResult>();
  MachineTurnResult turn=null;
  var budget=TurnBudget.defaults();
  long sequence=1;int wakesDelivered=0;boolean foregroundObserved=false;
  for(int steps=0;steps<60;steps++) {
   turn=program.advance(serializer.decode(serializer.encode(continuation)),List.copyOf(pending),budget,execution);
   var consumed=turn.consumedOccurrences();pending.removeIf(result->turnConsumed(result,consumed));
   continuation=turn.continuation();
   if(turn.outcome() instanceof FrontierStepResult.Waiting waiting){
    assertThat(waiting.waitRequest().deadlineAt()).isEqualTo(DurableContextProcessActionsTest.ORIGIN.deadline());
    assertThat(waiting.waitRequest().attributes().get("deadline")).isEqualTo(waiting.waitRequest().deadlineAt().toString());
   }
   if(turn.outcome() instanceof FrontierStepResult.EffectWaiting effect) {
    String node=effect.effectRequest().elementId();String id=UUID.randomUUID().toString();Map<String,Object> result;
    if(node.equals("finish")){result=Map.of("result",foreground);foregroundObserved=true;}
    else {
     var input=serializer.decodeEffectInput(node,serializer.encodeEffectInput(node,effect.effectRequest().input()));
      if(node.equals("contextAcceptWake")) io.github.ohyusu.longo.durable.runtime.NativeWaitTestSupport.assertCommittedOutcome(input.get("waitOutcome"),deliveredWaits.get(DurableManagedProcess.CONTEXT_WAIT_NODE));
      var old=(DurableContextContinuation)input.get("input");
     var value=ContextNativeTestScope.run(DurableContextProcessActionsTest.RUN,id,()->switch(node){
      case "contextLoad"->actions.load(old,id);
      case "contextAcceptWake"->actions.wake(old,(Wake)input.get("wake"),(WaitOutcome)input.get("waitOutcome"),id);
      default->throw new AssertionError("Unexpected effect: "+node);
     });result=Map.of("contextController",value);
    }
    pending.add(new OccurrenceResult(new OccurrenceKey(BoundaryKind.EFFECT,UUID.fromString(id)),turn.frontierId(),new BoundaryCompletion.EffectSucceeded(sequence++,node,result)));
   }
   if(turn.outcome() instanceof FrontierStepResult.Completed)break;
   if(!continuation.hasRunnableFrontier(budget.maxActiveIterations())&&pending.isEmpty()&&wakesDelivered<2){
    assertThat(foregroundObserved).isTrue();assertThat(continuation.frontiers()).hasSize(3);
    var owner=continuation.frontiers().stream().filter(f->Boolean.TRUE.equals(f.variables().get("publicationOwner"))).findFirst().orElseThrow();
    assertThat(owner.resumePoint().elementId()).isEqualTo("managedJoin");
    var waiting=continuation.frontiers().stream().filter(f->DurableManagedProcess.CONTEXT_WAIT_NODE.equals(f.resumePoint().elementId())).findFirst().orElseThrow();
    assertThat(waiting.variables().get("publicationOwner")).isEqualTo(false);
    var original=(DurableContextContinuation)waiting.variables().get("contextController");
    var wake=new Wake(1,original.runId(),original.frameRef(),"c".repeat(64),original.waitRequestId());
    var payload=serializer.decodeWaitPayload(DurableManagedProcess.CONTEXT_WAIT_NODE,serializer.encodeWaitPayload(DurableManagedProcess.CONTEXT_WAIT_NODE,wake.processVariables()));
    var nativeWait=io.github.ohyusu.longo.durable.runtime.NativeWaitTestSupport.completedWait(waiting.frontierId(),sequence++,DurableManagedProcess.CONTEXT_WAIT_NODE,"contextChanged",payload,NOW.plusSeconds(5));
     deliveredWaits.put(DurableManagedProcess.CONTEXT_WAIT_NODE,nativeWait);pending.add(nativeWait);wakesDelivered++;
     authority.selection=wakesDelivered==2?new Selection(SelectionKind.CLOSED,null,"f".repeat(64)):new Selection(SelectionKind.WAIT,null,null);
   }
   if(turn.outcome() instanceof FrontierStepResult.Completed)break;
  }
  assertThat(wakesDelivered).isEqualTo(2);assertThat(turn.outcome()).isInstanceOf(FrontierStepResult.Completed.class);
  assertThat(((FrontierStepResult.Completed)turn.outcome()).output()).containsEntry("result",foreground);
  assertThat(authority.loads.get()).isEqualTo(3);assertThat(authority.wakes.get()).isEqualTo(2);
 }
 private static boolean turnConsumed(OccurrenceResult result, List<OccurrenceKey> consumed){return consumed.contains(result.occurrence());}
 @Test void contextWaitHasExplicitRouteAndOriginalBoundedDescription() throws Exception {
  var store=new TestEvidenceStore();var actions=new DurableContextProcessActions(new DurableContextProcessActionsTest.FakeAuthority(),store,Clock.fixed(NOW,ZoneOffset.UTC));
  var origin=DurableContextProcessActionsTest.ORIGIN;
  var frame=new DurableContextFrame(1,origin,DurableContextFrame.Route.WAIT,null,null,null,null,origin.runId());
  var ref=new EvidenceDocuments(store).save(frame);
  var pending=new DurableContextContinuation(origin.runId(),ref,"WAIT",origin.runId());
  var provider=new DurableManagedWaitDescriptionProvider(new DurableAgentWaitDescriptionProvider());
  var context=new DurableWaitDescriptionContext(DurableManagedProcess.DEFINITION.code(),"a".repeat(64),DurableManagedProcess.CONTEXT_WAIT_NODE,Map.of("contextController",pending,"contextDeadline",origin.deadline()),Map.of());
  assertThat(provider.describeWait(context)).containsEntry("schema","cfa.context-controller-wait/1").containsEntry("controllerFrameRef",ref).containsEntry("deadline",origin.deadline().toString());
 }
 @Test void newGraphKeepsExistingForegroundApprovalDescription() throws Exception {
  var actions=new DurableContextProcessActions(new DurableContextProcessActionsTest.FakeAuthority(),new TestEvidenceStore(),Clock.fixed(NOW,ZoneOffset.UTC));
  var continuation=new DurableAgentContinuation(DurableContextProcessActionsTest.RUN,"a".repeat(64),"APPROVAL",EffectRecoveryPlan.manual(),Map.of("requestId","original"));
  var context=new DurableWaitDescriptionContext(DurableManagedProcess.DEFINITION.code(),"a".repeat(64),"toolApproval",Map.of("continuation",continuation),Map.of());
  assertThat(new DurableManagedWaitDescriptionProvider(new DurableAgentWaitDescriptionProvider()).describeWait(context)).containsExactlyEntriesOf(continuation.interaction());
 }
 @Test void initialInputRequiresOriginalRunIdentity(){
  var foreground=new DurableAgentContinuation(DurableContextProcessActionsTest.RUN,"a".repeat(64),"STEP",EffectRecoveryPlan.manual(),Map.of());
  var controller=new DurableContextContinuation(DurableContextProcessActionsTest.OTHER,"b".repeat(64),"LOAD",null);
  assertThatThrownBy(()->DurableManagedProcess.input(foreground,DurableContextProcessActionsTest.ORIGIN.deadline(),Optional.of(controller),Optional.empty())).hasMessageContaining("original Run");
 }
}
