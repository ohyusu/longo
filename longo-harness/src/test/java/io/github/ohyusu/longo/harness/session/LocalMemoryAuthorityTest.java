package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.*;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.harness.*;
import io.github.ohyusu.longo.protocol.decode.*;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Exact mutation/admission seams; public consumer independently verifies original source resolution. */
class LocalMemoryAuthorityTest {
 static CommandReceipt write(AgentSession s,LocalMemoryProjection m,MemoryWriteRequest request,String key,List<LocalMemoryProjection.ResolvedSource> sources){
  return m.contribute(s,request,key,CommandIntentCodec.encode(new CommandIntentInput.ContributeMemory(s.publicRef,s.actor,request,Optional.empty())),sources,()->{});
 }
 static MemoryWriteRequest request(LocalMemoryProjection m,List<LocalMemoryProjection.ResolvedSource> sources,Optional<MemoryClaimVersion> expected){return new MemoryWriteRequest(m.scope,expected,MemoryWriteRequest.Kind.FACT_ASSERTION,"explicit assertion",Optional.empty(),Optional.empty(),sources.stream().map(LocalMemoryProjection.ResolvedSource::ref).toList());}
 @Test void validityIsInclusiveAtFromAndExclusiveAtUntil(){
  try(var f=new LocalMemoryProjectionTest.Fixture()){
   var source=LocalMemoryProjectionTest.source(1,List.of());var from=Instant.parse("2026-10-27T00:00:00Z");var until=from.plusSeconds(1);
   var req=new MemoryWriteRequest(f.memory.scope,Optional.empty(),MemoryWriteRequest.Kind.PREFERENCE,"short preference",Optional.of(from),Optional.of(until),List.of(source.ref()));
   var receipt=write(f.session,f.memory,req,"bounded",List.of(source));var claim=((CommandReceipt.MemoryClaimCommitted)receipt.result()).claim();
   assertEquals("memory.source-invalidated",f.memory.reason(List.of(claim.version()),from.minusNanos(1)));
   assertNull(f.memory.reason(List.of(claim.version()),from));assertNull(f.memory.reason(List.of(claim.version()),until.minusNanos(1)));
   assertEquals("memory.source-invalidated",f.memory.reason(List.of(claim.version()),until));assertEquals("memory.source-invalidated",f.memory.reason(List.of(claim.version()),until.plusNanos(1)));
  }
 }
 @Test void eightConcurrentSameKeysReturnTheOriginalReceiptAndCorrectionHasOneCasWinner()throws Exception{
  try(var f=new LocalMemoryProjectionTest.Fixture()){
   var sources=List.of(LocalMemoryProjectionTest.source(2,List.of()));var req=request(f.memory,sources,Optional.empty());var pool=Executors.newFixedThreadPool(8);
   try{
    var gate=new CountDownLatch(1);var jobs=new ArrayList<Future<CommandReceipt>>();for(int n=0;n<8;n++)jobs.add(pool.submit(()->{gate.await();return write(f.session,f.memory,req,"same",sources);}));gate.countDown();var original=jobs.get(0).get(5,TimeUnit.SECONDS);for(var job:jobs)assertSame(original,job.get(5,TimeUnit.SECONDS));assertEquals(1,f.session.commands.size());assertEquals(1,f.memory.originalRoots.size());
    var old=((CommandReceipt.MemoryClaimCommitted)original.result()).claim().version();var correction=request(f.memory,sources,Optional.of(old));var nextGate=new CountDownLatch(1);var accepted=new AtomicInteger();var refused=new AtomicInteger();var corrections=new ArrayList<Future<?>>();for(int n=0;n<2;n++){String key="correction"+n;corrections.add(pool.submit(()->{nextGate.await();try{write(f.session,f.memory,correction,key,sources);accepted.incrementAndGet();}catch(SessionCommandRejectedException conflict){assertEquals("PRECONDITION_FAILED",conflict.code());refused.incrementAndGet();}return null;}));}nextGate.countDown();for(var job:corrections)job.get(5,TimeUnit.SECONDS);
    assertEquals(1,accepted.get());assertEquals(1,refused.get());assertEquals(2,f.session.commands.size());assertEquals(2,f.memory.originalRoots.size());assertEquals(2,f.memory.latest.get(old.claim()).revision());assertEquals("memory.source-invalidated",f.memory.reason(List.of(old),f.session.now()));
   }finally{pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS));}
  }
 }
 @Test void missingOriginalRootOrCorruptedTombstoneProjectionCannotAuthorizeOrMutate(){
  for(int corruption=0;corruption<3;corruption++)try(var f=new LocalMemoryProjectionTest.Fixture()){
   var source=LocalMemoryProjectionTest.source(3,List.of());var claim=f.write("claim",List.of(source),Optional.empty());var revoke=new MemoryRevokeRequest(f.memory.scope,source.ref(),1);f.memory.revoke(f.session,revoke,"revoke",CommandIntentCodec.encode(new CommandIntentInput.RevokeMemorySource(f.session.publicRef,f.session.actor,revoke,Optional.empty())),source,()->{});
   if(corruption==0)f.memory.originalRoots.remove(0);else if(corruption==1)f.memory.sources.remove(source.ref());else f.memory.latest.clear();
   assertEquals("MATERIAL_UNAVAILABLE",assertThrows(SessionCommandRejectedException.class,()->f.memory.observe(f.session.publicRef,f.session.now())).code());assertEquals("MATERIAL_UNAVAILABLE",f.memory.reason(List.of(claim.version()),f.session.now()));
   int commands=f.session.commands.size();assertEquals("MATERIAL_UNAVAILABLE",assertThrows(SessionCommandRejectedException.class,()->f.write("resurrection",List.of(source),Optional.empty())).code());assertEquals(commands,f.session.commands.size());assertFalse(f.session.commands.containsKey("resurrection"));
  }
 }
 static LocalMemoryProjection enableMemory(AgentSession parent){parent.bindPublic("incarnation","parent-memory",parent.actor,EffectiveProfile.withMemory(parent.profile));var m=new LocalMemoryProjection(new MemoryScopeRef("parent-memory"));parent.memory=m;parent.initializeMemory();return m;}
 @Test void nestedMemoryUseIsPreservedOnWireAndRejectedBeforeParentChildAdmission()throws Exception{
  try(var f=new LocalChildWorkBoundaryTest.Fixture(false,Clock.systemUTC(),null,null)){
   var turn=f.start();assertTrue(f.entered.await(5,TimeUnit.SECONDS));var scope=new MemoryScopeRef("foreign-memory");var version=new MemoryClaimVersion(new MemoryClaimRef(scope,CommandRef.of("foreign-scope","contribution")),1,LocalMemoryProjectionTest.DIGEST);var nested=SubmitRequest.text("goal").withMemory(new MemoryUse(scope,List.of(version)));var request=new ChildSubmitRequest(new ChildDestination.NewSession(f.target.ref()),nested);var input=new CommandIntentInput.SubmitChild(turn,f.parent.actor,request,Optional.empty());var bytes=CommandIntentCodec.encodeRequest(input);
   var decoded=SelectedCommandReader.forVersion(CommandIntentCodec.INTENT_VERSION).read(StrictJsonReader.read(bytes.bytes(),1_048_576),new CommandReadContext.SubmitChild(turn,f.parent.actor,Optional.empty()));assertEquals(nested.memory(),((CommandIntentInput.SubmitChild)decoded.input()).request().submission().memory());assertEquals(CommandIntentCodec.encode(input).digest(),decoded.canonicalIntent().digest());
   int commands=f.parent.commands.size();assertEquals("REQUIRED_GUARANTEE_UNSUPPORTED",assertThrows(SessionCommandRejectedException.class,()->f.parent.childWork.submit(turn,request,"nested",f.parent.actor,()->{})).code());assertEquals(commands,f.parent.commands.size());assertEquals(0,f.creates.get());
  }
 }
 @Test void actualRequiredAndInheritedMemorySourcesCannotEnterCrossOwnerChildWork()throws Exception{
  for(boolean inherited:List.of(false,true)){
   var calls=new AtomicInteger();try(var f=new LocalChildWorkBoundaryTest.Fixture(false,Clock.systemUTC(),inherited?x->LocalChildWorkBoundaryTest.model((r,c)->{if(calls.incrementAndGet()==1)return CompletableFuture.completedFuture(LocalChildWorkBoundaryTest.answer());x.entered.countDown();return x.held;}):null,null)){
    var memory=enableMemory(f.parent);var source=LocalMemoryProjectionTest.source(4,List.of());var receipt=write(f.parent,memory,request(memory,List.of(source),Optional.empty()),"claim",List.of(source));var claim=((CommandReceipt.MemoryClaimCommitted)receipt.result()).claim();var firstReceipt=f.parent.submit(SubmitRequest.text("use claim").withMemory(new MemoryUse(memory.scope,List.of(claim.version()))),"parent",f.parent.actor,()->{},()->{},()->{});var first=((CommandReceipt.TurnAccepted)firstReceipt.result()).turnRef();var turn=first;
    if(inherited){assertEquals(TurnStatus.SUCCEEDED,LocalChildWorkBoundaryTest.await(f.parent.completion(first.turnId())).status());var next=f.parent.submit(SubmitRequest.text("independent input with original history"),"next",f.parent.actor,()->{},()->{},()->{});turn=((CommandReceipt.TurnAccepted)next.result()).turnRef();}
    assertTrue(f.entered.await(5,TimeUnit.SECONDS));synchronized(f.parent.lock){assertFalse(f.parent.turns.get(turn.turnId()).sourcePermit.sourceEvidence().claims().isEmpty());}
    var exact=turn;int commands=f.parent.commands.size();assertEquals("REQUIRED_GUARANTEE_UNSUPPORTED",assertThrows(SessionCommandRejectedException.class,()->f.admit(exact,"unsafe-child")).code());assertEquals(commands,f.parent.commands.size());assertEquals(0,f.creates.get());assertEquals(0,f.submits.get());
   }
  }
 }
 @Test void memoryTargetIsRejectedAsAcceptedWorkFailureBeforeChildCreate()throws Exception{
  try(var f=new LocalChildWorkBoundaryTest.Fixture(false,Clock.systemUTC(),null,null);var targetAgent=HarnessAgent.builder(Agent.builder().id("memory-child").instructions("child").model(LocalChildWorkBoundaryTest.model((r,c)->CompletableFuture.completedFuture(LocalChildWorkBoundaryTest.answer()))).build(), AgentHarness.builder().build())
                .memory(MemoryOptions.enabled())
                .build()){
   var access=targetAgent.sessionAccess();var creates=new AtomicInteger();var scopeReads=new AtomicInteger();SessionAccess counted=new SessionAccess(){public CompletionStage<ParentScopeView>creationScope(){scopeReads.incrementAndGet();return access.creationScope();}public CompletionStage<CommandReply<CommandReceipt.SessionCreated>>createSession(ParentScopeRef s,CreateSessionRequest r,CommandKey k){creates.incrementAndGet();return access.createSession(s,r,k);}public CompletionStage<CommandLookup>creationCommand(CommandLookupRef q){return access.creationCommand(q);}public SessionHandle session(SessionRef s){return access.session(s);}};
   var scope=LocalChildWorkBoundaryTest.await(access.creationScope());var target=ChildSessionTarget.of("memory-target",counted,ParentScopeRef.of(scope.scope()),CreateSessionRequest.defaults(),RunLimits.defaults());assertEquals(0,scopeReads.get(),"Host value construction must not perform I/O");
   try(var runtime=new ChildSessionRuntime(new ChildSessionOptions(List.of(target),1,2))){f.parent.childWork=new LocalChildWork(f.parent,runtime);var turn=f.start();assertTrue(f.entered.await(5,TimeUnit.SECONDS));var receipt=f.parent.childWork.submit(turn,new ChildSubmitRequest(new ChildDestination.NewSession(target.ref()),SubmitRequest.text("goal")),"unsupported-target",f.parent.actor,()->{});LocalChildWorkBoundaryTest.until(()->f.parent.childWork.observe(receipt.commandRef()).failureCode().isPresent());assertEquals("CHILD_MEMORY_UNSUPPORTED",f.parent.childWork.observe(receipt.commandRef()).failureCode().orElseThrow());assertSame(receipt,f.parent.commands.get("unsupported-target").original);assertEquals(0,creates.get());assertEquals(1,scopeReads.get());}
  }
 }
}
