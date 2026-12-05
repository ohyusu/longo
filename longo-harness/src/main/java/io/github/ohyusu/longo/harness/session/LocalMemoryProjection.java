package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import java.nio.charset.StandardCharsets;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.api.message.MessageRole;
import java.time.Instant;
import java.util.*;

/** One shared bounded projection rooted exclusively in original Session command results. */
final class LocalMemoryProjection {
 final Object lock=new Object();final MemoryScopeRef scope;
 final Map<MemoryClaimVersion,ClaimRoot> revisions=new LinkedHashMap<>();
 final Map<MemoryClaimRef,MemoryClaimVersion> latest=new LinkedHashMap<>();
 final Map<MemorySourceRef,SourceRoot> sources=new LinkedHashMap<>();
 // References to the exact original Session receipts; no keys or independent command authority.
 final List<OriginalRoot> originalRoots=new ArrayList<>();
 long revision;int contributions,revocations;long textBytes;boolean closed;
 record ClaimRoot(CommandReceipt receipt,MemoryClaim claim,long revision){}
 record SourceRoot(MemorySourceBinding original,long revision,long memoryRevision,CommandReceipt revocation,LocalMemorySourceFence contextSource){}
 record OriginalRoot(CommandReceipt receipt,List<ResolvedSource> sources){OriginalRoot{Objects.requireNonNull(receipt);sources=List.copyOf(sources);}}
 record ResolvedSource(MemorySourceRef ref,String material,MemorySourceBinding.Origin origin,List<MemoryClaimVersion> inherited,LocalMemorySourceFence contextSource){
  ResolvedSource{Objects.requireNonNull(ref);Objects.requireNonNull(material);Objects.requireNonNull(origin);inherited=List.copyOf(inherited);Objects.requireNonNull(contextSource);}
  ResolvedSource(MemorySourceRef ref,String material,MemorySourceBinding.Origin origin,List<MemoryClaimVersion> inherited){this(ref,material,origin,inherited,LocalMemorySourceFence.NONE);}
 }
 LocalMemoryProjection(MemoryScopeRef scope){this.scope=scope;}
 void close(){synchronized(lock){closed=true;}}
 static SessionCommandRejectedException reject(String code){return new SessionCommandRejectedException(code);}
 static void open(AgentSession s){if(s.closed||s.sealed)throw reject("SESSION_SEALED");}
 void currentScope(MemoryScopeRef exact){checkIndex();if(closed)throw reject("SCOPE_UNAVAILABLE");if(!scope.equals(exact))throw reject("PRECONDITION_FAILED");}

 CommandReceipt contribute(AgentSession s,MemoryWriteRequest request,String key,CanonicalMaterial intent,List<ResolvedSource> resolved,Runnable authorization){
  synchronized(s.lock){synchronized(lock){authorization.run();var previous=s.previous(key,intent.digest());if(previous!=null)return previous.original;open(s);if(s.newWorkClosed)throw reject("SESSION_NEW_WORK_CLOSED");currentScope(request.scope());
   if(contributions>=128||revisions.size()>=128||textBytes+request.text().getBytes(StandardCharsets.UTF_8).length>524288)throw new SessionCapacityException();
   var command=CommandRef.of(s.publicRef.scope(),"command_"+UUID.randomUUID());var at=s.now();
   var ref=request.expected().map(MemoryClaimVersion::claim).orElseGet(()->new MemoryClaimRef(scope,command));long claimRevision=1;
   if(request.expected().isPresent()){var old=request.expected().get();if(!old.equals(latest.get(ref))||!revisions.containsKey(old))throw reject("PRECONDITION_FAILED");claimRevision=old.revision()+1;}
   else if(latest.size()>=64)throw new SessionCapacityException();
   var bindings=new ArrayList<MemorySourceBinding>();var newSources=new LinkedHashMap<MemorySourceRef,SourceRoot>();
   for(var source:resolved){if(!request.sources().contains(source.ref()))throw reject("MATERIAL_UNAVAILABLE");var retained=sources.get(source.ref());
    if(retained!=null&&(retained.revocation()!=null||!retained.original().materialRef().equals(source.material())||!retained.original().inheritedClaims().equals(source.inherited())||!retained.contextSource().sameSource(source.contextSource())))throw reject("PRECONDITION_FAILED");
    if(source.inherited().stream().anyMatch(v->v.claim().equals(ref)))throw reject("PRECONDITION_FAILED");
    requireValid(source.inherited(),at);
    try{source.contextSource().requireCurrent(at);}catch(RuntimeException invalid){throw reject("memory.source-invalidated");}
    var binding=new MemorySourceBinding(source.ref(),source.material(),retained==null?1:retained.revision(),source.origin(),source.inherited());bindings.add(binding);
    if(retained==null)newSources.put(source.ref(),new SourceRoot(binding,1,revision+1,null,source.contextSource()));
   }
   if(bindings.size()!=request.sources().size()||sources.size()+newSources.size()>256)throw new SessionCapacityException();
   var material=MemoryCodec.claimMaterial(ref,claimRevision,request.kind(),request.text(),request.validFrom(),request.validUntil(),at,command,bindings);
   var claim=new MemoryClaim(new MemoryClaimVersion(ref,claimRevision,material.digest()),request.kind(),request.text(),request.validFrom(),request.validUntil(),at,command,bindings);
   var result=new CommandReceipt.MemoryClaimCommitted(s.publicRef,claim,revision+1);
   var receipt=CommandReceipt.of(command,CommandReceipt.Kind.CONTRIBUTE_MEMORY,IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION,intent.digest()),s.revision+1,at,s.profile,result);
   var proposedClaims=new LinkedHashMap<>(revisions);proposedClaims.put(claim.version(),new ClaimRoot(receipt,claim,revision+1));var proposedLatest=new LinkedHashMap<>(latest);proposedLatest.put(ref,claim.version());var proposedSources=new LinkedHashMap<>(sources);proposedSources.putAll(newSources);
   long dependencyReferences=proposedClaims.values().stream().flatMap(x->x.claim().sources().stream()).mapToLong(x->x.inheritedClaims().size()).sum();
   if(dependencyReferences>8192)throw new SessionCapacityException();
   // Reserve one MiB for every possible tombstone and changing bounded observation metadata.
   if(encoded(s.publicRef,at,revision+1,proposedClaims,proposedLatest,proposedSources).byteLength()>3_145_728)throw new SessionCapacityException();
   var entry=new AgentSession.CommandEntry(null,null,receipt,intent);
   s.commands.put(key,entry);originalRoots.add(new OriginalRoot(receipt,resolved));revisions.putAll(proposedClaims);latest.put(ref,claim.version());sources.putAll(newSources);revision++;contributions++;textBytes+=request.text().getBytes(StandardCharsets.UTF_8).length;s.append(null,"command.accepted",entry);return receipt;
  }}
 }
 CommandReceipt revoke(AgentSession s,MemoryRevokeRequest request,String key,CanonicalMaterial intent,ResolvedSource resolved,Runnable authorization){
  synchronized(s.lock){synchronized(lock){authorization.run();var previous=s.previous(key,intent.digest());if(previous!=null)return previous.original;open(s);currentScope(request.scope());
   var old=sources.get(request.source());if((old==null?0:old.revision())!=request.expectedSourceRevision()||old!=null&&old.revocation()!=null)throw reject("PRECONDITION_FAILED");
   if(!resolved.ref().equals(request.source())||old!=null&&!old.original().materialRef().equals(resolved.material()))throw reject("MATERIAL_UNAVAILABLE");
   if(revocations>=256||old==null&&sources.size()>=256)throw new SessionCapacityException();
   long next=old==null?1:old.revision()+1;var result=new CommandReceipt.MemorySourceRevoked(s.publicRef,scope,request.source(),resolved.material(),next,revision+1);
   var receipt=s.original(CommandReceipt.Kind.REVOKE_MEMORY_SOURCE,result,intent);
   var binding=old==null?new MemorySourceBinding(request.source(),resolved.material(),1,resolved.origin(),resolved.inherited()):old.original();
   var state=new SourceRoot(binding,next,revision+1,receipt,old==null?resolved.contextSource():old.contextSource());var proposed=new LinkedHashMap<>(sources);proposed.put(request.source(),state);
   encoded(s.publicRef,s.now(),revision+1,revisions,latest,proposed); // never truncate COMPLETE coverage
   var entry=new AgentSession.CommandEntry(null,null,receipt,intent);s.commands.put(key,entry);originalRoots.add(new OriginalRoot(receipt,List.of(resolved)));sources.put(request.source(),state);revision++;revocations++;s.append(null,"command.accepted",entry);return receipt;
  }}
 }
 MemoryScopeResponse observe(SessionRef session,Instant now){synchronized(lock){checkIndex();return response(session,now,revision,revisions,latest,sources);}}
 private CanonicalMaterial encoded(SessionRef session,Instant at,long rev,Map<MemoryClaimVersion,ClaimRoot> claims,Map<MemoryClaimRef,MemoryClaimVersion> current,Map<MemorySourceRef,SourceRoot> roots){try{return MemoryCodec.encode(response(session,at,rev,claims,current,roots));}catch(IllegalArgumentException bound){throw new SessionCapacityException();}}
 private MemoryScopeResponse response(SessionRef session,Instant at,long rev,Map<MemoryClaimVersion,ClaimRoot> claims,Map<MemoryClaimRef,MemoryClaimVersion> current,Map<MemorySourceRef,SourceRoot> roots){
  var verified=new HashSet<MemoryClaimVersion>();var allSources=new HashSet<MemorySourceRef>();
  var claimViews=claims.values().stream().map(x->{var reason=valid(x.claim().version(),at,claims,current,roots,new HashSet<>(),allSources,verified);return new MemoryScopeResponse.ClaimState(x.claim(),x.revision(),x.claim().version().equals(current.get(x.claim().version().claim())),reason==null,Optional.ofNullable(reason));}).toList();
  var sourceViews=roots.values().stream().map(x->new MemoryScopeResponse.SourceState(x.original().source(),x.original().materialRef(),x.revision(),x.memoryRevision(),x.revocation()!=null,Optional.ofNullable(x.revocation()).map(CommandReceipt::commandRef))).toList();
  return new MemoryScopeResponse(session,scope,ReadCut.of(scope.value(),rev,"memory-view",at),claimViews,sourceViews,closed);
 }
 void requireValid(Collection<MemoryClaimVersion> selected,Instant at){checkIndex();var sourceSet=new HashSet<MemorySourceRef>();var verified=new HashSet<MemoryClaimVersion>();for(var version:selected){var code=valid(version,at,revisions,latest,sources,new HashSet<>(),sourceSet,verified);if(code!=null)throw reject(code);}if(sourceSet.size()>256)throw reject("PRECONDITION_FAILED");}
 String reason(Collection<MemoryClaimVersion> selected,Instant at){try{requireValid(selected,at);return null;}catch(SessionCommandRejectedException e){return e.code();}}
 private String valid(MemoryClaimVersion v,Instant at,Map<MemoryClaimVersion,ClaimRoot> claims,Map<MemoryClaimRef,MemoryClaimVersion> current,Map<MemorySourceRef,SourceRoot> roots,Set<MemoryClaimVersion> visiting,Set<MemorySourceRef> sourceSet,Set<MemoryClaimVersion> verified){
  if(closed)return "memory.scope-closed";if(!v.claim().scope().equals(scope)||!v.equals(current.get(v.claim())))return "memory.source-invalidated";
  if(verified.contains(v))return null;
  var root=claims.get(v);if(root==null||!(root.receipt().result() instanceof CommandReceipt.MemoryClaimCommitted r)||!r.claim().equals(root.claim())||r.memoryRevision()!=root.revision())return "memory.provenance-unavailable";
  var claim=root.claim();if(!visiting.add(v))return "memory.provenance-unavailable";
  if(claim.validFrom().isPresent()&&at.isBefore(claim.validFrom().get())||claim.validUntil().isPresent()&&!at.isBefore(claim.validUntil().get()))return "memory.source-invalidated";
  for(var source:claim.sources()){var actual=roots.get(source.source());if(actual==null||actual.revocation()!=null||actual.revision()!=source.revision()||!actual.original().equals(source))return "memory.source-invalidated";if(!sourceSet.contains(source.source())){try{actual.contextSource().requireCurrent(at);}catch(RuntimeException invalid){return "memory.source-invalidated";}sourceSet.add(source.source());}if(sourceSet.size()>256)return "memory.source-closure-capacity";for(var inherited:source.inheritedClaims()){var failure=valid(inherited,at,claims,current,roots,visiting,sourceSet,verified);if(failure!=null)return failure;}}
  visiting.remove(v);verified.add(v);return null;
 }
 List<MemoryClaim> claims(Collection<MemoryClaimVersion> selected,Instant now){synchronized(lock){requireValid(selected,now);return selected.stream().map(v->revisions.get(v).claim()).toList();}}
 List<MemorySourceBinding> closure(Collection<MemoryClaimVersion> selected,Instant now){synchronized(lock){requireValid(selected,now);var out=new LinkedHashMap<MemorySourceRef,MemorySourceBinding>();var seen=new HashSet<MemoryClaimVersion>();for(var v:selected)collect(v,out,seen);return List.copyOf(out.values());}}
 private void collect(MemoryClaimVersion v,Map<MemorySourceRef,MemorySourceBinding> out,Set<MemoryClaimVersion> seen){if(!seen.add(v))return;for(var source:revisions.get(v).claim().sources()){out.put(source.source(),source);for(var x:source.inheritedClaims())collect(x,out,seen);}}
 void checkIndex(){
  if(originalRoots.size()!=revision||originalRoots.size()!=contributions+revocations)throw reject("MATERIAL_UNAVAILABLE");
  var claims=new LinkedHashMap<MemoryClaimVersion,ClaimRoot>();var current=new LinkedHashMap<MemoryClaimRef,MemoryClaimVersion>();var sourceRoots=new LinkedHashMap<MemorySourceRef,SourceRoot>();int writes=0,withdrawals=0;long seq=0;
  for(var original:originalRoots){seq++;var receipt=original.receipt();
   if(receipt.result() instanceof CommandReceipt.MemoryClaimCommitted c){
    if(c.memoryRevision()!=seq||!c.claim().version().claim().scope().equals(scope)||original.sources().size()!=c.claim().sources().size())throw reject("MATERIAL_UNAVAILABLE");
    writes++;claims.put(c.claim().version(),new ClaimRoot(receipt,c.claim(),seq));current.put(c.claim().version().claim(),c.claim().version());
    for(int i=0;i<c.claim().sources().size();i++){
     var source=c.claim().sources().get(i);var evidence=original.sources().get(i);
     if(!matches(source,evidence))throw reject("MATERIAL_UNAVAILABLE");
     var prior=sourceRoots.get(source.source());
     if(prior==null)sourceRoots.put(source.source(),new SourceRoot(source,source.revision(),seq,null,evidence.contextSource()));
     else if(!prior.original().equals(source)||prior.revocation()!=null||!prior.contextSource().sameSource(evidence.contextSource()))throw reject("MATERIAL_UNAVAILABLE");
    }
   }else if(receipt.result() instanceof CommandReceipt.MemorySourceRevoked v){
    if(v.memoryRevision()!=seq||!v.memoryScope().equals(scope)||original.sources().size()!=1)throw reject("MATERIAL_UNAVAILABLE");
    var evidence=original.sources().get(0);if(!evidence.ref().equals(v.source())||!evidence.material().equals(v.sourceMaterial()))throw reject("MATERIAL_UNAVAILABLE");
    withdrawals++;var old=sourceRoots.get(v.source());
    if(old==null)old=new SourceRoot(new MemorySourceBinding(evidence.ref(),evidence.material(),1,evidence.origin(),evidence.inherited()),1,seq,null,evidence.contextSource());
    else if(!matches(old.original(),evidence)||!old.contextSource().sameSource(evidence.contextSource()))throw reject("MATERIAL_UNAVAILABLE");
    sourceRoots.put(v.source(),new SourceRoot(old.original(),v.sourceRevision(),seq,receipt,old.contextSource()));
   }else throw reject("MATERIAL_UNAVAILABLE");
  }
  if(writes!=contributions||withdrawals!=revocations||!claims.equals(revisions)||!current.equals(latest)||!sourceRoots.equals(sources))throw reject("MATERIAL_UNAVAILABLE");
 }
 private static boolean matches(MemorySourceBinding binding,ResolvedSource source){return binding.source().equals(source.ref())&&binding.materialRef().equals(source.material())&&binding.origin()==source.origin()&&binding.inheritedClaims().equals(source.inherited());}
 static ResolvedSource resolve(AgentSession s,MemorySourceRef ref){
  if(ref instanceof MemorySourceRef.SubmissionSource input){if(!s.publicRef.equals(input.session()))throw reject("MATERIAL_UNAVAILABLE");var original=s.commands.values().stream().filter(x->x.original.commandRef().equals(input.submission())).findFirst().orElseThrow(()->reject("MATERIAL_UNAVAILABLE"));if(original.original.kind()!=CommandReceipt.Kind.SUBMIT)throw reject("MATERIAL_UNAVAILABLE");return new ResolvedSource(ref,original.intent.digest(),MemorySourceBinding.Origin.USER_INPUT,List.of());}
  var output=(MemorySourceRef.OutputSource)ref;if(!output.turn().sessionRef().equals(s.publicRef))throw reject("MATERIAL_UNAVAILABLE");var turn=s.turns.get(output.turn().turnId());if(turn==null||turn.status!=TurnStatus.SUCCEEDED||turn.executionId==null)throw reject("MATERIAL_UNAVAILABLE");
  var entry=s.committed.stream().filter(x->x.runId().value().equals(turn.executionId)&&output.output().outputId().equals("output_"+x.sequence())).findFirst().orElseThrow(()->reject("MATERIAL_UNAVAILABLE"));
  CanonicalMaterial material;MemorySourceBinding.Origin origin;
  if(entry.message().role()==MessageRole.TOOL){material=PublicContentCodec.toolResultPayload(entry.message().toolResultPayload().orElseThrow());origin=MemorySourceBinding.Origin.TOOL_RESULT;}else if(entry.message().role()==MessageRole.ASSISTANT&&!entry.message().content().isEmpty()){material=PublicContentCodec.messagePayload(entry.message().content());origin=MemorySourceBinding.Origin.ASSISTANT_OUTPUT;}else throw reject("MATERIAL_UNAVAILABLE");
  var expected=OutputRef.of("output_"+entry.sequence(),origin==MemorySourceBinding.Origin.TOOL_RESULT?OutputRef.Kind.TOOL_RESULT:OutputRef.Kind.MESSAGE,material.digest(),material.byteLength(),"application/json");if(!expected.equals(output.output()))throw reject("MATERIAL_UNAVAILABLE");
  var lineage=s.memoryLineage.get(entry.message().id());if(lineage==null)throw reject("MATERIAL_UNAVAILABLE");try{
   LocalMemorySources.verify(s,entry,lineage);
   var closure=LocalContextLineage.freeze(s,List.of(entry.message()),List.of());
   if(!closure.operations().isEmpty()&&s.contextWork==null)throw reject("MATERIAL_UNAVAILABLE");
   var fence=closure.operations().isEmpty()?LocalMemorySourceFence.NONE:s.contextWork.memorySourceFence(closure);
   return new ResolvedSource(ref,material.digest(),origin,closure.claims(),fence);
  }catch(SessionAppendRejectedException missing){throw reject("MATERIAL_UNAVAILABLE");}
 }
}
