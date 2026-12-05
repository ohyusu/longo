package io.github.ohyusu.longo.protocol.decode;

import java.security.MessageDigest;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.profile.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.protocol.json.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ContextOperationContractTest {
    static final int CAP=1_048_576;
    static final String A="sha256:"+"a".repeat(64), B="sha256:"+"b".repeat(64), C="sha256:"+"c".repeat(64);
    static final SessionRef SESSION=SessionRef.of("scope-A","session-A");
    static final TurnRef ORIGIN=TurnRef.of(SESSION,"origin-T");
    static final CommandRef COMMAND=CommandRef.of("scope-A","prepare-Q");
    static final CommandIntentInput.IntentActor ACTOR=new CommandIntentInput.IntentActor("issuer-A","subject-A",CommandIntentInput.ActorKind.HUMAN);
    static final Instant AT=Instant.parse("2026-10-27T01:00:00Z"), DEADLINE=AT.plusSeconds(60);
    // Independent wire declarations; none of these bytes come from the implementation writer.
    static final String SUMMARY="{\"expectedContextRevision\":\"9007199254740993\",\"expectedHistoryHead\":\"9223372036854775807\",\"kind\":\"SUMMARY\",\"maxSummaryCharacters\":\"1024\",\"originTurn\":{\"sessionRef\":{\"scope\":\"scope-A\",\"sessionId\":\"session-A\"},\"turnId\":\"origin-T\"},\"policyId\":\"host-summary\",\"schema\":\"cfa.context-preparation/1\"}";
    static final String RETRIEVAL="{\"deadline\":\"2026-10-27T01:01:00.000000Z\",\"expectedContextRevision\":\"0\",\"expectedHistoryHead\":\"7\",\"kind\":\"RETRIEVAL\",\"maxItems\":\"4\",\"originTurn\":{\"sessionRef\":{\"scope\":\"scope-A\",\"sessionId\":\"session-A\"},\"turnId\":\"origin-T\"},\"policyId\":\"host-documents\",\"query\":\"上海🙂\",\"schema\":\"cfa.context-preparation/1\"}";

    @Test void independentSummaryAndRetrievalBytesPreserveWideCountsAndUnicode() {
        for(String vector:List.of(SUMMARY,RETRIEVAL)) {
            var decoded=read(vector,new CommandReadContext.PrepareContext(SESSION,ACTOR,Optional.empty()));
            assertArrayEquals(bytes(vector),CommandIntentCodec.encodeRequest(decoded.input()).bytes());
            var request=((CommandIntentInput.PrepareContext)decoded.input()).request();
            assertEquals(ORIGIN,request.originTurn());
            if(request instanceof ContextPreparationRequest.Summary s) {assertEquals(9007199254740993L,s.expectedContextRevision());assertEquals(Long.MAX_VALUE,s.expectedHistoryHead());}
            else {var r=(ContextPreparationRequest.Retrieval)request;assertEquals("上海🙂",r.query());assertEquals(Optional.of(DEADLINE),r.deadline());}
        }
    }
    @Test void intentBindsActorPolicyTargetAndExactRequestButContainsNoCommandKey() {
        var decoded=read(SUMMARY,new CommandReadContext.PrepareContext(SESSION,ACTOR,Optional.empty()));
        String expected="{\"actor\":{\"issuerId\":\"issuer-A\",\"kind\":\"HUMAN\",\"subjectId\":\"subject-A\"},\"intentVersion\":\"cfa.command-intent/1\",\"kind\":\"PREPARE_CONTEXT\",\"request\":"+SUMMARY+",\"scope\":\"scope-A\",\"target\":{\"sessionId\":\"session-A\"}}";
        assertArrayEquals(bytes(expected),decoded.canonicalIntent().bytes());
        var actorB=new CommandIntentInput.IntentActor("issuer-A","subject-B",CommandIntentInput.ActorKind.HUMAN);
        assertNotEquals(decoded.canonicalIntent().digest(),read(SUMMARY,new CommandReadContext.PrepareContext(SESSION,actorB,Optional.empty())).canonicalIntent().digest());
        assertNotEquals(decoded.canonicalIntent().digest(),read(SUMMARY.replace("host-summary","other-policy"),new CommandReadContext.PrepareContext(SESSION,ACTOR,Optional.empty())).canonicalIntent().digest());
        assertFalse(expected.contains("commandKey"));
    }
    @Test void closedPreparationRejectsAuthorityFieldsUnknownVariantsAndCountOverflowWithoutLeaks() {
        var bad=new ArrayList<String>();
        for(String injected:List.of("\"modelUrl\":\"https://secret\"","\"grantId\":\"secret\"","\"runId\":\"secret\"","\"modelCallId\":\"secret\"","\"query\":\"secret\""))bad.add(SUMMARY.substring(0,SUMMARY.length()-1)+","+injected+"}");
        bad.add(SUMMARY.replace("SUMMARY","FUTURE"));bad.add(SUMMARY.replace("cfa.context-preparation/1","cfa.context-preparation/2"));
        bad.add(SUMMARY.replace("\"1024\"","\"9223372036854775807\""));bad.add(SUMMARY.replace("\"1024\"","1024"));bad.add(SUMMARY.replace("\"1024\"","\"65537\""));
        bad.add(SUMMARY.replace("scope-A","scope-B"));bad.add(SUMMARY.replace("session-A","other-session"));
        for(String body:bad) {var e=assertThrows(CommandReadException.class,()->read(body,new CommandReadContext.PrepareContext(SESSION,ACTOR,Optional.empty())));assertEquals(CommandReadException.Reason.INVALID_REQUEST,e.reason());assertNull(e.getCause());assertFalse(e.toString().contains("secret"));}
        assertThrows(IllegalArgumentException.class,()->new ContextPreparationRequest.Retrieval(ORIGIN,0,0,"p",Optional.empty(),"\ud800",1));
    }
    @Test void cancelAndSubmitKeepOriginalPreparationReferenceAndRejectOtherScope() {
        String body="{\"preparation\":{\"commandId\":\"prepare-Q\",\"scope\":\"scope-A\"}}";
        var cancel=read(body,new CommandReadContext.CancelContextWork(SESSION,ACTOR,Optional.empty()));
        assertEquals(COMMAND,((CommandIntentInput.CancelContextWork)cancel.input()).preparation());
        assertArrayEquals(bytes(body),CommandIntentCodec.encodeRequest(cancel.input()).bytes());
        assertThrows(CommandReadException.class,()->read(body.replace("scope-A","other"),new CommandReadContext.CancelContextWork(SESSION,ACTOR,Optional.empty())));
        var context=new ContextUse(COMMAND,A,3);
        var request=SubmitRequest.text("hello").withContext(context).withMemory(memory());
        assertEquals(context,request.withoutMemory().context().orElseThrow());assertEquals(memory(),request.withoutContext().memory().orElseThrow());
        var wire=submit(request);var decoded=read(text(CommandIntentCodec.encodeRequest(wire).bytes()),new CommandReadContext.Submit(SESSION,ACTOR,Optional.empty()));
        var got=((CommandIntentInput.Submit)decoded.input()).request();assertEquals(Optional.of(context),got.context());assertEquals(request.memory(),got.memory());
        assertThrows(IllegalArgumentException.class,()->new CommandIntentInput.Submit(SessionRef.of("other","session-A"),ACTOR,wire.request(),Optional.empty()));
        assertArrayEquals(bytes("{\"input\":{\"content\":[{\"text\":\"hello\",\"type\":\"text\"}]}}"),CommandIntentCodec.encodeRequest(submit(request.withoutMemory().withoutContext())).bytes());
    }
    @Test void contextOptInPreservesEveryBaseCapabilityCombinationAndExactCancelReserve() throws Exception {
        var one=base("local-owner-session");var two=EffectiveProfile.withSessionUpdates(one,3);var three=EffectiveProfile.withTurnPauseControls(two,4);var four=EffectiveProfile.withChildSessions(three,2,5);
        for(var original:List.of(one,two,three,four))for(boolean memory:List.of(false,true)) {
            var input=memory?EffectiveProfile.withMemory(original):original;byte[] before=ProfileCodec.encode(input.value()).bytes();
            var profile=EffectiveProfile.withContextOperations(input,EffectiveProfile.ContextLimits.standard());
            assertTrue(profile.value().supports(EffectiveProfile.Capability.CONTEXT));assertEquals(profile,ProfileReaderV1.readEffective(wrapper(profile),CAP));
            assertEquals(input.value().limits().session().maxAcceptedCommands()+128,profile.value().limits().session().maxAcceptedCommands());
            assertEquals(input.value().limits().memory(),profile.value().limits().memory());assertArrayEquals(before,ProfileCodec.encode(input.value()).bytes());
            assertEquals(input.value().execution().actions().size()+3,profile.value().execution().actions().size());
            assertTrue(profile.value().execution().actions().containsAll(input.value().execution().actions()));
            assertThrows(IllegalArgumentException.class,()->EffectiveProfile.withContextOperations(profile,EffectiveProfile.ContextLimits.standard()));
        }
        assertEquals(List.of(EffectiveProfile.Capability.CONTEXT),ProfileReaderV1.readOffer(bytes("{\"id\":\"advertisement\",\"capabilities\":[\"CONTEXT\"],\"guarantees\":[]}"),CAP).capabilities());
    }
    @Test void profilesCannotInventManagedContextOrHideMissingCapabilityAndReserve() throws Exception {
        for(String id:List.of("pg-session","pg-trusted-write")) {
            var pg=base(id);assertThrows(IllegalArgumentException.class,()->EffectiveProfile.withContextOperations(pg,EffectiveProfile.ContextLimits.standard()));
            assertEquals(ProfileReadException.Reason.INVALID_PROFILE,assertThrows(ProfileReadException.class,()->ProfileReaderV1.readEffective(bytes(text(wrapper(pg)).replace("\"capabilities\":[]","\"capabilities\":[\"CONTEXT\"]")),CAP)).reason());
        }
        String good=text(wrapper(profile()));
        for(String bad:List.of(good.replace("\"maxPreparations\":\"64\"","\"maxPreparations\":\"63\""),good.replace("\"maxPendingPreparations\":\"8\"","\"maxPendingPreparations\":\"65\""),good.replace("\"PREPARE_CONTEXT\",",""),ProfileCapabilityContractTest.withoutCapability(good, "CONTEXT"))) {
            assertNotEquals(good,bad);assertThrows(ProfileReadException.class,()->ProfileReaderV1.readEffective(bytes(bad),CAP));
        }
    }
    @Test void receiptRetainsOriginalRunAndSummaryCallButRetrievalHasNoModelCall() throws Exception {
        for(var kind:ContextPreparationRequest.Kind.values()) {
            var receipt=receipt(kind,profile());assertEquals(receipt,CommandReceiptReader.read(CommandReceiptCodec.encode(receipt).bytes()));
            var accepted=(CommandReceipt.ContextWorkAccepted)receipt.result();assertEquals(RunId.of("origin-R"),accepted.originRunId());assertEquals(kind==ContextPreparationRequest.Kind.SUMMARY,accepted.modelCallId().isPresent());
            assertDoesNotThrow(()->CommandView.of(receipt,Optional.empty()));
        }
        assertThrows(IllegalArgumentException.class,()->accepted(ContextPreparationRequest.Kind.SUMMARY,Optional.empty()));
        assertThrows(IllegalArgumentException.class,()->accepted(ContextPreparationRequest.Kind.RETRIEVAL,Optional.of(TurnId.of("invented"))));
        assertThrows(IllegalArgumentException.class,()->receipt(ContextPreparationRequest.Kind.SUMMARY,base("local-owner-session")));
        String unknown=text(CommandReceiptCodec.encode(receipt(ContextPreparationRequest.Kind.SUMMARY,profile())).bytes()).replace("\"kind\":\"SUMMARY\"","\"kind\":\"FUTURE\"");
        assertEquals(ReceiptReadException.Reason.UNSUPPORTED_REQUIRED_SEMANTICS,assertThrows(ReceiptReadException.class,()->CommandReceiptReader.read(bytes(unknown))).reason());
    }
    @Test void successCandidateAndLaterTurnAdoptionRemainSeparateFromOriginCostIdentity() throws Exception {
        var observation=work(ContextWorkResponse.Execution.SUCCEEDED,ContextWorkResponse.CandidateState.AVAILABLE,List.of(attempt(ModelUsage.tokens(19,4),true)),List.of(adoption()));
        var decoded=ContextWorkReader.read(ContextWorkCodec.encode(observation).bytes());assertEquals(observation,decoded);
        assertEquals(RunId.of("origin-R"),((CommandReceipt.ContextWorkAccepted)decoded.preparation().result()).originRunId());
        assertEquals(RunId.of("future-R"),decoded.adoptions().get(0).runId());assertNotEquals(ORIGIN,decoded.adoptions().get(0).turn());
        assertEquals(observation,ContextWorkReader.read(StrictJsonReader.read(ContextWorkCodec.encode(observation).bytes(),CAP)));
        assertArrayEquals(ContextWorkCodec.encode(observation).bytes(),SessionObservationCodec.encode(observation).bytes());
    }
    @Test void cancelledOrDiscardedCandidatesRetainPartialUnknownAndLateUsageWithoutRefund() throws Exception {
        var partial=new ModelUsage(17,0,new BigDecimal("0.012300"),false,false,true);
        for(var state:List.of(ContextWorkResponse.CandidateState.EXPIRED,ContextWorkResponse.CandidateState.INVALIDATED,ContextWorkResponse.CandidateState.SUPERSEDED)) {
            var original=work(ContextWorkResponse.Execution.SUCCEEDED,state,List.of(attempt(partial,true)),List.of());
            assertEquals(partial,ContextWorkReader.read(ContextWorkCodec.encode(original).bytes()).modelAttempts().get(0).usage());
        }
        for(var execution:List.of(ContextWorkResponse.Execution.CANCELLED,ContextWorkResponse.Execution.FAILED)) {
            var original=work(execution,null,List.of(attempt(ModelUsage.unreported(),false)),List.of());
            var got=ContextWorkReader.read(ContextWorkCodec.encode(original).bytes());assertEquals(original,got);assertFalse(got.modelAttempts().get(0).usage().complete());
        }
    }
    @Test void plainDecimalUsageRoundTripsBeyondArbitraryPrecisionAndExpansionIsBounded() throws Exception {
        for(var cost:List.of(new BigDecimal("1E-33"),new BigDecimal("1E64"),new BigDecimal("0.0100"))) {
            var original=work(ContextWorkResponse.Execution.RUNNING,null,List.of(attempt(new ModelUsage(1,2,cost,false,true,false),false)),List.of());
            var got=ContextWorkReader.read(ContextWorkCodec.encode(original).bytes()).modelAttempts().get(0).usage();
            assertEquals(0,cost.compareTo(got.cost()));assertFalse(got.inputTokensReported());assertTrue(got.outputTokensReported());assertFalse(got.costReported());
        }
        assertThrows(IllegalArgumentException.class,()->work(ContextWorkResponse.Execution.RUNNING,null,List.of(attempt(new ModelUsage(0,0,new BigDecimal("1E+2147483647")),false)),List.of()));
    }
    @Test void responseRejectsMismatchedOriginRevisionSourceReadCutAndInventedRetrievalUsage() throws Exception {
        String good=text(ContextWorkCodec.encode(work(ContextWorkResponse.Execution.SUCCEEDED,ContextWorkResponse.CandidateState.AVAILABLE,List.of(attempt(ModelUsage.zero(),true)),List.of(adoption()))).bytes());
        for(String bad:List.of(good.replace("\"workRevision\":\"4\"","\"workRevision\":\"0\""),good.replace("\"workRevision\":\"4\"","\"workRevision\":\"6\""),good.replace("\"baseContextRevision\":\"0\"","\"baseContextRevision\":\"1\""),good.replace("\"materialRef\":\""+B+"\"","\"materialRef\":\"bad\""),good.replace("\"sourceManifestRef\":\""+A+"\"","\"sourceManifestRef\":\"bad\""),good.replace("\"contextRevision\":\"1\"","\"contextRevision\":\"0\""),good.replace("\"execution\":\"SUCCEEDED\"","\"execution\":\"RUNNING\""))) {
            assertNotEquals(good,bad);assertEquals(ObservationReadException.Reason.INVALID_OBSERVATION,assertThrows(ObservationReadException.class,()->ContextWorkReader.read(bytes(bad))).reason());
        }
        var retrieval=receipt(ContextPreparationRequest.Kind.RETRIEVAL,profile());
        assertThrows(IllegalArgumentException.class,()->new ContextWorkResponse(cut(),retrieval,new ContextPreparationRequest.Retrieval(ORIGIN,0,7,"retrieval",Optional.empty(),"q",1),4,DEADLINE,ContextWorkResponse.Execution.RUNNING,Optional.empty(),Optional.empty(),List.of(attempt(ModelUsage.zero(),true)),Optional.empty(),List.of(),Optional.empty()));
    }
    @Test void responseUnknownRequiredSemanticsHaveStableClassificationAndClosedFields() throws Exception {
        String good=text(ContextWorkCodec.encode(work(ContextWorkResponse.Execution.SUCCEEDED,ContextWorkResponse.CandidateState.AVAILABLE,List.of(attempt(ModelUsage.unreported(),true)),List.of())).bytes());
        for(String bad:List.of(good.replace("\"schema\":\"cfa.context-work/2\"","\"schema\":\"cfa.context-work/1\""),good.replace("\"schema\":\"cfa.context-preparation/1\"","\"schema\":\"cfa.context-preparation/2\""),good.replace("\"execution\":\"SUCCEEDED\"","\"execution\":\"FUTURE\""),good.replace("\"state\":\"AVAILABLE\"","\"state\":\"FUTURE\"")))assertEquals(ObservationReadException.Reason.UNSUPPORTED_REQUIRED_SEMANTICS,assertThrows(ObservationReadException.class,()->ContextWorkReader.read(bytes(bad))).reason());
        assertEquals(ObservationReadException.Reason.UNSUPPORTED_API_VERSION,assertThrows(ObservationReadException.class,()->ContextWorkReader.read(bytes(good.replace("\"apiVersion\":\"1\"","\"apiVersion\":\"2\"")))).reason());
        assertEquals(ObservationReadException.Reason.INVALID_OBSERVATION,assertThrows(ObservationReadException.class,()->ContextWorkReader.read(bytes(good.substring(0,good.length()-1)+",\"grantId\":\"secret\"}"))).reason());
        assertEquals(ObservationReadException.Reason.BYTE_LIMIT,assertThrows(ObservationReadException.class,()->ContextWorkReader.read(new byte[CAP+1])).reason());
    }
    @Test void contextStatePreservesWideIndependentRevisionsAndSessionScope() {
        var state=new ContextStateResponse(SESSION,cut(),9007199254740993L,Long.MAX_VALUE);
        assertEquals(state,ContextWorkReader.state(ContextWorkCodec.encode(state).bytes()));
        assertThrows(IllegalArgumentException.class,()->new ContextStateResponse(SessionRef.of("other","s"),cut(),0,0));
        String good=text(ContextWorkCodec.encode(state).bytes());
        assertEquals(ObservationReadException.Reason.INVALID_OBSERVATION,assertThrows(ObservationReadException.class,()->ContextWorkReader.state(bytes(good.replace("\"contextRevision\":\"9007199254740993\"","\"contextRevision\":9007199254740993")))).reason());
    }

    @Test void observationsHonorOriginalProfileCapacitiesAndRetainHistoricalFactsAcrossClockRollback() throws Exception {
        var limits=new EffectiveProfile.ContextLimits(4,1,1024,512,4,8,1024,2,1,1);
        var profile=EffectiveProfile.withContextOperations(base("local-owner-session"),limits);
        var original=work(ContextWorkResponse.Execution.SUCCEEDED,ContextWorkResponse.CandidateState.EXPIRED,List.of(attempt(ModelUsage.unreported(),true)),List.of(adoption()));
        var receipt=receipt(ContextPreparationRequest.Kind.SUMMARY,profile);
        var rollback=ReadCut.of("scope-A",5,"read-view",AT.minusSeconds(20));
        var history=new ContextWorkResponse(rollback,receipt,request(),4,DEADLINE,original.execution(),original.sourceManifestRef(),original.candidate(),original.modelAttempts(),original.attemptObservation(),original.adoptions(),original.failureCode());
        assertEquals(history,ContextWorkReader.read(ContextWorkCodec.encode(history).bytes()));
        var secondAttempt=new ContextWorkResponse.ModelAttempt("attempt-2",A,Optional.empty(),ModelUsage.unreported());
        assertThrows(IllegalArgumentException.class,()->new ContextWorkResponse(cut(),receipt,request(),4,DEADLINE,original.execution(),original.sourceManifestRef(),original.candidate(),List.of(original.modelAttempts().get(0),secondAttempt),observation(List.of(original.modelAttempts().get(0),secondAttempt)),original.adoptions(),Optional.empty()));
        var secondAdoption=new ContextWorkResponse.Adoption(TurnRef.of(SESSION,"future-T2"),RunId.of("future-R2"),TurnId.of("call-2"),A,2,AT.plusSeconds(91));
        assertThrows(IllegalArgumentException.class,()->new ContextWorkResponse(cut(),receipt,request(),4,DEADLINE,original.execution(),original.sourceManifestRef(),original.candidate(),original.modelAttempts(),original.attemptObservation(),List.of(adoption(),secondAdoption),Optional.empty()));
        var oversized=new ContextPreparationRequest.Summary(ORIGIN,0,7,"host-summary",Optional.empty(),1025);
        assertThrows(IllegalArgumentException.class,()->new ContextWorkResponse(cut(),receipt,oversized,4,DEADLINE,ContextWorkResponse.Execution.RUNNING,Optional.empty(),Optional.empty(),List.of(),observation(List.of()),List.of(),Optional.empty()));
    }

    @Test void attemptFingerprintHasIndependentCanonicalIdentityAndBindsOriginalCall() throws Exception {
        var origin=accepted(ContextPreparationRequest.Kind.SUMMARY,Optional.of(TurnId.of("summary-Q")));
        String vector="{\"modelAttempts\":[],\"modelCallId\":\"summary-Q\",\"originRunId\":\"origin-R\",\"originTurn\":{\"sessionRef\":{\"scope\":\"scope-A\",\"sessionId\":\"session-A\"},\"turnId\":\"origin-T\"},\"schema\":\"cfa.context-attempt-observation/1\"}";
        String expected="sha256:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes(vector)));
        assertEquals(expected,ContextWorkCodec.attemptStateRef(origin,List.of()));
        for(var other:List.of(
                new CommandReceipt.ContextWorkAccepted(ContextPreparationRequest.Kind.SUMMARY,TurnRef.of(SESSION,"other-turn"),origin.originRunId(),origin.modelCallId(),0,7),
                new CommandReceipt.ContextWorkAccepted(ContextPreparationRequest.Kind.SUMMARY,ORIGIN,RunId.of("other-run"),origin.modelCallId(),0,7),
                new CommandReceipt.ContextWorkAccepted(ContextPreparationRequest.Kind.SUMMARY,ORIGIN,origin.originRunId(),Optional.of(TurnId.of("other-call")),0,7))) {
            assertNotEquals(expected,ContextWorkCodec.attemptStateRef(other,List.of()));
        }
        assertThrows(IllegalArgumentException.class,()->ContextWorkCodec.attemptStateRef(accepted(ContextPreparationRequest.Kind.RETRIEVAL,Optional.empty()),List.of()));
    }

    @Test void lateUsageChangesAttemptFingerprintWithoutChangingSessionCutAndClockDoesNotOrderFacts() throws Exception {
        var first=work(ContextWorkResponse.Execution.CANCELLED,null,List.of(attempt(ModelUsage.unreported(),false)),List.of());
        var late=work(ContextWorkResponse.Execution.CANCELLED,null,List.of(attempt(ModelUsage.tokens(17,3),false)),List.of());
        assertEquals(first.readCut(),late.readCut());assertEquals(first.workRevision(),late.workRevision());
        assertNotEquals(first.attemptObservation().orElseThrow().stateRef(),late.attemptObservation().orElseThrow().stateRef());
        var earlierTime=new ContextWorkResponse.AttemptObservation(late.attemptObservation().orElseThrow().stateRef(),AT.minusSeconds(100));
        var readAgain=new ContextWorkResponse(late.readCut(),late.preparation(),late.request(),late.workRevision(),late.deadline(),late.execution(),
                late.sourceManifestRef(),late.candidate(),late.modelAttempts(),Optional.of(earlierTime),late.adoptions(),late.failureCode());
        assertEquals(readAgain,ContextWorkReader.read(ContextWorkCodec.encode(readAgain).bytes()));
        assertEquals(late.attemptObservation().orElseThrow().stateRef(),readAgain.attemptObservation().orElseThrow().stateRef());
        assertEquals(late.preparation(),readAgain.preparation());
    }

    @Test void summaryRequiresEvenEmptyAttemptObservationAndReaderRejectsTamperedFactsOrClosedFields() throws Exception {
        var empty=work(ContextWorkResponse.Execution.QUEUED,null,List.of(),List.of());
        assertEquals(empty,ContextWorkReader.read(ContextWorkCodec.encode(empty).bytes()));
        assertThrows(IllegalArgumentException.class,()->new ContextWorkResponse(empty.readCut(),empty.preparation(),empty.request(),4,DEADLINE,
                empty.execution(),empty.sourceManifestRef(),empty.candidate(),List.of(),Optional.empty(),List.of(),Optional.empty()));
        var populated=work(ContextWorkResponse.Execution.CANCELLED,null,List.of(attempt(ModelUsage.tokens(17,3),false)),List.of());
        String good=text(ContextWorkCodec.encode(populated).bytes());
        String observation=text(InternalMaterialCodec.encode(ContextWorkCodec.attemptObservation(populated.attemptObservation().orElseThrow()),CAP).bytes());
        for(String bad:List.of(
                good.replace("\"attemptObservation\":"+observation+",",""),
                good.replace("\"inputTokens\":\"17\"","\"inputTokens\":\"18\""),
                good.replace("\"stateRef\":\""+populated.attemptObservation().orElseThrow().stateRef()+"\"","\"stateRef\":\""+A+"\""),
                good.replace(observation,observation.substring(0,observation.length()-1)+",\"revision\":\"7\"}"),
                good.replace("\"attemptObservation\":"+observation,"\"attemptObservation\":null"))) {
            assertNotEquals(good,bad);
            assertEquals(ObservationReadException.Reason.INVALID_OBSERVATION,assertThrows(ObservationReadException.class,()->ContextWorkReader.read(bytes(bad))).reason());
        }
    }

    @Test void retrievalForbidsAttemptObservationAndProfileAdvertisesOnlyVersionTwoWork() throws Exception {
        var receipt=receipt(ContextPreparationRequest.Kind.RETRIEVAL,profile());
        var request=new ContextPreparationRequest.Retrieval(ORIGIN,0,7,"retrieval",Optional.empty(),"q",1);
        var original=new ContextWorkResponse(cut(),receipt,request,4,DEADLINE,ContextWorkResponse.Execution.RUNNING,
                Optional.empty(),Optional.empty(),List.of(),Optional.empty(),List.of(),Optional.empty());
        assertEquals(original,ContextWorkReader.read(ContextWorkCodec.encode(original).bytes()));
        assertThrows(IllegalArgumentException.class,()->new ContextWorkResponse(cut(),receipt,request,4,DEADLINE,original.execution(),
                Optional.empty(),Optional.empty(),List.of(),observation(List.of()),List.of(),Optional.empty()));
        assertTrue(profile().value().formats().materialWriters().contains("cfa.context-work/2"));
        assertFalse(profile().value().formats().materialWriters().contains("cfa.context-work/1"));
        String old=text(ContextWorkCodec.encode(original).bytes()).replace("cfa.context-work/2","cfa.context-work/1");
        assertEquals(ObservationReadException.Reason.UNSUPPORTED_REQUIRED_SEMANTICS,assertThrows(ObservationReadException.class,()->ContextWorkReader.read(bytes(old))).reason());
    }

    static ContextPreparationRequest request(){return new ContextPreparationRequest.Summary(ORIGIN,0,7,"host-summary",Optional.of(DEADLINE),1024);}
    static CommandReceipt.ContextWorkAccepted accepted(ContextPreparationRequest.Kind kind,Optional<TurnId> call){return new CommandReceipt.ContextWorkAccepted(kind,ORIGIN,RunId.of("origin-R"),call,0,7);}
    static CommandReceipt receipt(ContextPreparationRequest.Kind kind,EffectiveProfile profile){return CommandReceipt.of(COMMAND,CommandReceipt.Kind.PREPARE_CONTEXT,IntentFingerprint.of("cfa.command-intent/1",C),2,AT,profile,accepted(kind,kind==ContextPreparationRequest.Kind.SUMMARY?Optional.of(TurnId.of("summary-Q")):Optional.empty()));}
    static ContextWorkResponse work(ContextWorkResponse.Execution execution,ContextWorkResponse.CandidateState state,List<ContextWorkResponse.ModelAttempt> attempts,List<ContextWorkResponse.Adoption> adoptions) throws Exception {return new ContextWorkResponse(cut(),receipt(ContextPreparationRequest.Kind.SUMMARY,profile()),request(),4,DEADLINE,execution,Optional.of(A),state==null?Optional.empty():Optional.of(new ContextWorkResponse.Candidate(B,A,0,AT.plusSeconds(120),state)),attempts,observation(attempts),adoptions,execution==ContextWorkResponse.Execution.CANCELLED||execution==ContextWorkResponse.Execution.FAILED?Optional.of("PREPARATION_CANCELLED"):Optional.empty());}
    static Optional<ContextWorkResponse.AttemptObservation> observation(List<ContextWorkResponse.ModelAttempt> attempts) {
        return Optional.of(new ContextWorkResponse.AttemptObservation(ContextWorkCodec.attemptStateRef(
                accepted(ContextPreparationRequest.Kind.SUMMARY,Optional.of(TurnId.of("summary-Q"))),attempts),AT.plusSeconds(180)));
    }
    static ReadCut cut(){return ReadCut.of("scope-A",5,"read-view",AT.plusSeconds(180));}
    static ContextWorkResponse.Adoption adoption(){return new ContextWorkResponse.Adoption(TurnRef.of(SESSION,"future-T"),RunId.of("future-R"),TurnId.of("future-call"),C,1,AT.plusSeconds(90));}
    static ContextWorkResponse.ModelAttempt attempt(ModelUsage usage,boolean response){return new ContextWorkResponse.ModelAttempt("attempt-Q",A,response?Optional.of(B):Optional.empty(),usage);}
    static MemoryUse memory(){var scope=new MemoryScopeRef("memory");return new MemoryUse(scope,List.of(new MemoryClaimVersion(new MemoryClaimRef(scope,COMMAND),1,C)));}
    static CommandIntentInput.Submit submit(SubmitRequest s){return new CommandIntentInput.Submit(SESSION,ACTOR,new CommandIntentInput.SubmitRequest(new CommandIntentInput.UserInput(s.content(),s.metadata()),Optional.empty(),s.expectedConfigRevision(),s.deadline(),s.memory(),s.context()),Optional.empty());}
    static EffectiveProfile profile() throws Exception {return EffectiveProfile.withContextOperations(base("local-owner-session"),EffectiveProfile.ContextLimits.standard());}
    static EffectiveProfile base(String id) throws Exception {try(var in=ContextOperationContractTest.class.getResourceAsStream("/profile-contract/effective-"+id+".json")){assertNotNull(in);return ProfileReaderV1.readEffective(in.readAllBytes(),CAP);}}
    static byte[] wrapper(EffectiveProfile profile){return bytes("{\"digest\":\""+profile.digest()+"\",\"value\":"+text(ProfileCodec.encode(profile.value()).bytes())+"}");}
    static SelectedCommandReader.DecodedCommand read(String body,CommandReadContext context){return SelectedCommandReader.forVersion("cfa.command-intent/1").read(StrictJsonReader.read(bytes(body),CAP),context);}
    static byte[] bytes(String s){return s.getBytes(StandardCharsets.UTF_8);}
    static String text(byte[] b){return new String(b,StandardCharsets.UTF_8);}
}
