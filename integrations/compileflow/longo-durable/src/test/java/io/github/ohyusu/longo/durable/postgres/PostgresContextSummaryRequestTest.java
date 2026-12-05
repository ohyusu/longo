package io.github.ohyusu.longo.durable.postgres;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.*;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority.Origin;
import io.github.ohyusu.longo.durable.evidence.*;
import io.github.ohyusu.longo.durable.protocol.*;
import io.github.ohyusu.longo.harness.step.*;
import io.github.ohyusu.longo.harness.context.ContextSummaryCandidate;
import io.github.ohyusu.longo.protocol.runtime.*;
import java.time.*;import java.util.*;
import org.junit.jupiter.api.Test;import static org.junit.jupiter.api.Assertions.*;
class PostgresContextSummaryRequestTest {
 static final String RUN="00000000-0000-0000-0000-000000000001", COMMAND="00000000-0000-0000-0000-000000000002";
 static final Instant NOW=Instant.parse("2026-10-28T00:00:00Z");
 static final List<AgentMessage> PREFIX=List.of(AgentMessage.system(MessageId.of("system"),"Original instructions"),AgentMessage.user(MessageId.of("user"),"Original user"));
 static final Origin ORIGIN=new Origin(1,RUN,"a".repeat(64),NOW.plusSeconds(60));
 static PostgresContextSourceCut cut(){
  var step=new DurableStepEvidence(1,1,1,"b".repeat(64),"c".repeat(64),ContributionIdentity.of("selected","1"),"model",Map.of("temperature",0),AgentObservationCodec.encodeMessages(PREFIX),List.of(),List.of(),StepSourceEvidence.NONE);
  return new PostgresContextSourceCut(1,RUN,"d".repeat(64),"e".repeat(64),"f".repeat(64),"a".repeat(64),AgentObservationCodec.encodeMessages(PREFIX),step.encode(),AgentRunLimitsCodec.encode(RunLimits.defaults()),ORIGIN.deadline());
 }
 static PostgresContextSummaryRequest request(){return new PostgresContextSummaryRequest(1,PostgresContextSummaryRequest.SCHEMA,ORIGIN,"scope","session","turn",COMMAND,"a".repeat(64),new IntentActor("issuer","actor",ActorKind.HUMAN),"summary","generation","Summarize faithfully","context_"+COMMAND,cut(),256,0,0,null,ORIGIN.deadline(),ORIGIN.deadline().plusSeconds(60),EffectiveProfile.ContextLimits.standard());}
 @Test void exactRequestOwnsOriginalCanonicalPrefixOptionsAndNoTools(){var r=request();var model=r.modelRequest();assertTrue(model.tools().isEmpty());assertEquals(Map.of("temperature",0),model.options());assertEquals(MessageRole.SYSTEM,model.messages().get(0).role());assertEquals(MessageRole.USER,model.messages().get(1).role());assertTrue(model.messages().get(1).requireTextOnly().contains("Original user"));assertEquals(RunId.of(RUN),r.modelContext(()->false).runId());assertEquals(TurnId.of("context_"+COMMAND),r.modelContext(()->false).turnId());}
 @Test void evidenceRoundTripRebuildsSameRequestAndTypedSource(){var docs=new EvidenceDocuments(new TestEvidenceStore());var original=request();var ref=docs.save(original);var restored=docs.read(ref,PostgresContextSummaryRequest.class);assertEquals(original,restored);assertEquals(original.modelRequest(),restored.modelRequest());assertEquals(original.sourceCut().step().sourceEvidence(),restored.sourceCut().step().sourceEvidence());assertEquals(ref,docs.save(restored));}
 @Test void sourceMustContainSelectedNonSystemPrefix(){var c=cut();assertThrows(IllegalArgumentException.class,()->new PostgresContextSourceCut(1,RUN,c.bindingDigest(),c.inputFrameRef(),c.sourceFrameRef(),c.selectedProofRef(),AgentObservationCodec.encodeMessages(PREFIX.subList(0,1)),c.selectedStep(),c.runLimits(),c.runDeadline()));}
 @Test void stableCallCannotBeReplacedOrDeadlineExtended(){var r=request();assertThrows(IllegalArgumentException.class,()->copy(r,"another-call",r.deadline()));assertThrows(IllegalArgumentException.class,()->copy(r,r.logicalCallId(),r.deadline().plusMillis(1)));}
 @Test void summaryProjectionPreservesNewSystemIdentityAndCompleteSuffix(){var candidate=ContextSummaryCandidate.fromResponse(PREFIX,ModelResponse.completed(AgentMessage.assistant(MessageId.of("response"),"Compact",List.of())),256);var suffix=AgentMessage.user(MessageId.of("later"),"Keep complete suffix");var current=List.of(AgentMessage.system(MessageId.of("new-system"),"Original instructions"),PREFIX.get(1),suffix);var projected=candidate.project(current,MessageId.of("summary-result"),Map.of());assertEquals(List.of(current.get(0),AgentMessage.context(MessageId.of("summary-result"),"Compact",Map.of()),suffix),projected);assertThrows(IllegalArgumentException.class,()->candidate.project(List.of(current.get(0),AgentMessage.user(MessageId.of("user"),"changed"),suffix),MessageId.of("summary-result"),Map.of()));}
 @Test void candidateRejectsNonCompleteOrToolAuthority(){var response=new ModelResponse(AgentMessage.assistant(MessageId.of("response"),"Compact",List.of()),Optional.empty(),ModelResponseStatus.INCOMPLETE,"limit",ModelUsage.unreported(),Map.of());assertThrows(IllegalArgumentException.class,()->ContextSummaryCandidate.fromResponse(PREFIX,response,256));}
 @Test void fullTypedSourcesSurviveDocumentRoundTrip(){
  var base=cut();var op=new ContextOperationEvidence(ContextOperationEvidence.Kind.RETRIEVAL,CommandRef.of("scope","prior"),"sha256:"+"1".repeat(64),"sha256:"+"2".repeat(64),1,MessageId.of("context"),"sha256:"+"3".repeat(64),List.of());
  var evidence=new StepSourceEvidence(List.of(),List.of(),List.of(new MessageSourceLineage(MessageId.of("prior-assistant"),"sha256:"+"4".repeat(64),"sha256:"+"5".repeat(64),List.of(),true,true)),List.of(),List.of(op));
  var old=base.step();var step=new DurableStepEvidence(1,old.providerTurn(),old.runtimeGeneration(),old.runtimeCapabilityDigest(),old.stepDigest(),old.modelProvider(),old.modelId(),old.modelOptions(),old.conversation(),old.tools(),old.problems(),evidence);
  var cut=new PostgresContextSourceCut(1,base.runId(),base.bindingDigest(),base.inputFrameRef(),base.sourceFrameRef(),base.selectedProofRef(),base.canonicalPrefix(),step.encode(),base.runLimits(),base.runDeadline());
  var docs=new EvidenceDocuments(new TestEvidenceStore());var restored=docs.read(docs.save(cut),PostgresContextSourceCut.class);
  assertEquals(evidence,restored.step().sourceEvidence());assertTrue(restored.step().sourceEvidence().history().get(0).current());assertTrue(restored.step().sourceEvidence().history().get(0).safeToOmit());
 }
 @Test void originalFailureEnvelopeRetainsCodeWithoutChangingRetrievalCapture(){
  var captured=new PostgresSessionContextOperations.Captured(1,"a".repeat(64),COMMAND,DurableContextControllerAuthority.Disposition.FAILED,null,null,NOW);
  var value=new PostgresSessionContextOperations.SummaryCaptured(1,captured,"MODEL_COST_BOUND_VIOLATED");var docs=new EvidenceDocuments(new TestEvidenceStore());
  assertEquals(value,docs.read(docs.save(value),PostgresSessionContextOperations.SummaryCaptured.class));
  assertEquals(captured,docs.read(docs.save(captured),PostgresSessionContextOperations.Captured.class));
 }
 @Test void originalFrameLimitsMatchFrozenCutAfterActualEvidenceRoundTrip(){
  var cut=cut();var store=new TestEvidenceStore();var docs=new EvidenceDocuments(store);
  var frame=new DurableAgentFrame(DurableAgentFrame.SCHEMA_VERSION,cut.bindingDigest(),Map.of("messages",cut.canonicalPrefix()),cut.runId(),cut.runDeadline().toString(),cut.runLimits(),Map.of(),cut.selectedStep(),Map.of(),Map.of(),Map.of(),false,false,0,Map.of(),0,Map.of(),Map.of(),List.of(),DurableAgentOutcome.active(),null,null,new DurableAgentInteractions(0,Map.of()));
  var retained=docs.read(docs.save(frame),DurableAgentFrame.class);var frozen=docs.read(docs.save(cut),PostgresContextSourceCut.class);
  assertNotEquals(retained.runLimits(),frozen.runLimits());
  assertEquals(Integer.class,retained.runLimits().get("maxInputTokens").getClass());assertEquals(Long.class,frozen.runLimits().get("maxInputTokens").getClass());
  assertArrayEquals(store.get(docs.save(retained.runLimits())),store.get(docs.save(frozen.runLimits())));
  assertTrue(PostgresContextAdoptions.sameRunLimits(retained.runLimits(),frozen.runLimits()));
  assertEquals(retained.bindingDigest(),frozen.bindingDigest());assertEquals(retained.deadlineBound(),frozen.runDeadline());assertEquals(DurableStepEvidence.decode(retained.currentStep()),frozen.step());
  assertEquals(AgentObservationCodec.encodeMessages(AgentObservationCodec.decodeMessages(retained.agentState().get("messages"))),frozen.canonicalPrefix());
 }
 @Test void sourceLimitComparisonNeverAcceptsChangedMissingOrUnknownLimits(){
  var frozen=cut().runLimits();var changed=new LinkedHashMap<String,Object>(frozen);changed.put("maxInputTokens",999999L);
  assertFalse(PostgresContextAdoptions.sameRunLimits(changed,frozen));
  changed.put("maxInputTokens",frozen.get("maxInputTokens"));changed.put("maxDuration","PT1M");assertFalse(PostgresContextAdoptions.sameRunLimits(changed,frozen));
  var missing=new LinkedHashMap<String,Object>(frozen);missing.remove("maxCost");assertThrows(IllegalArgumentException.class,()->PostgresContextAdoptions.sameRunLimits(missing,frozen));
  var extra=new LinkedHashMap<String,Object>(frozen);extra.put("ignored",1);assertThrows(IllegalArgumentException.class,()->PostgresContextAdoptions.sameRunLimits(extra,frozen));
 }
 private static PostgresContextSummaryRequest copy(PostgresContextSummaryRequest r,String call,Instant deadline){return new PostgresContextSummaryRequest(1,r.schema(),r.origin(),r.commandScope(),r.sessionId(),r.turnId(),r.commandId(),r.ownerBindingRef(),r.actor(),r.policyId(),r.policyGeneration(),r.instructions(),call,r.sourceCut(),r.maxSummaryCharacters(),r.expectedContextRevision(),r.expectedHistoryHead(),r.requestedDeadline(),deadline,r.candidateExpiresAt(),r.limits());}
}
