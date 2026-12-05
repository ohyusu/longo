package io.github.ohyusu.longo.durable.postgres;
import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.durable.evidence.*;
import io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority.*;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
final class PostgresChildSettlementContractTest {
    private static ChildSettlementRequest.Item item(String scope,String id){return new ChildSettlementRequest.Item(CommandRef.of(scope,id),Optional.empty(),ChildSettlementRequest.Disposition.NOT_ADOPTED,"FAILED_SOURCE");}
    @Test void exactUnresolvedMembershipAllowsOrderChangeButNotPartialOrAdditionalGoals(){
        assertDoesNotThrow(()->PostgresChildLifecycle.requireExactSettlement(7,new ChildSettlementRequest(7,List.of(item("scope","two"),item("scope","one"))),"scope",List.of("one","two")));
        for(var members:List.of(List.of(item("scope","one")),List.of(item("scope","one"),item("scope","two"),item("scope","three")))) {
            var error=assertThrows(SessionAuthorityException.class,()->PostgresChildLifecycle.requireExactSettlement(7,new ChildSettlementRequest(7,members),"scope",List.of("one","two")));
            assertEquals(SessionAuthorityException.Reason.CHILD_WORK_COVERAGE_MISMATCH,error.reason());
        }
    }
    @Test void sameCommandIdFromAnotherAuthorityCannotCloseWork(){
        var error=assertThrows(SessionAuthorityException.class,()->PostgresChildLifecycle.requireExactSettlement(7,new ChildSettlementRequest(7,List.of(item("foreign","one"))),"scope",List.of("one")));
        assertEquals(SessionAuthorityException.Reason.CHILD_WORK_COVERAGE_MISMATCH,error.reason());
    }
    @Test void changedWorkCutCannotBeSettledEvenWithSameMembership(){
        var error=assertThrows(SessionAuthorityException.class,()->PostgresChildLifecycle.requireExactSettlement(8,new ChildSettlementRequest(7,List.of(item("scope","one"))),"scope",List.of("one")));
        assertEquals(SessionAuthorityException.Reason.CHILD_WORK_REVISION_CONFLICT,error.reason());
    }
    @Test void deliveryAloneDoesNotDisposeRequiredWorkAndKnownDispositionDoesNotInventAdoption(){
        var values=new HashMap<String,Object>();values.put("delivery_ref","a".repeat(64));
        assertTrue(PostgresChildLifecycle.unresolved(new PostgresSessionAuthority.Row(values)));
        for(String field:List.of("settlement_ref","closure_ref","cancel_evidence_ref","adoption_ref")) {
            var observed=new HashMap<>(values);observed.put(field,"b".repeat(64));
            assertFalse(PostgresChildLifecycle.unresolved(new PostgresSessionAuthority.Row(observed)));
            if(!field.equals("adoption_ref"))assertNull(observed.get("adoption_ref"));
        }
    }
    @Test void originalFailureDispositionRoundTripsWithExactCommandAndPublicDeliveryIdentity(){
        var docs=new EvidenceDocuments(new Store());var proof=new PostgresChildLifecycle.SettlementProof(1,"scope","session","turn","work","settle",7,"sha256:"+"a".repeat(64),"NOT_ADOPTED","FAILED_SOURCE",Instant.parse("2026-10-29T00:00:00Z"));
        String ref=docs.save(proof);assertEquals(proof,docs.read(ref,PostgresChildLifecycle.SettlementProof.class));
        assertThrows(RuntimeException.class,()->new PostgresChildLifecycle.SettlementProof(1,"scope","session","turn","work","settle",7,null,"ADOPTED","FAILED_SOURCE",proof.at()));
    }
    @Test void frozenDispatchSelectionRecordsARecoverableNonDispatchFactWithoutRefreshingItsClock(){
        var store=new ReceiptStore();var work=selected();var origin=origin();Instant observed=Instant.parse("2026-10-29T00:00:01.654321Z");
        var first=PostgresChildLifecycle.dispatchDisposition(store,origin,work,"effect","c".repeat(64),observed,true).orElseThrow();
        assertEquals(Disposition.FAILED,first.disposition());assertNull(first.deliveryRef());
        var restarted=PostgresChildLifecycle.dispatchDisposition(store,origin,work,"effect","c".repeat(64),origin.deadline().plusSeconds(60),false).orElseThrow();
        assertEquals(first,restarted);assertEquals(1,store.confirms);
        var proof=new EvidenceDocuments(store).read(first.evidenceRef(),PostgresChildLifecycle.DispatchDisposition.class);
        assertEquals(work,proof.work());assertEquals("c".repeat(64),proof.dispositionRef());assertEquals(observed,proof.at());
        assertEquals(Instant.parse("2026-10-29T00:02:00.123456Z"),proof.work().deadline());
    }
    @Test void missingOriginalReceiptOrDispositionDoesNotBecomeEvidenceOfNonDispatch(){
        var store=new ReceiptStore();
        assertTrue(PostgresChildLifecycle.dispatchDisposition(store,origin(),selected(),"effect",null,Instant.EPOCH,true).isEmpty());
        assertTrue(PostgresChildLifecycle.dispatchDisposition(store,origin(),selected(),"effect","c".repeat(64),Instant.EPOCH,false).isEmpty());
        assertEquals(0,store.confirms);assertTrue(store.data.isEmpty());
        assertNull(PostgresChildLifecycle.undispatchedDispositionRef(row(Map.of("state","ACCEPTED"))));
        for(String impossible:List.of("dispatch_evidence_ref","child_submit_command_id","dispatch_effect_id","dispatched_at","delivery_ref","adoption_ref","cancel_evidence_ref")) {
            var fields=new HashMap<String,Object>();fields.put("state","CLOSED");fields.put("settlement_ref","c".repeat(64));fields.put(impossible,"conflict");
            assertThrows(SessionAuthorityException.class,()->PostgresChildLifecycle.undispatchedDispositionRef(row(fields)),impossible);
        }
    }
    @Test void originalDispositionCannotBeReboundToAnotherGoalOriginCauseOrRequest(){
        var store=new ReceiptStore();var work=selected();var origin=origin();
        PostgresChildLifecycle.dispatchDisposition(store,origin,work,"effect","c".repeat(64),Instant.EPOCH,true);
        var otherGoal=new Work(work.workCommand(),work.linkCommand(),2,work.requestRef(),work.deadline(),work.action());
        assertThrows(SessionAuthorityException.class,()->PostgresChildLifecycle.dispatchDisposition(store,origin,otherGoal,"effect","c".repeat(64),Instant.EPOCH,false));
        var otherOrigin=new Origin(1,origin.runId(),"d".repeat(64),origin.deadline());
        assertThrows(SessionAuthorityException.class,()->PostgresChildLifecycle.dispatchDisposition(store,otherOrigin,work,"effect","c".repeat(64),Instant.EPOCH,false));
        assertThrows(SessionAuthorityException.class,()->PostgresChildLifecycle.dispatchDisposition(store,origin,work,"effect","d".repeat(64),Instant.EPOCH,false));
        var otherRequest=new Work(work.workCommand(),work.linkCommand(),1,"e".repeat(64),work.deadline(),work.action());
        assertThrows(IllegalStateException.class,()->PostgresChildLifecycle.dispatchDisposition(store,origin,otherRequest,"effect","c".repeat(64),Instant.EPOCH,false));
        assertEquals(1,store.confirms);
    }
    @Test void settlementAndAdoptionCannotReleaseAnAcceptedParentCancellationBeforeItsOriginalChildCancelFact(){
        var cancelled=row(Map.of("first_cancel_command_id","parent-cancel"));
        for(String disposition:List.of("settlement_ref","adoption_ref")) {
            var work=new HashMap<String,Object>();work.put("child_submit_command_id","original-child-submit");work.put(disposition,"c".repeat(64));
            assertFalse(PostgresChildLifecycle.unresolved(row(work))); // The explicit disposition remains accepted.
            assertFalse(PostgresChildLifecycle.ready(cancelled,row(work),false));
            assertFalse(PostgresChildLifecycle.ready(cancelled,row(work),true));
            work.put("cancel_evidence_ref","d".repeat(64));
            assertTrue(PostgresChildLifecycle.ready(cancelled,row(work),false));
            assertEquals(disposition.equals("adoption_ref"),PostgresChildLifecycle.ready(cancelled,row(work),true));
        }
        var settled=row(Map.of("settlement_ref","c".repeat(64)));
        assertTrue(PostgresChildLifecycle.ready(cancelled,settled,false)); // No child SUBMIT means no child cancellation obligation.
        assertFalse(PostgresChildLifecycle.ready(cancelled,settled,true));
        assertTrue(PostgresChildLifecycle.ready(row(Map.of()),row(Map.of("child_submit_command_id","child","settlement_ref","c".repeat(64))),false));
    }
    @Test void completionEvidenceRetainsBothOriginalFactsWithoutGrantingSuccess(){
        var docs=new EvidenceDocuments(new Store());
        var proof=new PostgresChildLifecycle.CompletionProof(1,"a".repeat(64),"b".repeat(64),"c".repeat(64));
        var saved=docs.read(docs.save(proof),PostgresChildLifecycle.CompletionProof.class);
        assertEquals(proof,saved);assertNotEquals(saved.dispositionRef(),saved.cancellationRef());
        assertFalse(PostgresChildLifecycle.ready(row(Map.of("first_cancel_command_id","parent-cancel")),row(Map.of("child_submit_command_id","child","settlement_ref",saved.dispositionRef(),"cancel_evidence_ref",saved.cancellationRef())),true));
    }
    private static PostgresSessionAuthority.Row row(Map<String,Object> values){return new PostgresSessionAuthority.Row(values);}
    private static Work selected(){return new Work(CommandRef.of("scope","work"),CommandRef.of("scope","link"),1,"a".repeat(64),Instant.parse("2026-10-29T00:02:00.123456Z"),WorkAction.DISPATCH);}
    private static Origin origin(){return new Origin(1,"2dd40f57-debb-49e9-bde5-66e4da7b9cc4","b".repeat(64),Instant.parse("2026-10-29T00:02:00.123Z"));}
    private static final class ReceiptStore extends Store {
        final Map<String,List<String>> receipts=new HashMap<>();int confirms;
        @Override public Optional<String> receipt(String run,String effect,String operation,String request){var saved=receipts.get(run+":"+effect+":"+operation);if(saved==null)return Optional.empty();if(!saved.get(0).equals(request))throw new IllegalStateException("Original request differs");return Optional.of(saved.get(1));}
        @Override public void confirm(String run,String effect,String operation,String request,String result){var old=receipt(run,effect,operation,request);if(old.isPresent()&&!old.orElseThrow().equals(result))throw new IllegalStateException("Original result differs");receipts.putIfAbsent(run+":"+effect+":"+operation,List.of(request,result));confirms++;}
    }
    private static class Store implements DurableEvidenceStore {
        final Map<String,byte[]> data=new HashMap<>();public void put(String ref,byte[] bytes){EvidenceDigests.verify(ref,bytes);data.put(ref,bytes.clone());}public byte[] get(String ref){return data.get(ref).clone();}
        public Optional<String> receipt(String run,String effect,String operation,String request){throw new UnsupportedOperationException();}public void confirm(String run,String effect,String operation,String request,String result){throw new UnsupportedOperationException();}
    }
}
