package io.github.ohyusu.longo.durable.postgres;

import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.*;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionCommands.receipt;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.*;
import io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority.*;
import io.github.ohyusu.longo.durable.evidence.*;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.protocol.decode.CommandReadContext;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.sql.*;
import java.time.Instant;
import java.util.*;

/** Original parent cancellation obligations, recovered only by the existing controls traversal. @hidden */
final class PostgresChildCancellation {
    private final PostgresDurableAgentApplication application;
    private final PostgresDurableAgentProtocol protocol;
    private final PostgresSessionChildren children;
    private final SessionContractSettings settings;
    private String cursor;
    PostgresChildCancellation(PostgresDurableAgentApplication application,PostgresDurableAgentProtocol protocol,
            PostgresSessionChildren children,SessionContractSettings settings) {
        this.application=Objects.requireNonNull(application);this.protocol=Objects.requireNonNull(protocol);
        this.children=Objects.requireNonNull(children);this.settings=Objects.requireNonNull(settings);
    }

    /** No native controller is required: the parent may have been cancelled while still QUEUED. */
    synchronized void deliver(int limit) {
        if(limit<1||limit>256)throw new IllegalArgumentException("Bounded original Child cancellation traversal required");
        List<String> work=discover(limit,cursor);if(work.isEmpty()&&cursor!=null){cursor=null;work=discover(limit,null);}
        RuntimeException first=null;
        for(String id:work){cursor=id;try{protocol.transaction(c->{recover(c,id);return null;});}catch(RuntimeException failure){if(first==null)first=failure;}}
        if(first!=null)throw first;
    }
    private List<String> discover(int limit,String after) {
        return protocol.transaction(c->{List<String> ids=new ArrayList<>();String sql="SELECT w.work_command_id FROM cfa_durable_child_work w JOIN cfa_durable_submission t ON t.scope_id=w.scope_id AND t.session_id=w.session_id AND t.turn_id=w.parent_turn_id WHERE w.scope_id=? AND ((w.closure_ref IS NULL AND w.state='ACCEPTED' AND (t.first_cancel_command_id IS NOT NULL OR w.deadline<=clock_timestamp())) OR (w.child_submit_command_id IS NOT NULL AND w.cancel_evidence_ref IS NULL AND t.first_cancel_command_id IS NOT NULL)) "+(after==null?"":"AND w.work_command_id>? ")+"AND "+application.executionRouting().sessionPredicate("w.scope_id","w.session_id")+" ORDER BY w.work_command_id LIMIT ?";
            try(var q=c.prepareStatement(sql)){q.setQueryTimeout(10);q.setString(1,protocol.scope());int next=2;if(after!=null)q.setString(next++,after);next=application.executionRouting().bind(q,next);q.setInt(next,limit);try(var r=q.executeQuery()){while(r.next())ids.add(r.getString(1));}}return List.copyOf(ids);});
    }

    void recover(Connection c,String workId)throws SQLException {
        if(c.getAutoCommit()||c.isReadOnly())throw integrity();
        Row located=one(c,"SELECT session_id,parent_turn_id FROM cfa_durable_child_work WHERE scope_id=? AND work_command_id=?",protocol.scope(),workId);
        Row head=one(c,"SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=? FOR NO KEY UPDATE",protocol.scope(),located.text("session_id"));
        Row parent=one(c,"SELECT * FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=? FOR UPDATE",protocol.scope(),located.text("session_id"),located.text("parent_turn_id"));
        if(parent.value("run_id")!=null)one(c,"SELECT * FROM cfa_durable_admission WHERE scope_id=? AND run_id=? FOR UPDATE",protocol.scope(),parent.value("run_id"));
        TurnRef parentRef=TurnRef.of(SessionRef.of(head.text("command_scope_ref"),head.text("session_id")),parent.text("turn_id"));
        Row work=one(c,"SELECT * FROM cfa_durable_child_work WHERE scope_id=? AND work_command_id=?",protocol.scope(),workId);
        verifyWorkCommand(c,parentRef,work);
        EvidenceDocuments documents=new EvidenceDocuments(new PostgresContextEvidence(c,settings,parentRef.sessionRef().scope(),"COMMAND",workId));
        String cause=parent.text("first_cancel_command_id");Row parentCancel=cause==null?null:parentCancel(c,parentRef,head,cause);
        if(work.text("closure_ref")!=null){verifyClosure(documents.read(work.text("closure_ref"),Closure.class),parentRef,work,cause);return;}
        if(work.text("cancel_evidence_ref")!=null){verifyCancellation(c,documents.read(work.text("cancel_evidence_ref"),Cancellation.class),parentRef,work,cause);return;}
        Instant at=now(c);
        if("ACCEPTED".equals(work.text("state"))) {
            if(cause==null&&at.isBefore(work.instant("deadline")))return;
            // The original parent lock is also T2's admission lock. Only this winning cut proves no dispatch.
            work=one(c,"SELECT * FROM cfa_durable_child_work WHERE scope_id=? AND work_command_id=? FOR UPDATE",protocol.scope(),workId);
            if(work.text("child_submit_command_id")!=null||work.text("dispatch_evidence_ref")!=null)throw integrity();
            var closed=new Closure(1,parentRef.sessionRef().scope(),parentRef.sessionRef().sessionId(),parentRef.turnId(),workId,work.text("request_ref"),cause,
                    cause==null?ClosureReason.DEADLINE_BEFORE_DISPATCH:ClosureReason.PARENT_CANCELLED_BEFORE_DISPATCH,work.instant("deadline"),at);
            String ref=documents.save(closed);
            if(update(c,"UPDATE cfa_durable_child_work SET state='CLOSED',closure_ref=?,failure_code=? WHERE scope_id=? AND work_command_id=? AND state='ACCEPTED' AND closure_ref IS NULL",ref,closed.reason().name(),protocol.scope(),workId)!=1)throw integrity();
            bump(c,head,parentRef,"CHILD_NOT_DISPATCHED",closed,documents);return;
        }
        if(cause==null||work.text("child_submit_command_id")==null)return;
        var actor=actor(parentCancel);
        if(!settings.controls().permits(actor,"sha256:"+head.text("owner_binding_ref"),TrustedOwner.Action.CANCEL_TURN))throw new SessionAuthorityException(SessionAuthorityException.Reason.UNAUTHORIZED);
        var selected=new Work(CommandRef.of(parentRef.sessionRef().scope(),workId),CommandRef.of(parentRef.sessionRef().scope(),work.text("link_command_id")),work.number("goal_revision"),work.text("request_ref"),work.instant("deadline"),WorkAction.CANCEL);
        var target=children.targetFor(c,selected);target.owner.require(TrustedOwner.Action.READ);target.owner.require(TrustedOwner.Action.CANCEL_TURN);
        var submission=receipt(one(c,"SELECT * FROM cfa_durable_command WHERE scope_id=? AND command_id=?",protocol.scope(),work.text("child_submit_command_id")));
        if(!(submission.result() instanceof CommandReceipt.TurnAccepted accepted))throw integrity();TurnRef child=accepted.turnRef();
        // Child head/Turn precede work. This also serializes with child promotion and terminal projection.
        target.authority.lockChildCancellation(c,target,child.sessionRef());
        Row childTurn=one(c,"SELECT * FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=? FOR UPDATE",protocol.scope(),child.sessionRef().sessionId(),child.turnId());
        work=one(c,"SELECT * FROM cfa_durable_child_work WHERE scope_id=? AND work_command_id=? FOR UPDATE",protocol.scope(),workId);
        String cancelCommand=null,basis;CancellationKind kind;
        if("TERMINAL".equals(childTurn.text("state"))) {
            if(childTurn.text("barrier_evidence_ref")==null)throw integrity();
            kind=CancellationKind.CHILD_ALREADY_TERMINAL;basis=childTurn.text("barrier_evidence_ref");
        }else {
            var command=target.authority.cancelChildOwned(c,target,child,key(workId));
            if(command.kind()!=CommandReceipt.Kind.CANCEL_TURN||!(command.result() instanceof CommandReceipt.TurnTargeted cancelled)||!cancelled.turnRef().equals(child))throw integrity();
            cancelCommand=command.commandRef().commandId();kind=CancellationKind.CANCEL_REQUESTED;
            basis=EvidenceDigests.sha256(CommandReceiptCodec.encode(command).bytes());
        }
        Instant recordedAt=now(c);
        var evidence=new Cancellation(1,parentRef.sessionRef().scope(),parentRef.sessionRef().sessionId(),parentRef.turnId(),workId,work.text("request_ref"),cause,
                submission.commandRef().commandId(),child.sessionRef().scope(),child.sessionRef().sessionId(),child.turnId(),kind,cancelCommand,basis,recordedAt);
        String ref=documents.save(evidence);
        if(update(c,"UPDATE cfa_durable_child_work SET cancel_cause_command_id=?,cancel_command_id=?,cancel_evidence_ref=?,cancel_requested_at=? WHERE scope_id=? AND work_command_id=? AND cancel_evidence_ref IS NULL",cause,cancelCommand,ref,recordedAt,protocol.scope(),workId)!=1)throw integrity();
        bump(c,head,parentRef,kind==CancellationKind.CANCEL_REQUESTED?"CHILD_CANCEL_REQUESTED":"CHILD_TERMINAL_OBSERVED",evidence,documents);
    }

    private Row parentCancel(Connection c,TurnRef parent,Row head,String cause)throws SQLException {
        Row row=one(c,"SELECT * FROM cfa_durable_command WHERE scope_id=? AND command_id=?",protocol.scope(),cause);
        var saved=receipt(row);
        if(saved.kind()!=CommandReceipt.Kind.CANCEL_TURN||!(saved.result() instanceof CommandReceipt.TurnTargeted targeted)||!targeted.turnRef().equals(parent)
                ||!row.text("owner_session_id").equals(parent.sessionRef().sessionId())||!row.text("trusted_context_ref").equals(head.text("owner_binding_ref")))throw integrity();
        Map<String,Object> intent=PostgresChildController.readMap(row.bytes("intent_bytes"));var delegation=delegation(intent.get("delegation"));
        PostgresSessionCommands.match(row,StrictJsonReader.read(PostgresSessionMaterials.canonical(intent.get("request")),1_048_576),new CommandReadContext.Cancel(parent,actor(row),delegation));
        return row;
    }
    private void verifyWorkCommand(Connection c,TurnRef parent,Row work)throws SQLException {
        var original=receipt(one(c,"SELECT * FROM cfa_durable_command WHERE scope_id=? AND command_id=?",protocol.scope(),work.text("work_command_id")));
        if(original.kind()!=CommandReceipt.Kind.SUBMIT_CHILD||!(original.result() instanceof CommandReceipt.ChildWorkAccepted accepted)
                ||!accepted.parentTurn().equals(parent)||!accepted.linkCommand().commandId().equals(work.text("link_command_id"))||accepted.goalRevision()!=work.number("goal_revision"))throw integrity();
    }
    private void verifyCancellation(Connection c,Cancellation evidence,TurnRef parent,Row work,String cause)throws SQLException {
        evidence.require(parent,work.text("work_command_id"),work.text("request_ref"),cause);
        if(!evidence.childSubmitCommandId().equals(work.text("child_submit_command_id"))||!Objects.equals(evidence.parentCancelCommandId(),work.text("cancel_cause_command_id"))||!Objects.equals(evidence.cancelCommandId(),work.text("cancel_command_id"))||!evidence.at().equals(work.instant("cancel_requested_at")))throw integrity();
        var submit=receipt(one(c,"SELECT * FROM cfa_durable_command WHERE scope_id=? AND command_id=?",protocol.scope(),evidence.childSubmitCommandId()));
        if(!(submit.result() instanceof CommandReceipt.TurnAccepted accepted)||!accepted.turnRef().equals(evidence.child()))throw integrity();
        if(evidence.kind()==CancellationKind.CANCEL_REQUESTED){var row=one(c,"SELECT * FROM cfa_durable_command WHERE scope_id=? AND command_id=?",protocol.scope(),evidence.cancelCommandId());var original=receipt(row);
            if(!key(evidence.workCommandId()).equals(row.text("command_key"))||original.kind()!=CommandReceipt.Kind.CANCEL_TURN||!(original.result() instanceof CommandReceipt.TurnTargeted targeted)||!targeted.turnRef().equals(evidence.child())||!EvidenceDigests.sha256(CommandReceiptCodec.encode(original).bytes()).equals(evidence.basisRef()))throw integrity();
        }else {var original=one(c,"SELECT * FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=?",protocol.scope(),evidence.childSessionId(),evidence.childTurnId());if(!"TERMINAL".equals(original.text("state"))||!evidence.basisRef().equals(original.text("barrier_evidence_ref")))throw integrity();}
    }
    private static void verifyClosure(Closure closure,TurnRef parent,Row work,String cause){closure.require(parent,work.text("work_command_id"),work.text("request_ref"),cause);if(!closure.deadline().equals(work.instant("deadline"))||work.text("child_submit_command_id")!=null||work.text("dispatch_evidence_ref")!=null||!"CLOSED".equals(work.text("state")))throw integrity();}
    private void bump(Connection c,Row head,TurnRef parent,String kind,Object value,EvidenceDocuments documents)throws SQLException {
        long revision=head.number("revision")+1;var eventStore=new PostgresContextEvidence(c,settings,parent.sessionRef().scope(),"TURN",parent.turnId());String eventRef=new EvidenceDocuments(eventStore).save(value);byte[] bytes=eventStore.get(eventRef);
        update(c,"UPDATE cfa_durable_session_head SET revision=? WHERE scope_id=? AND session_id=?",revision,protocol.scope(),parent.sessionRef().sessionId());
        update(c,"UPDATE cfa_durable_submission SET child_work_revision=child_work_revision+1 WHERE scope_id=? AND session_id=? AND turn_id=?",protocol.scope(),parent.sessionRef().sessionId(),parent.turnId());
        update(c,"INSERT INTO cfa_durable_session_revision_fact(scope_id,session_id,revision,kind,fact_bytes,fact_digest) VALUES(?,?,?,?,?,?)",protocol.scope(),parent.sessionRef().sessionId(),revision,kind,bytes,EvidenceDigests.sha256(bytes));
    }
    static String key(String work){io.github.ohyusu.longo.api.wire.WireScalars.opaqueRef(work,"workCommandId");return "child-cancel-"+work;}
    private static IntentActor actor(Row row){if(!CommandIntentCodec.INTENT_VERSION.equals(row.text("intent_schema"))||!EvidenceDigests.sha256(row.bytes("intent_bytes")).equals(row.text("intent_digest")))throw integrity();Map<String,Object> original=PostgresChildController.readMap(row.bytes("intent_bytes"));if(!(original.get("actor") instanceof Map<?,?> a)||!a.keySet().equals(Set.of("issuerId","subjectId","kind")))throw integrity();return new IntentActor((String)a.get("issuerId"),(String)a.get("subjectId"),ActorKind.valueOf((String)a.get("kind")));}
    private static Optional<IntentDelegation> delegation(Object raw){if(raw==null)return Optional.empty();if(!(raw instanceof Map<?,?> d)||!d.keySet().equals(Set.of("issuerId","grantId","grantRevision","grantMaterialRef")))throw integrity();return Optional.of(new IntentDelegation((String)d.get("issuerId"),(String)d.get("grantId"),Long.parseLong((String)d.get("grantRevision")),(String)d.get("grantMaterialRef")));}
    private static SessionAuthorityException integrity(){return new SessionAuthorityException(SessionAuthorityException.Reason.INTEGRITY_FAILURE);}
    enum ClosureReason { PARENT_CANCELLED_BEFORE_DISPATCH, DEADLINE_BEFORE_DISPATCH }
    record Closure(int schemaVersion,String scope,String parentSessionId,String parentTurnId,String workCommandId,String requestRef,String parentCancelCommandId,ClosureReason reason,Instant deadline,Instant at) {
        Closure {if(schemaVersion!=1||reason==null||deadline==null||at==null||(reason==ClosureReason.PARENT_CANCELLED_BEFORE_DISPATCH)!=(parentCancelCommandId!=null)||reason==ClosureReason.DEADLINE_BEFORE_DISPATCH&&at.isBefore(deadline))throw integrity();EvidenceDigests.require(requestRef);}
        void require(TurnRef parent,String work,String request,String cancel){if(!scope.equals(parent.sessionRef().scope())||!parentSessionId.equals(parent.sessionRef().sessionId())||!parentTurnId.equals(parent.turnId())||!workCommandId.equals(work)||!requestRef.equals(request)||parentCancelCommandId!=null&&!parentCancelCommandId.equals(cancel))throw integrity();}
    }
    enum CancellationKind { CANCEL_REQUESTED, CHILD_ALREADY_TERMINAL }
    record Cancellation(int schemaVersion,String scope,String parentSessionId,String parentTurnId,String workCommandId,String requestRef,String parentCancelCommandId,String childSubmitCommandId,String childScope,String childSessionId,String childTurnId,CancellationKind kind,String cancelCommandId,String basisRef,Instant at) {
        Cancellation {if(schemaVersion!=1||parentCancelCommandId==null||childSubmitCommandId==null||kind==null||at==null||(kind==CancellationKind.CANCEL_REQUESTED)!=(cancelCommandId!=null))throw integrity();EvidenceDigests.require(requestRef);EvidenceDigests.require(basisRef);}
        TurnRef child(){return TurnRef.of(SessionRef.of(childScope,childSessionId),childTurnId);}
        void require(TurnRef parent,String work,String request,String cancel){if(!scope.equals(parent.sessionRef().scope())||!parentSessionId.equals(parent.sessionRef().sessionId())||!parentTurnId.equals(parent.turnId())||!workCommandId.equals(work)||!requestRef.equals(request)||!parentCancelCommandId.equals(cancel))throw integrity();}
    }
}
