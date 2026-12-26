package io.github.ohyusu.longo.harness.session;
import io.github.ohyusu.longo.protocol.decode.MemoryReader;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.harness.context.*;
import io.github.ohyusu.longo.harness.step.*;
import java.util.*;

/** Owner-minted actual Step fence. It never executes a network operation under a lock. */
final class LocalMemorySources implements StepSourceResolver {
 final AgentSession session;final AgentSession.TurnEntry turn;final LocalMemoryProjection memory;
 LocalMemorySources(AgentSession session,AgentSession.TurnEntry turn){this.session=session;this.turn=turn;this.memory=Objects.requireNonNull(session.memory);}
 @Override public PreparedSourceContext prepare(HarnessStepContext original){synchronized(session.lock){synchronized(memory.lock){
  exact(original);boolean memoryAllowed;try{turn.memoryAuthorization.run();memoryAllowed=true;}catch(RuntimeException denied){memoryAllowed=false;}var history=new ArrayList<MessageSourceLineage>();
  for(var message:original.conversation()){
   if(message.role()==MessageRole.SYSTEM)continue;
   var owned=session.memoryLineage.get(message.id());
   var entry=session.committed.stream().filter(e->e.message().id().equals(message.id())).findFirst().orElseThrow(()->unavailable("memory.provenance-unavailable"));
   var retained=owned==null?null:verify(session,entry,owned);
   if(retained==null||!retained.messageDigest().equals(SourceMessageDigests.messageDigest(message)))throw unavailable("memory.provenance-unavailable");
   boolean current=(retained.claims().isEmpty()||memoryAllowed)&&memory.reason(retained.claims(),session.now())==null;
   history.add(new MessageSourceLineage(message.id(),retained.messageDigest(),retained.materialRef(),retained.claims(),current,safe(message)));
  }
  var projection=SourceHistoryProjection.project(original.conversation(),history);
  var selected=new LinkedHashSet<MemoryClaimVersion>();projection.history().forEach(v->selected.addAll(v.claims()));turn.memoryUse.ifPresent(v->{if(!v.scope().equals(memory.scope))throw unavailable("memory.scope-mismatch");selected.addAll(v.claims());});
  if(selected.size()>128)throw unavailable("memory.source-closure-capacity");
  if(!selected.isEmpty())useAuthority();try{memory.requireValid(selected,session.now());}catch(SessionCommandRejectedException invalid){throw unavailable(invalid.code());}
  var items=new ArrayList<ResolvedContextItem>();
  for(var claim:memory.claims(turn.memoryUse.map(MemoryUse::claims).orElse(List.of()),session.now())){
   String json=new String(InternalMaterialCodec.encode(MemoryCodec.claim(claim),1_048_576).bytes(),StandardCharsets.UTF_8);
   items.add(new ResolvedContextItem(ContributionIdentity.of("memory",claim.version().materialRef()),ContextItem.builder(claim.version().materialRef(),json,claim.recordedAt()).build()));
  }
  var context=HarnessStepContext.builder(original.agentId(),original.runId(),original.turnId(),original.deadline()).sessionId(original.sessionId().orElseThrow()).providerTurnNumber(original.providerTurnNumber()).conversation(projection.conversation()).priorUserMessageIds(original.priorUserMessageIds()).cumulativeUsage(original.cumulativeUsage()).requestMetadata(original.requestMetadata()).runLimits(original.runLimits()).cancellationToken(original.cancellationToken()).build();
  var evidence=new StepSourceEvidence(List.copyOf(selected),memory.closure(selected,session.now()),projection.history(),projection.omitted());evidence.digest();
  return new PreparedSourceContext(context,items,evidence);
 }}}
 @Override public LocalSourcePermit bind(PreparedSourceContext prepared,HarnessStepSnapshot snapshot){synchronized(session.lock){synchronized(memory.lock){exact(prepared.context());var permit=new Permit(prepared,snapshot);turn.sourcePermit=permit;return permit;}}}
 private void exact(HarnessStepContext context){if(session.closed||memory.closed||turn.status.terminal()||session.active!=turn||!context.runId().value().equals(turn.executionId)||context.cancellationToken().isCancellationRequested())throw unavailable("memory.scope-closed");}
 private void useAuthority(){try{turn.memoryAuthorization.run();}catch(RuntimeException denied){throw unavailable("memory.use-forbidden");}}
 private static SessionAppendRejectedException unavailable(String code){return new SessionAppendRejectedException(code,"Original Memory source cannot be used at this boundary");}
 private boolean safe(AgentMessage message){
  if(message.role()==MessageRole.USER||message.role()==MessageRole.SYSTEM)return false;
  if(message.toolCalls().isEmpty()&&message.role()!=MessageRole.TOOL)return true;
  var entry=session.committed.stream().filter(e->e.message().id().equals(message.id())).findFirst().orElse(null);
  var proposal=entry!=null&&message.role()==MessageRole.TOOL?session.toolProposal(entry,List.of()):entry;
  if(proposal==null)return false;
  var sourceTurn=session.turns.values().stream().filter(t->proposal.runId().value().equals(t.executionId)).findFirst().orElse(null);
  if(sourceTurn==null&&session.forkOrigin==null)return false;
  for(int i=0;i<proposal.message().toolCalls().size();i++){
   var call=proposal.message().toolCalls().get(i);
   var proof=sourceTurn==null?session.forkOrigin.tools.get(call.id().value()):sourceTurn.toolSources.get(call.id().value());
   if(proof==null||proof.proposalSequence()!=proposal.sequence()||!proposal.runId().value().equals(proof.executionId())||proof.kind()!=EffectKind.READ_ONLY)return false;
   long resultSequence=proposal.sequence()+i+1;
   var result=session.committed.stream().filter(e->e.sequence()==resultSequence).findFirst().orElse(null);
   if(result==null||session.toolProposal(result,List.of())!=proposal
       ||result.message().toolResult().isEmpty()||result.message().toolResult().get().outcome()!=ToolResult.Outcome.SUCCEEDED)return false;
  }
  return true;
 }
 final class Permit implements LocalSourcePermit {
  final PreparedSourceContext prepared;final HarnessStepSnapshot snapshot;final Set<String> toolAdmissions=new HashSet<>();boolean admitted,observed;String evidenceRef;
  Permit(PreparedSourceContext prepared,HarnessStepSnapshot snapshot){this.prepared=prepared;this.snapshot=snapshot;}
  @Override public StepSourceEvidence sourceEvidence(){return prepared.evidence();}
  private AdmissionDecision check(){
   try{exact(prepared.context());if(!prepared.evidence().claims().isEmpty())useAuthority();memory.requireValid(prepared.evidence().claims(),session.now());return AdmissionDecision.accept();}
   catch(SessionAppendRejectedException failure){return AdmissionDecision.reject(failure.reasonCode(),"Original source permission is unavailable");}
   catch(SessionCommandRejectedException failure){return AdmissionDecision.reject(failure.code(),"Original source is no longer current");}
  }
  @Override public AdmissionDecision admitProvider(ModelRequest request,ModelCallContext context){synchronized(session.lock){synchronized(memory.lock){
   if(admitted||request!=snapshot.providerRequest()||!context.runId().equals(prepared.context().runId())||!context.turnId().equals(prepared.context().turnId())||!context.deadline().equals(prepared.context().deadline()))return AdmissionDecision.reject("memory.step-binding-mismatch","Source permit belongs to another Step");
   var decision=check();if(decision.outcome()==AdmissionDecision.Outcome.ACCEPT){try{var material=InternalMaterialCodec.encode(prepared.evidence().fields(),4_194_304);session.reserveMemoryEvidence(material.byteLength()+8192);evidenceRef=session.retainMemoryMaterial(material,4_194_304);admitted=true;retain("ADOPTED",decision.reasonCode(),null);}catch(SessionAppendRejectedException capacity){return AdmissionDecision.reject(capacity.reasonCode(),capacity.getMessage());}}return decision;
  }}}
  @Override public AdmissionDecision recheckProvider(){synchronized(session.lock){synchronized(memory.lock){
   if(!admitted||observed)return AdmissionDecision.reject("memory.step-binding-mismatch","No original source admission");
   return check();
  }}}
  @Override public AdmissionDecision observeProvider(ModelResponse response){synchronized(session.lock){synchronized(memory.lock){if(!admitted||observed)return AdmissionDecision.reject("memory.step-binding-mismatch","No original source admission");observed=true;var decision=check();if(decision.outcome()==AdmissionDecision.Outcome.ACCEPT){try{int count=Math.addExact(response.message().toolCalls().size(),4);session.reserveMemoryEvidence(4096L*count);session.memoryLineageSlots.merge(evidenceRef,count,Math::addExact);}catch(SessionAppendRejectedException capacity){decision=AdmissionDecision.reject(capacity.reasonCode(),capacity.getMessage());}}retain("RESPONSE_OBSERVED",decision.reasonCode(),response);return decision;}}}
  @Override public AdmissionDecision admitTool(ToolInvocation call,ToolExecutionContext context){synchronized(session.lock){synchronized(memory.lock){if(!admitted||!observed||!call.runId().equals(prepared.context().runId())||!call.turnId().equals(prepared.context().turnId())||!toolAdmissions.add(call.callId().value()))return AdmissionDecision.reject("memory.step-binding-mismatch","Tool does not match original source Step");return check();}}}
  @Override public AdmissionDecision beforeCausalAppend(CausalBoundary boundary,List<SessionEntry> entries){synchronized(session.lock){synchronized(memory.lock){if(!admitted||!observed||entries.stream().anyMatch(e->!e.runId().equals(prepared.context().runId())))return AdmissionDecision.reject("memory.step-binding-mismatch","Commit does not match original source Step");return check();}}}
  private void retain(String phase,String reason,ModelResponse response){var record=new LinkedHashMap<String,Object>();record.put("schema","cfa.memory-adoption/1");record.put("phase",phase);record.put("sessionRef",MemoryCodec.session(session.publicRef));record.put("turnRef",MemoryCodec.turn(TurnRef.of(session.publicRef,turn.turnRef().turnId())));record.put("runId",prepared.context().runId().value());record.put("providerTurnId",prepared.context().turnId().value());record.put("snapshotRef",snapshot.digest());record.put("sourceEvidenceRef",evidenceRef);record.put("reasonCode",reason);if(response!=null){record.put("responseMessageDigest",SourceMessageDigests.messageDigest(response.message()));record.put("usage",Map.of("inputTokens",Long.toString(response.usage().inputTokens()),"outputTokens",Long.toString(response.usage().outputTokens()),"inputTokensReported",response.usage().inputTokensReported(),"outputTokensReported",response.usage().outputTokensReported()));}session.retainMemoryMaterial(InternalMaterialCodec.encode(record,4096),4096);}
 }
 record OwnedLineage(MessageSourceLineage value,String sourceEvidenceRef){}
 static String bytesDigest(byte[] bytes){try{return "sha256:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}}
 static List<MemoryClaimVersion> sourceClaims(AgentSession session,String ref){
  var bytes=session.privateEvidence.get(ref);if(bytes==null||!bytesDigest(bytes).equals(ref))throw unavailable("memory.provenance-unavailable");
  var root=StrictJsonReader.read(bytes,4_194_304).root();
  var raw=root.members().get("claims");if(!(raw instanceof RawJsonValue.ArrayValue array))throw unavailable("memory.provenance-unavailable");
  return array.elements().stream().map(v->{if(!(v instanceof RawJsonValue.ObjectValue o))throw unavailable("memory.provenance-unavailable");return MemoryReader.version(o);}).toList();
 }
 static CanonicalMaterial lineageMaterial(AgentSession session,SessionEntry entry,String sourceRef){return InternalMaterialCodec.encode(Map.of("schema","cfa.owned-message-source/1","sessionRef",MemoryCodec.session(session.forkOrigin==null?session.publicRef:session.forkOrigin.origins.getOrDefault(entry.message().id(),session.publicRef)),"sequence",Long.toString(entry.sequence()),"runId",entry.runId().value(),"messageDigest",SourceMessageDigests.messageDigest(entry.message()),"sourceEvidenceRef",sourceRef),4096);}
 static OwnedLineage committed(AgentSession session,SessionEntry entry,String sourceRef){
  var claims=sourceClaims(session,sourceRef);var material=lineageMaterial(session,entry,sourceRef);int slots=session.memoryLineageSlots.getOrDefault(sourceRef,0);if(slots<1)throw unavailable("memory.provenance-unavailable");
  session.retainMemoryMaterial(material,4096);session.memoryLineageSlots.put(sourceRef,slots-1);
  return new OwnedLineage(new MessageSourceLineage(entry.message().id(),SourceMessageDigests.messageDigest(entry.message()),material.digest(),claims,true,false),sourceRef);
 }
 static MessageSourceLineage verify(AgentSession session,SessionEntry entry,OwnedLineage index){
  var material=lineageMaterial(session,entry,index.sourceEvidenceRef());var actual=session.privateEvidence.get(index.value().materialRef());
  if(!material.digest().equals(index.value().materialRef())||actual==null||!Arrays.equals(actual,material.bytes())||!entry.message().id().equals(index.value().messageId())||!SourceMessageDigests.messageDigest(entry.message()).equals(index.value().messageDigest())||!sourceClaims(session,index.sourceEvidenceRef()).equals(index.value().claims()))throw unavailable("memory.provenance-unavailable");return index.value();
 }
}
