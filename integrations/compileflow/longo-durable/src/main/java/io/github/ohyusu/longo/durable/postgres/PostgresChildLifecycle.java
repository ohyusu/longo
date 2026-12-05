package io.github.ohyusu.longo.durable.postgres;

import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.*;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionCommands.receipt;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.durable.evidence.*;
import io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority;
import io.github.ohyusu.longo.durable.protocol.*;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException.Reason;
import io.github.ohyusu.longo.protocol.decode.*;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.sql.*;
import java.time.Instant;
import java.util.*;

/** Original Child failure disposition and Turn barrier, always in the caller's Session transaction. */
final class PostgresChildLifecycle {
    private final PostgresSessionAuthority authority;
    private final PostgresDurableAgentProtocol protocol;
    private final SessionContractSettings settings;
    PostgresChildLifecycle(PostgresSessionAuthority authority,PostgresDurableAgentProtocol protocol,SessionContractSettings settings){this.authority=authority;this.protocol=protocol;this.settings=settings;}
    record SettlementProof(int schemaVersion,String commandScope,String parentSessionId,String parentTurnId,String workCommandId,
            String settlementCommandId,long expectedWorkRevision,String publicDeliveryRef,String disposition,String reasonCode,Instant at) {
        SettlementProof {if(schemaVersion!=1||expectedWorkRevision<1||!"NOT_ADOPTED".equals(disposition))throw integrity();
            CommandRef.of(commandScope,workCommandId);CommandRef.of(commandScope,settlementCommandId);Objects.requireNonNull(parentSessionId);Objects.requireNonNull(parentTurnId);WireScalars.opaqueRef(reasonCode,"reasonCode");WireScalars.microInstant(at);if(publicDeliveryRef!=null)WireScalars.digest(publicDeliveryRef,"publicDeliveryRef");}
    }
    record Barrier(List<String> required,List<String> closed) {Barrier{required=List.copyOf(required);closed=List.copyOf(closed);if(required.size()!=closed.size())throw integrity();}}

    /** A summary of two verified original facts, not another receipt or cancellation authority. */
    record CompletionProof(int schemaVersion,String requestRef,String dispositionRef,String cancellationRef) {
        CompletionProof {if(schemaVersion!=1)throw integrity();EvidenceDigests.require(requestRef);EvidenceDigests.require(dispositionRef);EvidenceDigests.require(cancellationRef);}
    }
    record DispatchDisposition(int schemaVersion,DurableChildControllerAuthority.Origin origin,
            DurableChildControllerAuthority.Work work,String effectId,String dispositionRef,Instant at) {
        DispatchDisposition {if(schemaVersion!=1||work.action()!=DurableChildControllerAuthority.WorkAction.DISPATCH)throw integrity();Objects.requireNonNull(origin);WireScalars.opaqueRef(effectId,"effectId");EvidenceDigests.require(dispositionRef);WireScalars.microInstant(at);}
        void require(DurableChildControllerAuthority.Origin expectedOrigin,DurableChildControllerAuthority.Work expectedWork,String expectedEffect,String expectedDisposition) {
            if(!origin.equals(expectedOrigin)||!work.equals(expectedWork)||!effectId.equals(expectedEffect)||!dispositionRef.equals(expectedDisposition))throw integrity();
        }
    }
    static Optional<DurableChildControllerAuthority.Observation> dispatchDisposition(DurableEvidenceStore evidence,
            DurableChildControllerAuthority.Origin origin,DurableChildControllerAuthority.Work work,String effectId,
            String verifiedDisposition,Instant at,boolean record) {
        var documents=new EvidenceDocuments(evidence);
        var original=evidence.receipt(origin.runId(),effectId,"pg-child-dispatch-disposition",work.requestRef());
        if(original.isPresent()) {
            if(verifiedDisposition==null)throw integrity();
            var proof=documents.read(original.orElseThrow(),DispatchDisposition.class);proof.require(origin,work,effectId,verifiedDisposition);
            return Optional.of(new DurableChildControllerAuthority.Observation(DurableChildControllerAuthority.Disposition.FAILED,original.orElseThrow(),null,proof.at()));
        }
        if(!record||verifiedDisposition==null)return Optional.empty();
        String ref=documents.save(new DispatchDisposition(1,origin,work,effectId,verifiedDisposition,at));
        evidence.confirm(origin.runId(),effectId,"pg-child-dispatch-disposition",work.requestRef(),ref);
        return Optional.of(new DurableChildControllerAuthority.Observation(DurableChildControllerAuthority.Disposition.FAILED,ref,null,at));
    }
    Optional<String> undispatchedDisposition(Connection c,TurnRef parent,Row turn,Row work)throws SQLException {
        String ref=undispatchedDispositionRef(work);if(ref==null)return Optional.empty();
        verifyOriginalWork(c,parent,work);
        if(work.text("settlement_ref")!=null)readSettlement(c,parent,work);
        else verifyClosure(parent,turn,work,new EvidenceDocuments(new PostgresContextEvidence(c,settings,parent.sessionRef().scope(),"COMMAND",work.text("work_command_id"))));
        return Optional.of(ref);
    }
    static String undispatchedDispositionRef(Row work) {
        String ref=work.text("settlement_ref")!=null?work.text("settlement_ref"):work.text("closure_ref");
        if(ref==null)return null;
        if(!"CLOSED".equals(work.text("state"))||work.text("dispatch_evidence_ref")!=null||work.text("child_submit_command_id")!=null
                ||work.text("dispatch_effect_id")!=null||work.value("dispatched_at")!=null||work.text("delivery_ref")!=null
                ||work.text("adoption_ref")!=null||work.text("cancel_evidence_ref")!=null)throw integrity();
        return EvidenceDigests.require(ref);
    }

    CommandReceipt settle(Connection c,TrustedOwner owner,String key,CommandIntentInput.SettleChildWork input,
            CanonicalMaterial intent,EffectiveProfile profile,Instant at)throws SQLException {
        owner.require(TrustedOwner.Action.READ);owner.require(TrustedOwner.Action.SETTLE_CHILD_WORK);
        if(!owner.actor().equals(input.actor())||!CommandIntentCodec.encode(input).digest().equals(intent.digest()))throw integrity();
        TurnRef parent=input.target();Row head=one(c,"SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=? AND command_scope_ref=? FOR NO KEY UPDATE",protocol.scope(),parent.sessionRef().sessionId(),parent.sessionRef().scope());
        if(!owner.ownerBindingRef().equals("sha256:"+head.text("owner_binding_ref")))throw fail(Reason.NOT_FOUND);
        Row turn=one(c,"SELECT * FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=? FOR UPDATE",protocol.scope(),parent.sessionRef().sessionId(),parent.turnId());
        if("SEALED".equals(head.text("lifecycle")))throw fail(Reason.COMMANDS_SEALED);
        if("TERMINAL".equals(turn.text("state"))||turn.value("publication_released_at")!=null)throw fail(Reason.TARGET_TERMINAL);
        if(!ManagedProfileCapabilities.child(profile))throw fail(Reason.UNSUPPORTED);
        if(head.number("accepted_command_count")>=head.number("max_logical_commands")||intent.byteLength()>head.number("max_input_bytes_per_command")||intent.byteLength()>head.number("max_retained_input_bytes")-head.number("retained_input_bytes"))throw fail(Reason.CAPACITY_EXCEEDED);
        List<Row> pending=works(c,parent).stream().filter(PostgresChildLifecycle::unresolved).toList();
        requireExactSettlement(turn.number("child_work_revision"),input.request(),parent.sessionRef().scope(),pending.stream().map(r->r.text("work_command_id")).toList());
        var indexed=new HashMap<String,Row>();pending.forEach(w->indexed.put(w.text("work_command_id"),w));
        for(var item:input.request().items()) {
            Row work=indexed.get(item.workCommand().commandId());verifyOriginalWork(c,parent,work);
            Optional<String> actual=delivery(c,work);
            if(!actual.equals(item.deliveryRef()))throw fail(Reason.CHILD_DELIVERY_CHANGED);
        }
        long revision=Math.addExact(head.number("revision"),1);String id=UUID.randomUUID().toString();
        var accepted=CommandReceipt.of(CommandRef.of(parent.sessionRef().scope(),id),CommandReceipt.Kind.SETTLE_CHILD_WORK,
                IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION,intent.digest()),revision,at,profile,
                new CommandReceipt.ChildWorkTargeted(parent,input.request().expectedWorkRevision()));
        authority.childCommand(c,owner,key,accepted,intent,parent);
        for(var item:input.request().items()) {
            var proof=new SettlementProof(1,parent.sessionRef().scope(),parent.sessionRef().sessionId(),parent.turnId(),item.workCommand().commandId(),id,input.request().expectedWorkRevision(),item.deliveryRef().orElse(null),item.disposition().name(),item.reasonCode(),at);
            String ref=new EvidenceDocuments(new PostgresContextEvidence(c,settings,parent.sessionRef().scope(),"COMMAND",item.workCommand().commandId())).save(proof);
            if(update(c,"UPDATE cfa_durable_child_work SET state='CLOSED',settlement_ref=? WHERE scope_id=? AND work_command_id=? AND adoption_ref IS NULL AND settlement_ref IS NULL AND closure_ref IS NULL AND cancel_evidence_ref IS NULL",ref,protocol.scope(),item.workCommand().commandId())!=1)throw integrity();
        }
        update(c,"UPDATE cfa_durable_submission SET child_work_revision=child_work_revision+1 WHERE scope_id=? AND session_id=? AND turn_id=?",protocol.scope(),parent.sessionRef().sessionId(),parent.turnId());
        update(c,"UPDATE cfa_durable_session_head SET revision=?,accepted_command_count=accepted_command_count+1,retained_input_bytes=retained_input_bytes+? WHERE scope_id=? AND session_id=?",revision,intent.byteLength(),protocol.scope(),parent.sessionRef().sessionId());
        authority.event(c,parent.sessionRef().sessionId(),revision,"CHILD_WORK_SETTLED",CommandReceiptCodec.encode(accepted).bytes());
        owner.require(TrustedOwner.Action.READ);owner.require(TrustedOwner.Action.SETTLE_CHILD_WORK);
        return accepted;
    }
    static void requireExactSettlement(long revision,ChildSettlementRequest request,String scope,List<String> pending) {
        if(revision!=request.expectedWorkRevision())throw fail(Reason.CHILD_WORK_REVISION_CONFLICT);
        Set<CommandRef> expected=new HashSet<>();pending.forEach(id->expected.add(CommandRef.of(scope,id)));
        if(!expected.equals(new HashSet<>(request.items().stream().map(ChildSettlementRequest.Item::workCommand).toList())))throw fail(Reason.CHILD_WORK_COVERAGE_MISMATCH);
    }
    ChildWorkResponse.Settlement readSettlement(Connection c,TurnRef parent,Row work)throws SQLException {
        var docs=new EvidenceDocuments(new PostgresContextEvidence(c,settings,parent.sessionRef().scope(),"COMMAND",work.text("work_command_id")));
        var proof=docs.read(work.text("settlement_ref"),SettlementProof.class);
        if(!proof.commandScope().equals(parent.sessionRef().scope())||!proof.parentSessionId().equals(parent.sessionRef().sessionId())||!proof.parentTurnId().equals(parent.turnId())||!proof.workCommandId().equals(work.text("work_command_id"))||work.text("adoption_ref")!=null)throw integrity();
        Row command=one(c,"SELECT * FROM cfa_durable_command WHERE scope_id=? AND owner_session_id=? AND command_id=?",protocol.scope(),parent.sessionRef().sessionId(),proof.settlementCommandId());
        CommandReceipt original=receipt(command);
        if(!(original.result() instanceof CommandReceipt.ChildWorkTargeted targeted)||original.kind()!=CommandReceipt.Kind.SETTLE_CHILD_WORK||!targeted.parentTurn().equals(parent)||targeted.expectedWorkRevision()!=proof.expectedWorkRevision()||!original.acceptedAt().equals(proof.at()))throw integrity();
        var body=PostgresChildController.readMap(command.bytes("intent_bytes"));Map<?,?> actor=(Map<?,?>)body.get("actor");
        var identity=new CommandIntentInput.IntentActor((String)actor.get("issuerId"),(String)actor.get("subjectId"),CommandIntentInput.ActorKind.valueOf((String)actor.get("kind")));
        var raw=StrictJsonReader.read(PostgresSessionMaterials.canonical(body.get("request")),1_048_576);
        var context=new CommandReadContext.SettleChildWork(parent,identity,Optional.empty());PostgresSessionCommands.match(command,raw,context);
        var decoded=(CommandIntentInput.SettleChildWork)SelectedCommandReader.forVersion(command.text("intent_schema")).read(raw,context).input();
        var item=decoded.request().items().stream().filter(v->v.workCommand().equals(CommandRef.of(parent.sessionRef().scope(),work.text("work_command_id")))).findFirst().orElseThrow(PostgresChildLifecycle::integrity);
        if(!item.deliveryRef().equals(Optional.ofNullable(proof.publicDeliveryRef()))||!item.reasonCode().equals(proof.reasonCode())||!item.disposition().name().equals(proof.disposition())||!delivery(c,work).equals(item.deliveryRef()))throw integrity();
        return new ChildWorkResponse.Settlement(original.commandRef(),item.disposition(),item.reasonCode(),original.acceptedAt());
    }
    /** A terminal selected continuation closes new T1 admission in its original result transaction. */
    void sealSelected(Connection c,TurnRef parent,String selected)throws SQLException {
        var docs=new EvidenceDocuments(new PostgresContextEvidence(c,settings,parent.sessionRef().scope(),"TURN",parent.turnId()));
        var continuation=docs.read(selected,DurableAgentContinuation.class);var frame=docs.read(continuation.frameRef(),DurableAgentFrame.class);
        if(!frame.agentRunId().equals(continuation.runId()))throw integrity();
        if(frame.done())update(c,"UPDATE cfa_durable_submission SET child_admission_closed=true,child_terminal_result_ref=COALESCE(child_terminal_result_ref,?) WHERE scope_id=? AND session_id=? AND turn_id=?",selected,protocol.scope(),parent.sessionRef().sessionId(),parent.turnId());
    }
    boolean ready(Connection c,Row turn,boolean success)throws SQLException {
        TurnRef parent=parent(c,turn);
        for(Row work:works(c,parent))if(!ready(turn,work,success))return false;
        return true;
    }
    boolean blocked(Connection c,Row turn)throws SQLException {
        if("TERMINAL".equals(turn.text("state")))return false;
        boolean stopped=Boolean.TRUE.equals(turn.value("child_admission_closed"))||turn.value("first_cancel_command_id")!=null;
        if(!stopped&&turn.value("run_id")!=null)stopped=one(c,"SELECT settled_at FROM cfa_durable_admission WHERE scope_id=? AND run_id=?",protocol.scope(),turn.value("run_id")).value("settled_at")!=null;
        return stopped&&!ready(c,turn,false);
    }
    /** Same queued cancellation/expiry transaction proves no original child dispatch can have won. */
    void closeUnbound(Connection c,Row turn,boolean cancelled,Instant at)throws SQLException {
        if(turn.value("run_id")!=null)throw integrity();TurnRef parent=parent(c,turn);int changed=0;
        Row current=one(c,"SELECT first_cancel_command_id FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=?",protocol.scope(),parent.sessionRef().sessionId(),parent.turnId());
        String cause=current.text("first_cancel_command_id");if(cancelled&&cause==null)throw integrity();
        for(Row work:works(c,parent)) {
            if(!unresolved(work))continue;
            if(!"ACCEPTED".equals(work.text("state"))||work.text("dispatch_evidence_ref")!=null||work.text("child_submit_command_id")!=null)throw integrity();
            if(!cancelled&&at.isBefore(work.instant("deadline")))throw fail(Reason.NOT_QUIESCENT);
            var proof=new PostgresChildCancellation.Closure(1,parent.sessionRef().scope(),parent.sessionRef().sessionId(),parent.turnId(),work.text("work_command_id"),work.text("request_ref"),cause,
                    cancelled?PostgresChildCancellation.ClosureReason.PARENT_CANCELLED_BEFORE_DISPATCH:PostgresChildCancellation.ClosureReason.DEADLINE_BEFORE_DISPATCH,work.instant("deadline"),at);
            String ref=new EvidenceDocuments(new PostgresContextEvidence(c,settings,parent.sessionRef().scope(),"COMMAND",work.text("work_command_id"))).save(proof);
            if(update(c,"UPDATE cfa_durable_child_work SET state='CLOSED',closure_ref=?,failure_code=? WHERE scope_id=? AND work_command_id=? AND state='ACCEPTED' AND closure_ref IS NULL AND settlement_ref IS NULL",ref,proof.reason().name(),protocol.scope(),work.text("work_command_id"))!=1)throw integrity();changed++;
        }
        if(changed>0)update(c,"UPDATE cfa_durable_submission SET child_work_revision=child_work_revision+1 WHERE scope_id=? AND session_id=? AND turn_id=?",protocol.scope(),parent.sessionRef().sessionId(),parent.turnId());
    }
    Barrier barrier(Connection c,Row turn,boolean success)throws SQLException {
        TurnRef parent=parent(c,turn);List<String> required=new ArrayList<>(),closed=new ArrayList<>();
        if(success) {
            String originalResult=turn.text("child_success_result_ref");if(originalResult==null||!Boolean.TRUE.equals(turn.value("child_admission_closed"))||turn.value("run_id")==null)throw integrity();
            one(c,"SELECT effect_id FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND result_digest=? AND operation LIKE '%:result'",settings.storageNamespaceRef(),turn.text("run_id"),originalResult);
            var docs=new EvidenceDocuments(new PostgresContextEvidence(c,settings,parent.sessionRef().scope(),"TURN",parent.turnId()));
            var selected=docs.read(originalResult,DurableAgentContinuation.class);var frame=docs.read(selected.frameRef(),DurableAgentFrame.class);
            if(!selected.runId().equals(turn.text("run_id"))||!frame.done()||frame.outcome().termination()!=io.github.ohyusu.longo.api.runtime.RunTermination.COMPLETED)throw integrity();
        }
        for(Row work:works(c,parent)) {
            verifyOriginalWork(c,parent,work);required.add("sha256:"+work.text("request_ref"));
            if(!ready(turn,work,success))throw fail(Reason.NOT_QUIESCENT);
            var docs=new EvidenceDocuments(new PostgresContextEvidence(c,settings,parent.sessionRef().scope(),"COMMAND",work.text("work_command_id")));
            String cancellation=work.text("cancel_evidence_ref")==null?null:verifyCancellation(c,parent,turn,work,docs);
            if(work.text("adoption_ref")!=null) {
                var proof=docs.read(work.text("adoption_ref"),PostgresChildSelections.AdoptionProof.class);
                if(!proof.workCommandId().equals(work.text("work_command_id"))||!proof.commandScope().equals(parent.sessionRef().scope())||!proof.parentTurnId().equals(parent.turnId())||!proof.runId().equals(turn.text("run_id"))||!proof.requestRef().equals(work.text("request_ref")))throw integrity();
                one(c,"SELECT effect_id FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND operation='materialize:result' AND request_digest=? AND result_digest=? AND adoption_ref=?",settings.storageNamespaceRef(),proof.runId(),proof.inputFrameRef(),proof.resultRef(),proof.sourceProofRef());closed.add("sha256:"+work.text("adoption_ref"));
            } else if(work.text("settlement_ref")!=null){readSettlement(c,parent,work);closed.add("sha256:"+work.text("settlement_ref"));}
            else if(work.text("closure_ref")!=null) {verifyClosure(parent,turn,work,docs);closed.add("sha256:"+work.text("closure_ref"));}
            else {if(cancellation==null)throw integrity();closed.add("sha256:"+cancellation);}
            if(cancellation!=null&&!closed.get(closed.size()-1).equals("sha256:"+cancellation)) {
                String disposition=closed.get(closed.size()-1).substring(7);
                closed.set(closed.size()-1,"sha256:"+docs.save(new CompletionProof(1,work.text("request_ref"),disposition,cancellation)));
            }
        }
        return new Barrier(required,closed);
    }
    private void verifyClosure(TurnRef parent,Row turn,Row work,EvidenceDocuments docs) {
        var proof=docs.read(work.text("closure_ref"),PostgresChildCancellation.Closure.class);proof.require(parent,work.text("work_command_id"),work.text("request_ref"),turn.text("first_cancel_command_id"));
        if(!proof.deadline().equals(work.instant("deadline"))||work.text("dispatch_evidence_ref")!=null||work.text("child_submit_command_id")!=null||!"CLOSED".equals(work.text("state")))throw integrity();
    }
    private String verifyCancellation(Connection c,TurnRef parent,Row turn,Row work,EvidenceDocuments docs)throws SQLException {
        var proof=docs.read(work.text("cancel_evidence_ref"),PostgresChildCancellation.Cancellation.class);proof.require(parent,work.text("work_command_id"),work.text("request_ref"),turn.text("first_cancel_command_id"));
        if(!proof.parentCancelCommandId().equals(work.text("cancel_cause_command_id"))||!proof.childSubmitCommandId().equals(work.text("child_submit_command_id"))||!Objects.equals(proof.cancelCommandId(),work.text("cancel_command_id"))||!proof.at().equals(work.instant("cancel_requested_at")))throw integrity();
        var parentCancel=receipt(one(c,"SELECT * FROM cfa_durable_command WHERE scope_id=? AND command_id=?",protocol.scope(),proof.parentCancelCommandId()));
        if(parentCancel.kind()!=CommandReceipt.Kind.CANCEL_TURN||!(parentCancel.result() instanceof CommandReceipt.TurnTargeted parentTarget)||!parentTarget.turnRef().equals(parent))throw integrity();
        var childSubmit=receipt(one(c,"SELECT * FROM cfa_durable_command WHERE scope_id=? AND command_id=?",protocol.scope(),proof.childSubmitCommandId()));
        if(childSubmit.kind()!=CommandReceipt.Kind.SUBMIT||!(childSubmit.result() instanceof CommandReceipt.TurnAccepted accepted)||!accepted.turnRef().equals(proof.child()))throw integrity();
        if(proof.kind()==PostgresChildCancellation.CancellationKind.CANCEL_REQUESTED) {
            Row command=one(c,"SELECT * FROM cfa_durable_command WHERE scope_id=? AND command_id=? AND command_key=?",protocol.scope(),proof.cancelCommandId(),PostgresChildCancellation.key(work.text("work_command_id")));var original=receipt(command);
            if(!(original.result() instanceof CommandReceipt.TurnTargeted target)||original.kind()!=CommandReceipt.Kind.CANCEL_TURN||!target.turnRef().equals(proof.child())||!EvidenceDigests.sha256(CommandReceiptCodec.encode(original).bytes()).equals(proof.basisRef()))throw integrity();
        } else {
            Row child=one(c,"SELECT state,barrier_evidence_ref FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=?",protocol.scope(),proof.childSessionId(),proof.childTurnId());if(!"TERMINAL".equals(child.text("state"))||!proof.basisRef().equals(child.text("barrier_evidence_ref")))throw integrity();
        }
        return work.text("cancel_evidence_ref");
    }
    static boolean pendingCancellation(Row turn,Row work){return turn.text("first_cancel_command_id")!=null&&work.text("child_submit_command_id")!=null&&work.text("cancel_evidence_ref")==null;}
    static boolean ready(Row turn,Row work,boolean success){return !pendingCancellation(turn,work)&&(success?work.text("adoption_ref")!=null:!unresolved(work));}
    private Optional<String> delivery(Connection c,Row work)throws SQLException{return work.text("delivery_ref")==null?Optional.empty():Optional.of(PostgresChildDelivery.decode(PostgresSessionMaterials.read(c,settings,"sha256:"+work.text("delivery_ref"),"cfa.pg-child-delivery/1")).deliveryRef());}
    private TurnRef parent(Connection c,Row turn)throws SQLException {Row head=one(c,"SELECT command_scope_ref FROM cfa_durable_session_head WHERE scope_id=? AND session_id=?",protocol.scope(),turn.text("session_id"));return TurnRef.of(SessionRef.of(head.text("command_scope_ref"),turn.text("session_id")),turn.text("turn_id"));}
    private List<Row> works(Connection c,TurnRef parent)throws SQLException{return PostgresChildController.rows(c,"SELECT * FROM cfa_durable_child_work WHERE scope_id=? AND session_id=? AND parent_turn_id=? ORDER BY admitted_revision,work_command_id",protocol.scope(),parent.sessionRef().sessionId(),parent.turnId());}
    private void verifyOriginalWork(Connection c,TurnRef parent,Row work)throws SQLException{var original=receipt(one(c,"SELECT * FROM cfa_durable_command WHERE scope_id=? AND owner_session_id=? AND command_id=?",protocol.scope(),parent.sessionRef().sessionId(),work.text("work_command_id")));if(!(original.result() instanceof CommandReceipt.ChildWorkAccepted accepted)||original.kind()!=CommandReceipt.Kind.SUBMIT_CHILD||!accepted.parentTurn().equals(parent)||!accepted.linkCommand().commandId().equals(work.text("link_command_id"))||accepted.goalRevision()!=work.number("goal_revision"))throw integrity();}
    static boolean unresolved(Row work){return work.text("adoption_ref")==null&&work.text("settlement_ref")==null&&work.text("closure_ref")==null&&work.text("cancel_evidence_ref")==null;}
    private static SessionAuthorityException integrity(){return fail(Reason.INTEGRITY_FAILURE);}
}
