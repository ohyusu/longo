package io.github.ohyusu.longo.harness.session;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.*;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Production projection/codec bounds. Synthetic resolved sources exercise the internal
 * immutable-source seam; separate public consumers validate original source resolution. */
class LocalMemoryProjectionTest {
 static final String DIGEST="sha256:"+"a".repeat(64);
 static final AtomicInteger IDS=new AtomicInteger();
 static AgentModel model(AtomicInteger calls){return new AgentModel(){public String id(){return "memory-bounds";}public ModelCapabilities capabilities(){return ModelCapabilities.toolCallingModel();}public CompletionStage<ModelResponse>generate(ModelRequest r,ModelCallContext c,Consumer<ModelStreamEvent> e){calls.incrementAndGet();return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of("answer"+IDS.incrementAndGet()),"ok",List.of())));}};}
 static final class Fixture implements AutoCloseable{
  final AtomicInteger calls=new AtomicInteger();final AgentSession session;final LocalMemoryProjection memory;
  Fixture(){session=new AgentSession(Agent.builder().id("memory-bounds-agent").instructions("answer").model(model(calls)).build(),AgentHarness.builder().build(),AgentRunnerOptions.defaults(),128);session.bindPublic("incarnation","assembly",session.actor,EffectiveProfile.withMemory(LocalProfiles.create("incarnation",128,32,262144)));memory=new LocalMemoryProjection(new MemoryScopeRef("memory"));session.memory=memory;session.initializeMemory();}
  MemoryClaim write(String key,List<LocalMemoryProjection.ResolvedSource> sources,Optional<MemoryClaimVersion> expected){var request=new MemoryWriteRequest(memory.scope,expected,MemoryWriteRequest.Kind.INFERENCE,"bounded assertion",Optional.empty(),Optional.empty(),sources.stream().map(LocalMemoryProjection.ResolvedSource::ref).toList());var intent=CommandIntentCodec.encode(new CommandIntentInput.ContributeMemory(session.publicRef,session.actor,request,Optional.empty()));var receipt=memory.contribute(session,request,key,intent,sources,()->{});return ((CommandReceipt.MemoryClaimCommitted)receipt.result()).claim();}
  public void close(){session.close();}
 }
 static LocalMemoryProjection.ResolvedSource source(int id,List<MemoryClaimVersion> inherited){var s=SessionRef.of("source-scope-"+id,"source-session-"+id);var ref=new MemorySourceRef.OutputSource(TurnRef.of(s,"source-turn-"+id),OutputRef.of("source-output-"+id,OutputRef.Kind.MESSAGE,DIGEST,7,"application/json"));return new LocalMemoryProjection.ResolvedSource(ref,DIGEST,MemorySourceBinding.Origin.ASSISTANT_OUTPUT,inherited);}
 @Test void sharedAncestorDagValidatesEachExactRevisionOnlyOnce()throws Exception{
  try(var f=new Fixture()){
   List<MemoryClaimVersion> versions=new ArrayList<>();for(int n=0;n<60;n++){var parents=n<2?List.<MemoryClaimVersion>of():List.of(versions.get(n-1),versions.get(n-2));versions.add(f.write("dag"+n,List.of(source(n,parents)),Optional.empty()).version());}
   class CountingMap extends LinkedHashMap<MemoryClaimVersion,LocalMemoryProjection.ClaimRoot>{int reads;CountingMap(){super(f.memory.revisions);}@Override public LocalMemoryProjection.ClaimRoot get(Object key){reads++;return super.get(key);}}
   var roots=new CountingMap();var method=LocalMemoryProjection.class.getDeclaredMethod("valid",MemoryClaimVersion.class,Instant.class,Map.class,Map.class,Map.class,Set.class,Set.class,Set.class);method.setAccessible(true);var verified=new HashSet<MemoryClaimVersion>();var actualSources=new HashSet<MemorySourceRef>();
   assertNull(method.invoke(f.memory,versions.get(59),Instant.now(),roots,f.memory.latest,f.memory.sources,new HashSet<>(),actualSources,verified));assertEquals(60,roots.reads);assertEquals(60,verified.size());assertEquals(60,actualSources.size());assertEquals(0,f.calls.get());
  }
 }
 @Test void retainedReferenceAndCanonicalPageBoundsRejectBeforeOriginalCommandMutation(){
  try(var f=new Fixture()){
   List<MemoryClaimVersion> independent=new ArrayList<>();for(int n=0;n<63;n++)independent.add(f.write("base"+n,List.of(source(n,List.of())),Optional.empty()).version());
   var target=f.write("target",List.of(source(100,List.of())),Optional.empty());List<LocalMemoryProjection.ResolvedSource> expanded=new ArrayList<>();for(int n=0;n<8;n++)expanded.add(source(200+n,independent));
   int accepted=0;boolean rejected=false;for(int n=0;n<30;n++){
    long revision=f.memory.revision;int commands=f.session.commands.size();var old=target.version();
    try{target=f.write("correction"+n,expanded,Optional.of(old));accepted++;}
    catch(SessionCapacityException capacity){assertEquals(revision,f.memory.revision);assertEquals(commands,f.session.commands.size());assertEquals(old,f.memory.latest.get(old.claim()));assertFalse(f.session.commands.containsKey("correction"+n));rejected=true;break;}
   }
   assertTrue(rejected);assertTrue(accepted>0&&accepted<=16);assertTrue(MemoryCodec.encode(f.memory.observe(f.session.publicRef,f.session.now())).byteLength()<=3_145_728);
  }
 }
 @Test void allFirstRevocationsOfMaximumWidthOutputSourcesFitReservedOneMiB(){
  try(var f=new Fixture()){
   String wide="x".repeat(256);for(int n=0;n<256;n++){
    var original=SessionRef.of(wide,wide);var ref=new MemorySourceRef.OutputSource(TurnRef.of(original,wide),OutputRef.of("x".repeat(252)+String.format("%04d",n),OutputRef.Kind.MESSAGE,DIGEST,Long.MAX_VALUE,"application/"+"x".repeat(244)));
    var resolved=new LocalMemoryProjection.ResolvedSource(ref,DIGEST,MemorySourceBinding.Origin.ASSISTANT_OUTPUT,List.of());var request=new MemoryRevokeRequest(f.memory.scope,ref,0);var intent=CommandIntentCodec.encode(new CommandIntentInput.RevokeMemorySource(f.session.publicRef,f.session.actor,request,Optional.empty()));f.memory.revoke(f.session,request,"revoke"+n,intent,resolved,()->{});
   }
   var view=f.memory.observe(f.session.publicRef,f.session.now());assertEquals(256,view.sources().size());assertTrue(view.sources().stream().allMatch(MemoryScopeResponse.SourceState::revoked));long bytes=MemoryCodec.encode(view).byteLength();assertTrue(bytes<1_048_576,"Actual complete maximum-width tombstones: "+bytes);assertEquals(256,f.memory.revocations);
  }
 }
 @Test void exhaustedEvidenceReservationsRejectBeforeActualProviderAndRetainOriginalInput()throws Exception{
  try(var f=new Fixture()){
   synchronized(f.session.lock){f.session.reserveMemoryEvidence(16_777_216-f.session.memoryEvidenceAllocated);}
   var accepted=f.session.submit(SubmitRequest.text("independent input"),"submit",f.session.actor,()->{},()->{},()->{});var turn=((CommandReceipt.TurnAccepted)accepted.result()).turnRef();var result=f.session.completion(turn.turnId()).toCompletableFuture().get(8,TimeUnit.SECONDS);
   assertEquals(TurnStatus.FAILED,result.status());assertEquals(0,f.calls.get());synchronized(f.session.lock){assertTrue(f.session.committed.stream().anyMatch(e->e.message().role()==MessageRole.USER));assertFalse(f.session.committed.stream().anyMatch(e->e.message().role()==MessageRole.ASSISTANT));assertEquals(16_777_216,f.session.memoryEvidenceAllocated);}
  }
 }
}
