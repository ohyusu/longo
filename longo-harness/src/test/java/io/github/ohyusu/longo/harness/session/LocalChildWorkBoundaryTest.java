package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.*;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.*;
import io.github.ohyusu.longo.harness.context.ContextProjector;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.protocol.decode.*;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LocalChildWorkBoundaryTest {
 static final AtomicInteger IDS=new AtomicInteger();
 static <T>T await(CompletionStage<T>s)throws Exception{return s.toCompletableFuture().get(8,TimeUnit.SECONDS);}
 static void until(BooleanSupplier p)throws Exception{long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);while(!p.getAsBoolean()){if(System.nanoTime()>end)throw new AssertionError("Original child boundary did not settle");Thread.sleep(2);}}
 static AgentModel model(BiFunction<ModelRequest,ModelCallContext,CompletionStage<ModelResponse>> f){return new AgentModel(){public String id(){return "boundary-model";}public ModelCapabilities capabilities(){return ModelCapabilities.toolCallingModel();}public CompletionStage<ModelResponse>generate(ModelRequest r,ModelCallContext c,Consumer<ModelStreamEvent> e){return f.apply(r,c);}};}
 static ModelResponse answer(){return ModelResponse.completed(AgentMessage.assistant(MessageId.of("m"+IDS.incrementAndGet()),"done",List.of()));}
 static ModelResponse tool(String name,String input){return ModelResponse.completed(AgentMessage.assistant(MessageId.of("m"+IDS.incrementAndGet()),"",List.of(new ToolCall(ToolCallId.of("c"+IDS.incrementAndGet()),name,input))));}
 static String json(Map<String,?> value){return new String(InternalMaterialCodec.encode(value,1048576).bytes(),StandardCharsets.UTF_8);}
 static final class Fixture implements AutoCloseable {
  final AtomicInteger creates=new AtomicInteger(),submits=new AtomicInteger(),queries=new AtomicInteger(),childProviders=new AtomicInteger();
  final AtomicReference<CommandKey> createKey=new AtomicReference<>(),submitKey=new AtomicReference<>();
  final HarnessAgent child;final ChildSessionTarget target;final ChildSessionRuntime runtime;final AgentSession parent;
  final CountDownLatch entered=new CountDownLatch(1);final CompletableFuture<ModelResponse> held=new CompletableFuture<>();
  Fixture(boolean lostAck,Clock clock,Function<Fixture,AgentModel> provider,Tool extra)throws Exception{
    this(lostAck,clock,provider,extra,AgentHarness.builder().build());
   }
  Fixture(boolean lostAck,Clock clock,Function<Fixture,AgentModel> provider,Tool extra,AgentHarness harness)throws Exception{
    this(lostAck,clock,provider,extra,harness,false,false);
   }
   Fixture(boolean lostAck,Clock clock,Function<Fixture,AgentModel> provider,Tool extra,AgentHarness harness,
       boolean wrongCreateLookup,boolean wrongSubmitLookup)throws Exception{
   child=HarnessAgent.builder(Agent.builder().id("other-child").instructions("child").model(model((r,c)->{childProviders.incrementAndGet();return CompletableFuture.completedFuture(answer());})).build(), AgentHarness.builder().build())
                .maxSessionUpdates(8)
                .maxSessionPauseCauses(8)
                .build();
   SessionAccess real=child.sessionAccess();SessionAccess counting=new SessionAccess(){
    public CompletionStage<ParentScopeView>creationScope(){return real.creationScope();}
    public CompletionStage<CommandReply<CommandReceipt.SessionCreated>>createSession(ParentScopeRef s,CreateSessionRequest r,CommandKey k){creates.incrementAndGet();createKey.set(k);var result=real.createSession(s,r,k);if(wrongCreateLookup)return result.thenApply(x->differentLookup(x,CommandReceipt.SessionCreated.class));return lostAck?result.thenCompose(x->CompletableFuture.failedFuture(new IllegalStateException("ACK lost"))):result;}
    public CompletionStage<CommandLookup>creationCommand(CommandLookupRef q){queries.incrementAndGet();return real.creationCommand(q);}
    public SessionHandle session(SessionRef s){SessionHandle h=real.session(s);return (SessionHandle)Proxy.newProxyInstance(SessionHandle.class.getClassLoader(),new Class<?>[]{SessionHandle.class},(proxy,m,a)->{try{Object result=m.invoke(h,a);if(m.getName().equals("submit")){submits.incrementAndGet();submitKey.set((CommandKey)a[1]);if(wrongSubmitLookup)return ((CompletionStage<?>)result).thenApply(x->differentLookup((CommandReply<?>)x,CommandReceipt.TurnAccepted.class));if(lostAck)return ((CompletionStage<?>)result).thenCompose(x->CompletableFuture.failedFuture(new IllegalStateException("ACK lost")));}if(m.getName().equals("command"))queries.incrementAndGet();return result;}catch(InvocationTargetException e){throw e.getCause();}});}
   };
   target=ChildSessionTarget.of("other",counting,ParentScopeRef.of(await(counting.creationScope()).scope()),CreateSessionRequest.defaults(),RunLimits.defaults());
   runtime=new ChildSessionRuntime(new ChildSessionOptions(List.of(target),4,8));
   AgentModel selected=provider==null?model((r,c)->{entered.countDown();return held;}):provider.apply(this);
   var b=Agent.builder().id("parent").instructions("parent").model(selected);if(extra!=null)b.tool(extra);
   parent=new AgentSession(b.build(),harness,AgentRunnerOptions.builder().clock(clock).build(),8);
   parent.bindPublic("incarnation","parent-assembly",parent.actor,LocalProfiles.create("incarnation",8,8,262144,2,2,4,8));parent.childWork=new LocalChildWork(parent,runtime);
  }
  TurnRef start()throws Exception{return start(SubmitRequest.text("work"));}
  TurnRef start(SubmitRequest request)throws Exception{var r=parent.submit(request,"parent",parent.actor,()->{},()->{});return ((CommandReceipt.TurnAccepted)r.result()).turnRef();}
  CommandReceipt admit(TurnRef t,String key){return parent.childWork.submit(t,new ChildSubmitRequest(new ChildDestination.NewSession(target.ref()),SubmitRequest.text("goal")),key,parent.actor,()->{});}
  ChildWorkResponse view(CommandRef w){return parent.childWork.observe(w);}
  void delivery(CommandRef w)throws Exception{until(()->view(w).delivery().isPresent());}
  void blocked(TurnRef t)throws Exception{until(()->{synchronized(parent.lock){var x=parent.turns.get(t.turnId());return x.outcome!=null&&!x.status.terminal();}});}
  ChildSettlementRequest disposition(CommandRef w){var v=view(w);return new ChildSettlementRequest(v.workRevision(),List.of(new ChildSettlementRequest.Item(w,v.delivery().map(ChildWorkResponse.Delivery::deliveryRef),ChildSettlementRequest.Disposition.NOT_ADOPTED,"EXPLICIT_NOT_ADOPTED")));}
  public void close(){held.complete(answer());parent.close();runtime.close();child.close();}
 }
 @Test void maxLengthApprovedTargetsRemainUsableInASingleDeclaration() throws Exception {
  var observed = new AtomicReference<ModelRequest>();
  try (var f = new Fixture(false, Clock.systemUTC(), x -> model((request, context) -> {
    observed.set(request);
    return CompletableFuture.completedFuture(answer());
  }), null)) {
   var access = f.child.sessionAccess();
   var scope = ParentScopeRef.of(await(access.creationScope()).scope());
   var targets = new ArrayList<ChildSessionTarget>();
   for (int i = 0; i < 64; i++) {
    targets.add(ChildSessionTarget.of(String.format(Locale.ROOT, "%0256d", i), access, scope,
        CreateSessionRequest.defaults(), RunLimits.defaults()));
   }
   try (var runtime = new ChildSessionRuntime(new ChildSessionOptions(targets, 1, 1))) {
    f.parent.childWork = new LocalChildWork(f.parent, runtime);
    assertEquals(TurnStatus.SUCCEEDED, await(f.parent.completion(f.start().turnId())).status());
    String schema = ((ToolInputContract.JsonSchema) observed.get().tools().stream().filter(t -> t.name().equals("child_submit"))
        .findFirst().orElseThrow().inputContract()).schema();
    for (var target : targets) assertTrue(schema.contains(json(ChildWorkCodec.target(target.ref()))));
   }
  }
 }
 @Test void actualToolResultAndNextOriginalStepAdoptBeforeFinalAndNewCommandsRemainNonControl()throws Exception{
  AtomicReference<CommandRef> work=new AtomicReference<>();AtomicInteger calls=new AtomicInteger();
  try(var f=new Fixture(false,Clock.systemUTC(),x->model((r,c)->{int n=calls.incrementAndGet();if(n==1)return CompletableFuture.completedFuture(tool("child_submit",json(Map.of("destination",Map.of("kind","NEW_SESSION","target",ChildWorkCodec.target(x.target.ref())),"input","goal"))));if(n==2){var message=r.messages().stream().filter(m->m.role()==MessageRole.TOOL).reduce((a,b)->b).orElseThrow();var v=ChildWorkReader.read(message.toolResultPayload().orElseThrow().structuredJson().orElseThrow().getBytes(StandardCharsets.UTF_8));work.set(v.workCommand());return CompletableFuture.completedFuture(tool("child_collect",json(Map.of("workCommand",ChildWorkCodec.command(v.workCommand()),"goalRevision","1"))));}assertTrue(r.messages().stream().flatMap(m->m.toolResultPayload().stream()).anyMatch(p->p.structuredJson().orElse("").contains("outputText")));return CompletableFuture.completedFuture(answer());}),null)){
   var turn=f.start();assertEquals(TurnStatus.SUCCEEDED,await(f.parent.completion(turn.turnId())).status());assertEquals(3,calls.get());assertTrue(f.view(work.get()).adoption().isPresent());
   synchronized(f.parent.lock){for(var item:f.parent.commands.entrySet())if(item.getValue().original.kind()==CommandReceipt.Kind.SUBMIT_CHILD){var entry=item.getValue();var v=f.parent.views.command(item.getKey()).commandView().orElseThrow();assertTrue(v.control().isEmpty());assertEquals(entry.original,CommandReceiptReader.readAccepted(CommandReceiptCodec.encodeAccepted(entry.original).bytes()));}}
  }
 }
 @Test void projectedChildResultMetadataCannotSatisfyVerbatimSelection() throws Exception {
  assertChangedChildResultCannotSatisfySelection(false);
 }
 @Test void projectedChildResultOutcomeCannotSatisfyVerbatimSelection() throws Exception {
  assertChangedChildResultCannotSatisfySelection(true);
 }
 private void assertChangedChildResultCannotSatisfySelection(boolean changeOutcome) throws Exception {
  var work=new AtomicReference<CommandRef>();
  var original=new AtomicReference<AgentMessage>();
  var projected=new AtomicReference<AgentMessage>();
  var calls=new AtomicInteger();
  ContextProjector projector=new ContextProjector(){
   public ContributionIdentity identity(){return ContributionIdentity.of("child-projection",changeOutcome?"outcome":"metadata");}
   public CompletionStage<List<AgentMessage>> project(List<AgentMessage> messages,HarnessStepContext context){
    return CompletableFuture.completedFuture(messages.stream().map(message->{
     if(message.toolResult().filter(fact->fact.toolName().equals("child_collect")).isEmpty())return message;
     original.set(message);
     var metadata=new LinkedHashMap<>(message.metadata());
     if(!changeOutcome)metadata.put("projection","changed");
     var fact=changeOutcome?new ToolResultFact("child_collect",ToolResult.Outcome.KNOWN_FAILURE,
         ToolResult.Disposition.CONTINUE,"projection.changed"):message.toolResult().orElseThrow();
     var changed=AgentMessage.tool(message.id(),message.inResponseTo().orElseThrow(),
         message.toolResultPayload().orElseThrow(),fact,metadata);
     projected.set(changed);return changed;
    }).toList());
   }
  };
  try(var f=new Fixture(false,Clock.systemUTC(),x->model((request,context)->{
   int number=calls.incrementAndGet();
   if(number==1)return CompletableFuture.completedFuture(tool("child_submit",json(Map.of("destination",
       Map.of("kind","NEW_SESSION","target",ChildWorkCodec.target(x.target.ref())),"input","goal"))));
   if(number==2){
    var message=request.messages().stream().filter(m->m.role()==MessageRole.TOOL).reduce((a,b)->b).orElseThrow();
    var accepted=ChildWorkReader.read(message.toolResultPayload().orElseThrow().structuredJson().orElseThrow().getBytes(StandardCharsets.UTF_8));
    work.set(accepted.workCommand());
    return CompletableFuture.completedFuture(tool("child_collect",json(Map.of("workCommand",
        ChildWorkCodec.command(accepted.workCommand()),"goalRevision","1"))));
   }
   return CompletableFuture.completedFuture(answer());
  }),null,AgentHarness.builder().contextProjector(projector).build())){
   var turn=f.start();until(()->f.parent.outcome(turn.turnId()).isPresent());
   assertNotNull(original.get());assertNotEquals(original.get(),projected.get());
   assertEquals(original.get().toolResultPayload(),projected.get().toolResultPayload());
   synchronized(f.parent.lock){
    assertEquals(original.get(),f.parent.committed.stream().map(SessionEntry::message)
        .filter(message->message.id().equals(original.get().id())).findFirst().orElseThrow());
   }
   assertEquals(3,calls.get());assertEquals(1,f.childProviders.get());
   assertTrue(f.view(work.get()).adoption().isEmpty(),"A changed projected message is not a verbatim child selection");
   f.parent.childWork.settle(turn,f.disposition(work.get()),"settle-projected",f.parent.actor,()->{});
   assertEquals(TurnStatus.FAILED,await(f.parent.completion(turn.turnId())).status());
  }
 }
 @Test void requiredWorkWinsBothOrdinaryAndCompletionToolFinalCommit()throws Exception{
  for(boolean completion:List.of(false,true)){
   var finish=Tool.builder("finish").description("finish").inputSchema("{\"type\":\"object\"}").effect(EffectKind.READ_ONLY).completesRun().handler((i,c)->CompletableFuture.completedFuture(ToolResult.success("premature"))).build();
   try(var f=new Fixture(false,Clock.systemUTC(),null,completion?finish:null)){
    var turn=f.start();assertTrue(f.entered.await(5,TimeUnit.SECONDS));var accepted=f.admit(turn,"work");f.delivery(accepted.commandRef());f.held.complete(completion?tool("finish","{}"):answer());f.blocked(turn);
    synchronized(f.parent.lock){assertFalse(f.parent.committed.stream().anyMatch(e->"final".equals(e.message().metadata().get("causalBoundary"))));}
    assertThrows(SessionCommandRejectedException.class,()->f.parent.boundary(true,"seal-before",()->{}));f.parent.boundary(false,"close-new",()->{});
    var request=f.disposition(accepted.commandRef());var receipt=f.parent.childWork.settle(turn,request,"settle",f.parent.actor,()->{});assertEquals(TurnStatus.FAILED,await(f.parent.completion(turn.turnId())).status());assertSame(receipt,f.parent.childWork.settle(turn,request,"settle",f.parent.actor,()->{}));
    assertThrows(SessionCommandRejectedException.class,()->f.parent.childWork.settle(turn,request,"new-settle",f.parent.actor,()->{}));assertEquals(4,f.parent.commands.size());f.parent.boundary(true,"seal-after",()->{});
   }
  }
 }
 @Test void committedFinalWinsAdmissionAndNoChildCommandIsSent()throws Exception{
  try(var f=new Fixture(false,Clock.systemUTC(),x->model((r,c)->CompletableFuture.completedFuture(answer())),null)){
   var turn=f.start();assertEquals(TurnStatus.SUCCEEDED,await(f.parent.completion(turn.turnId())).status());assertThrows(SessionCommandRejectedException.class,()->f.admit(turn,"too-late"));assertEquals(0,f.creates.get());assertEquals(0,f.childProviders.get());
  }
 }
 @Test void createAndSubmitAckFailuresOnlyQueryTheOriginalCommands()throws Exception{
  try(var f=new Fixture(true,Clock.systemUTC(),null,null)){
   var turn=f.start();assertTrue(f.entered.await(5,TimeUnit.SECONDS));var a=f.admit(turn,"work");f.delivery(a.commandRef());assertEquals(1,f.creates.get());assertEquals(1,f.submits.get());assertTrue(f.queries.get()>=2);assertEquals(1,f.childProviders.get());f.held.complete(answer());f.blocked(turn);f.parent.childWork.settle(turn,f.disposition(a.commandRef()),"settle",f.parent.actor,()->{});await(f.parent.completion(turn.turnId()));
  }
 }
 private static <R extends CommandReceipt.Result> CommandReply<R> differentLookup(CommandReply<?> reply,Class<R> type) {
  var accepted=(CommandReply.Accepted<?>)reply;
  return CommandReply.Accepted.of(CommandLookupRef.of(reply.lookupRef().scope(),CommandKey.of("different-command-key")),
      accepted.receipt(),type);
 }
 @Test void createReplyForAnotherKeyCannotEstablishTheOriginalChild()throws Exception{
  try(var f=new Fixture(false,Clock.systemUTC(),null,null,AgentHarness.builder().build(),true,false)){
   var turn=f.start();assertTrue(f.entered.await(5,TimeUnit.SECONDS));var accepted=f.admit(turn,"work");
   until(()->f.view(accepted.commandRef()).failureCode().isPresent());
   var view=f.view(accepted.commandRef());
   assertEquals(Optional.of("CHILD_CREATION_MISMATCH"),view.failureCode());
   assertEquals(f.createKey.get(),view.createLookup().key());
   assertTrue(view.creation().isEmpty());assertTrue(view.submitLookup().isEmpty());
   assertTrue(view.submission().isEmpty());assertTrue(view.delivery().isEmpty());assertTrue(view.adoption().isEmpty());
   assertEquals(1,f.creates.get());assertEquals(0,f.submits.get());assertEquals(0,f.childProviders.get());
  }
 }
 @Test void submitReplyForAnotherKeyCannotEstablishTheOriginalChildTurn()throws Exception{
  try(var f=new Fixture(false,Clock.systemUTC(),null,null,AgentHarness.builder().build(),false,true)){
   var turn=f.start();assertTrue(f.entered.await(5,TimeUnit.SECONDS));var accepted=f.admit(turn,"work");
   until(()->f.view(accepted.commandRef()).failureCode().isPresent());
   var view=f.view(accepted.commandRef());
   assertEquals(Optional.of("CHILD_SUBMISSION_MISMATCH"),view.failureCode());
   assertEquals(f.createKey.get(),view.createLookup().key());
   assertEquals(f.submitKey.get(),view.submitLookup().orElseThrow().key());
   assertTrue(view.creation().isPresent());assertTrue(view.submission().isEmpty());
   assertTrue(view.delivery().isEmpty());assertTrue(view.adoption().isEmpty());
   assertEquals(1,f.creates.get());assertEquals(1,f.submits.get());
  }
 }
 @Test void pausedParentDoesNotDispatchChildUntilExactCauseIsReleased()throws Exception{
  try(var f=new Fixture(false,Clock.systemUTC(),null,null)){
   var turn=f.start();assertTrue(f.entered.await(5,TimeUnit.SECONDS));var pause=f.parent.pauseTurn(turn,new PauseTurnRequest("hold child admission"),"pause",f.parent.actor,()->{});var a=f.admit(turn,"work");Thread.sleep(80);assertEquals(0,f.creates.get());assertEquals(0,f.submits.get());
   var cause=((CommandReceipt.PauseCauseTargeted)pause.result()).causeRef();f.parent.resumeTurn(turn,new ResumeTurnRequest(cause),"resume",f.parent.actor,()->{});f.delivery(a.commandRef());assertEquals(1,f.creates.get());f.held.complete(answer());f.blocked(turn);f.parent.childWork.settle(turn,f.disposition(a.commandRef()),"settle",f.parent.actor,()->{});await(f.parent.completion(turn.turnId()));
  }
 }
 @Test void cancelAfterOriginalRunEndsDisposesBarrierAndOriginalControl()throws Exception{
  try(var f=new Fixture(false,Clock.systemUTC(),null,null)){
   var turn=f.start();assertTrue(f.entered.await(5,TimeUnit.SECONDS));var a=f.admit(turn,"work");f.delivery(a.commandRef());f.held.complete(answer());f.blocked(turn);f.parent.cancel(turn.turnId(),"cancel");assertEquals(TurnStatus.FAILED,await(f.parent.completion(turn.turnId())).status());assertEquals(ChildSettlementRequest.Disposition.NOT_ADOPTED,f.view(a.commandRef()).settlement().orElseThrow().disposition());
   synchronized(f.parent.lock){assertNotEquals(ControlObservation.Application.State.PENDING,f.parent.views.command("cancel").commandView().orElseThrow().control().orElseThrow().application().state());}
  }
 }
 @Test void ownerCloseCompletesBlockedParentWithoutInventingAChildDisposition()throws Exception{
  try(var f=new Fixture(false,Clock.systemUTC(),null,null)){
   var turn=f.start();assertTrue(f.entered.await(5,TimeUnit.SECONDS));var accepted=f.admit(turn,"work");f.delivery(accepted.commandRef());
   f.held.complete(answer());f.blocked(turn);var original=f.parent.outcome(turn.turnId()).orElseThrow();
   var before=f.view(accepted.commandRef());int commands=f.parent.commands.size();
   f.parent.close();
   assertEquals(original,await(f.parent.completion(turn.turnId())));
   assertTrue(f.parent.snapshot().turns().get(0).status().terminal());
   var after=f.view(accepted.commandRef());assertTrue(after.admissionClosed());assertTrue(after.adoption().isEmpty());assertTrue(after.settlement().isEmpty());
   assertEquals(Optional.of("CHILD_OWNER_CLOSED"),after.failureCode());assertEquals(before.creation(),after.creation());assertEquals(before.submission(),after.submission());assertEquals(before.delivery(),after.delivery());
   assertEquals(commands,f.parent.commands.size());assertEquals(before.workRevision()+1,after.workRevision());assertNotNull(await(f.child.sessionAccess().creationScope()));
   f.parent.close();assertEquals(after.workRevision(),f.view(accepted.commandRef()).workRevision());
  }
 }
 @Test void ownerCloseDisposesPendingBarrierButWaitsForOriginalActiveRunOutcome()throws Exception{
  try(var f=new Fixture(false,Clock.systemUTC(),null,null)){
   var turn=f.start();assertTrue(f.entered.await(5,TimeUnit.SECONDS));f.parent.pauseTurn(turn,new PauseTurnRequest("hold child admission"),"pause",f.parent.actor,()->{});
   var accepted=f.admit(turn,"work");int commands=f.parent.commands.size();
   f.parent.close();
   var outcome=await(f.parent.completion(turn.turnId()));assertTrue(outcome.status().terminal());assertNotEquals(TurnStatus.SUCCEEDED,outcome.status());
   var view=f.view(accepted.commandRef());assertTrue(view.admissionClosed());assertTrue(view.settlement().isEmpty());assertTrue(view.adoption().isEmpty());
   assertEquals(Optional.of("CHILD_OWNER_CLOSED"),view.failureCode());assertEquals(0,f.creates.get());assertEquals(0,f.submits.get());assertEquals(commands,f.parent.commands.size());
   assertNotNull(await(f.child.sessionAccess().creationScope()));
  }
 }
 @Test void ownerCloseKeepsAnAlreadySettledChildFactAndOriginalOutcome()throws Exception{
  try(var f=new Fixture(false,Clock.systemUTC(),null,null)){
   var turn=f.start();assertTrue(f.entered.await(5,TimeUnit.SECONDS));var accepted=f.admit(turn,"work");f.delivery(accepted.commandRef());f.held.complete(answer());f.blocked(turn);
   f.parent.childWork.settle(turn,f.disposition(accepted.commandRef()),"settle",f.parent.actor,()->{});var original=await(f.parent.completion(turn.turnId()));
   var before=f.view(accepted.commandRef());int commands=f.parent.commands.size();f.parent.close();var after=f.view(accepted.commandRef());
   assertEquals(original,await(f.parent.completion(turn.turnId())));assertEquals(before.settlement(),after.settlement());assertEquals(before.adoption(),after.adoption());assertEquals(before.delivery(),after.delivery());assertEquals(before.failureCode(),after.failureCode());assertEquals(before.workRevision(),after.workRevision());assertEquals(commands,f.parent.commands.size());
  }
 }
 @Test void subMicrosecondExecutionDeadlineCannotExtendOriginalAbsoluteAuthorization()throws Exception{
  Instant now=Instant.now().truncatedTo(ChronoUnit.SECONDS).plusNanos(123456789);Clock clock=Clock.fixed(now,ZoneOffset.UTC);
  try(var f=new Fixture(false,clock,null,null)){
   Instant authorized=now.plusSeconds(30).truncatedTo(ChronoUnit.MICROS);var request=SubmitRequest.of(List.of(MessageContent.text("work")),Optional.empty(),Optional.empty(),OptionalLong.empty(),Optional.of(authorized));var turn=f.start(request);assertTrue(f.entered.await(5,TimeUnit.SECONDS));
   synchronized(f.parent.lock){assertNotEquals(0, now.getNano() % 1000);assertEquals(authorized,f.parent.turns.get(turn.turnId()).executionDeadline);}
   var a=f.admit(turn,"work");var v=f.view(a.commandRef());assertEquals(authorized,v.deadline());assertEquals(0,v.deadline().getNano()%1000);assertEquals(v,ChildWorkReader.read(ChildWorkCodec.encode(v).bytes()));f.delivery(a.commandRef());f.held.complete(answer());f.blocked(turn);f.parent.childWork.settle(turn,f.disposition(a.commandRef()),"settle",f.parent.actor,()->{});await(f.parent.completion(turn.turnId()));
  }
 }
}
