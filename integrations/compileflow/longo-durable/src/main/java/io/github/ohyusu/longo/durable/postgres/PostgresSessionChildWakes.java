package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.runtime.DurableManagedProcess;
import io.github.ohyusu.longo.durable.effect.DurableWaitObservation;
import com.alibaba.compileflow.durable.api.wait.WaitOutcome;

import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.*;
import static io.github.ohyusu.longo.durable.postgres.PostgresChildController.integrity;
import io.github.ohyusu.longo.durable.child.*;
import io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority.*;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.wait.WaitToken;
import com.alibaba.compileflow.durable.spi.outbox.DurableOutboxSink.OutboundEvent;
import com.alibaba.compileflow.engine.ProcessRef;
import java.sql.*;
import java.time.Instant;
import java.util.*;

/** Existing encrypted Inbox participant, invoked by the original controls traversal. @hidden */
final class PostgresSessionChildWakes implements PostgresChildController.WakeVerifier {
    private final PostgresDurableAgentApplication application;
    private final PostgresDurableAgentProtocol protocol;
    private final PostgresSessionChildren children;
    private final SessionContractSettings settings;
    private UUID cursor;
    PostgresSessionChildWakes(PostgresDurableAgentApplication application,PostgresDurableAgentProtocol protocol,
            PostgresSessionChildren children,SessionContractSettings settings) {
        this.application=Objects.requireNonNull(application);this.protocol=Objects.requireNonNull(protocol);
        this.children=Objects.requireNonNull(children);this.settings=Objects.requireNonNull(settings);
    }
    static boolean accepts(OutboundEvent event) {
        return "WAIT_COMMITTED".equals(event.eventType())&&ProcessRef.DEFAULT_NAMESPACE.equals(event.namespace())
                &&DurableManagedProcess.DEFINITION.code().equals(event.processCode())
                &&Set.of(DurableManagedProcess.CHILD_WAIT_NODE,DurableManagedProcess.COLLECT_WAIT_NODE).contains(event.payload().get("elementId"));
    }
    void receive(OutboundEvent event) {
        if(!accepts(event))throw integrity();
        protocol.transaction(c->{var bound=lockRun(c,event.runId().value());var docs=documents(c,bound);var source=source(event,bound.origin(),docs);
            prepared(c,bound,source.kind(),source.requestId(),source.frameRef(),source.requestRef());
            application.inbox().persist(c,event);
            Row old=one(c,"SELECT * FROM cfa_durable_inbox WHERE tenant=? AND event_id=? FOR UPDATE",namespace(),event.eventId());
            if(old.text("child_frame_ref")!=null){verifySource(old,event,bound.origin(),docs);return null;}
            if(old.text("scope_id")!=null||old.text("context_frame_ref")!=null)throw integrity();
            update(c,"UPDATE cfa_durable_inbox SET child_scope_id=?,child_session_id=?,child_turn_id=?,child_run_id=?,child_wait_kind=?,child_wait_id=?,child_occurrence_sequence=?,child_frame_ref=?,child_tool_effect_id=?,child_request_ref=?,child_deadline=?,child_wait_request_id=? WHERE tenant=? AND event_id=? AND child_frame_ref IS NULL",
                    protocol.scope(),bound.locked().parent().sessionRef().sessionId(),bound.locked().parent().turnId(),UUID.fromString(bound.origin().runId()),source.kind(),event.occurrenceId(),source.sequence(),source.frameRef(),source.toolEffectId(),source.requestRef(),source.deadline(),source.requestId(),namespace(),event.eventId());
            var saved=evidence(c,bound).receipt(bound.origin().runId(),source.requestId(),waitOperation(source.kind()),source.frameRef());
            if(saved.isPresent())close(c,namespace(),event.eventId(),readObservation(docs,source.kind(),saved.orElseThrow()));
            return null;});
    }
    synchronized void deliver(int limit) {
        if(limit<1||limit>256)throw new IllegalArgumentException("Bounded Child wake traversal required");
        List<UUID> ids=discover(limit,cursor);if(ids.isEmpty()&&cursor!=null){cursor=null;ids=discover(limit,null);}
        RuntimeException first=null;
        for(UUID id:ids){cursor=id;try{var selected=protocol.transaction(c->select(c,id));if(selected==null)continue;
                try{if(selected.wake() instanceof Wake wake)application.completeChildWake(selected.run(),selected.token(),wake);
                    else application.completeChildCollect(selected.run(),selected.token(),(CollectWake)selected.wake());}
                catch(RuntimeException uncertain){/* The retained request-bound adoption, not delivery ACK, resolves the inbox. */}
            }catch(RuntimeException failure){if(first==null)first=failure;}}
        if(first!=null)throw first;
    }
    private List<UUID> discover(int limit,UUID after) {
        return protocol.transaction(c->{List<UUID> ids=new ArrayList<>();
            try(var q=c.prepareStatement("SELECT event_id FROM cfa_durable_inbox i WHERE tenant=? AND child_scope_id=? AND child_frame_ref IS NOT NULL AND NOT resolved "+(after==null?"":"AND event_id>? ")+"AND "+application.executionRouting().sessionPredicate("i.child_scope_id","i.child_session_id")+" ORDER BY event_id LIMIT ?")){
                q.setString(1,namespace());q.setString(2,protocol.scope());int next=3;if(after!=null)q.setObject(next++,after);next=application.executionRouting().bind(q,next);q.setInt(next,limit);
                try(var r=q.executeQuery()){while(r.next())ids.add(r.getObject(1,UUID.class));}}return List.copyOf(ids);});
    }
    private Delivery select(Connection c,UUID id)throws SQLException {
        var located=one(c,"SELECT child_run_id FROM cfa_durable_inbox WHERE tenant=? AND event_id=?",namespace(),id);
        var bound=lockRun(c,located.text("child_run_id"));var docs=documents(c,bound);
        Row inbox=one(c,"SELECT * FROM cfa_durable_inbox WHERE tenant=? AND event_id=? FOR UPDATE",namespace(),id);
        if(Boolean.TRUE.equals(inbox.value("resolved")))return null;
        var original=application.inbox().read(c,id);var source=verifySource(inbox,original,bound.origin(),docs);
        if(bound.locked().admission().value("released_at")!=null){update(c,"UPDATE cfa_durable_inbox SET resolved=true,child_terminal_ref=? WHERE tenant=? AND event_id=?",bound.locked().admission().text("release_barrier_ref"),namespace(),id);return null;}
        if(inbox.text("child_wake_result_ref")!=null){Object wake="CONTROLLER".equals(source.kind())?docs.read(inbox.text("child_wake_result_ref"),Wake.class):docs.read(inbox.text("child_wake_result_ref"),CollectWake.class);verifyWake(inbox,wake);return delivery(original,wake);}
        if(!now(c).isBefore(source.deadline()))return null;
        String basis;
        if("CONTROLLER".equals(source.kind())) {
            var ready=PostgresChildController.rows(c,"SELECT w.request_ref FROM cfa_durable_child_work w LEFT JOIN cfa_durable_submission t ON t.scope_id=w.scope_id AND t.submit_command_id=w.child_submit_command_id WHERE w.scope_id=? AND w.session_id=? AND w.parent_turn_id=? AND w.settlement_ref IS NULL AND w.delivery_ref IS NULL AND w.closure_ref IS NULL AND w.cancel_evidence_ref IS NULL AND (w.state='ACCEPTED' OR t.state='TERMINAL') ORDER BY w.admitted_revision,w.work_command_id LIMIT 1",protocol.scope(),bound.locked().parent().sessionRef().sessionId(),bound.locked().parent().turnId());
            basis=ready.isEmpty()?null:ready.get(0).text("request_ref");
            if(basis==null&&Boolean.TRUE.equals(bound.locked().turn().value("child_admission_closed"))
                    &&PostgresChildController.rows(c,"SELECT work_command_id FROM cfa_durable_child_work WHERE scope_id=? AND session_id=? AND parent_turn_id=? AND delivery_ref IS NULL AND settlement_ref IS NULL AND closure_ref IS NULL AND cancel_evidence_ref IS NULL LIMIT 1",protocol.scope(),bound.locked().parent().sessionRef().sessionId(),bound.locked().parent().turnId()).isEmpty()) {
                basis=bound.locked().turn().text("child_terminal_result_ref");if(basis==null)basis=bound.locked().turn().text("child_success_result_ref");
                if(basis!=null) {
                    one(c,"SELECT effect_id FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND result_digest=? AND operation LIKE '%:result'",namespace(),bound.origin().runId(),basis);
                    var continuation=docs.read(basis,io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation.class);
                    var terminal=docs.read(continuation.frameRef(),io.github.ohyusu.longo.durable.protocol.DurableAgentFrame.class);
                    if(!continuation.runId().equals(bound.origin().runId())||!terminal.agentRunId().equals(bound.origin().runId())||!terminal.done())throw integrity();
                }
            }
        } else {
            var request=docs.read(source.requestRef(),PostgresChildController.CollectRequest.class);
            var work=one(c,"SELECT * FROM cfa_durable_child_work WHERE scope_id=? AND session_id=? AND parent_turn_id=? AND work_command_id=?",protocol.scope(),bound.locked().parent().sessionRef().sessionId(),bound.locked().parent().turnId(),request.work().workCommand().commandId());
            basis=PostgresChildController.disposition(work);if(basis==null)basis=work.text("delivery_ref");
        }
        if(basis==null)return null;
        String cause=docs.save(new Cause(1,bound.origin().runId(),id.toString(),source.kind(),source.frameRef(),basis));
        Object wake="CONTROLLER".equals(source.kind())?new Wake(1,bound.origin().runId(),source.frameRef(),cause,source.requestId()):new CollectWake(1,bound.origin().runId(),source.frameRef(),source.toolEffectId(),source.requestRef(),cause);
        String result=docs.save(wake);update(c,"UPDATE cfa_durable_inbox SET child_wake_ref=?,child_wake_result_ref=? WHERE tenant=? AND event_id=?",cause,result,namespace(),id);
        return delivery(original,wake);
    }
    @Override public void controller(Connection c,Origin origin,DurableWaitObservation metadata,Wake wake,DurableEffectContext effect)throws SQLException {
        PostgresChildController.nativeEffect(origin,effect);verify(c,origin,"CONTROLLER",metadata,wake,null);
    }
    @Override public void collect(Connection c,PreparedCollect prepared,DurableWaitObservation metadata,CollectWake wake,DurableEffectContext effect)throws SQLException {
        var bound=lockRun(c,prepared.runId());PostgresChildController.nativeEffect(bound.origin(),effect);verify(c,bound.origin(),"COLLECT",metadata,wake,prepared);
    }
    private void verify(Connection c,Origin origin,String kind,DurableWaitObservation observation,Object wake,PreparedCollect prepared)throws SQLException {
        var bound=lockRun(c,origin.runId());if(!bound.origin().equals(origin))throw integrity();var docs=documents(c,bound);var evidence=evidence(c,bound);
        String frameRef=prepared==null?controllerFrame(c,bound,observation.requestId()):prepared.inputFrameRef();
        prepared(c,bound,kind,observation.requestId(),frameRef,prepared==null?null:prepared.requestRef());
        var retained=evidence.receipt(origin.runId(),observation.requestId(),waitOperation(kind),frameRef);
        if(retained.isPresent()) {
            if(!retained.orElseThrow().equals(docs.save(observationValue(kind,observation,wake))))throw integrity();
            return;
        }
        var inbox=optional(c,"SELECT * FROM cfa_durable_inbox WHERE tenant=? AND child_scope_id=? AND child_run_id=? AND child_wait_kind=? AND child_wait_request_id=? FOR UPDATE",
                namespace(),protocol.scope(),UUID.fromString(origin.runId()),kind,observation.requestId());
        if(observation.outcome()==WaitOutcome.TIMED_OUT){if(wake!=null)throw integrity();}
        else {
            if(inbox==null||wake==null)throw integrity();
            var original=application.inbox().read(c,UUID.fromString(inbox.text("event_id")));var source=verifySource(inbox,original,origin,docs);
            if(prepared!=null&&(!prepared.inputFrameRef().equals(source.frameRef())||!prepared.toolEffectId().equals(source.toolEffectId())||!prepared.requestRef().equals(source.requestRef())||!prepared.deadline().equals(source.deadline())))throw integrity();
            verifyWake(inbox,wake);
            Object selected="CONTROLLER".equals(kind)?docs.read(inbox.text("child_wake_result_ref"),Wake.class):docs.read(inbox.text("child_wake_result_ref"),CollectWake.class);
            if(!selected.equals(wake))throw integrity();
        }
        evidence.confirm(origin.runId(),observation.requestId(),waitOperation(kind),frameRef,docs.save(observationValue(kind,observation,wake)));
        if(inbox!=null)close(c,namespace(),UUID.fromString(inbox.text("event_id")),observation);
    }
    static void close(Connection c,String tenant,UUID eventId,DurableWaitObservation observation)throws SQLException {
        var inbox=one(c,"SELECT * FROM cfa_durable_inbox WHERE tenant=? AND event_id=? FOR UPDATE",tenant,eventId);
        if(!observation.requestId().equals(inbox.text("child_wait_request_id")))throw integrity();
        if(inbox.value("child_wake_observed_at")!=null){if(!observation.observedAt().equals(inbox.instant("child_wake_observed_at"))||!observation.outcome().name().equals(inbox.text("child_wake_resolution")))throw integrity();return;}
        if(Boolean.TRUE.equals(inbox.value("resolved")))throw integrity();
        update(c,"UPDATE cfa_durable_inbox SET resolved=true,child_wake_observed_at=?,child_wake_resolution=? WHERE tenant=? AND event_id=?",observation.observedAt(),observation.outcome().name(),tenant,eventId);
    }
    private static Object observationValue(String kind,DurableWaitObservation observation,Object wake) {
        return "CONTROLLER".equals(kind)?new DurableChildProcessActions.WakeObservation(observation,(Wake)wake)
                :new io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions.CollectWaitObservation(observation,(CollectWake)wake);
    }
    private static DurableWaitObservation readObservation(EvidenceDocuments docs,String kind,String ref) {
        return "CONTROLLER".equals(kind)?docs.read(ref,DurableChildProcessActions.WakeObservation.class).waitObservation()
                :docs.read(ref,io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions.CollectWaitObservation.class).waitObservation();
    }
    private static String waitOperation(String kind){return "CONTROLLER".equals(kind)?"child-wait":"child-collect-wait";}
    private String controllerFrame(Connection c,Bound bound,String requestId)throws SQLException {
        var docs=documents(c,bound);var evidence=evidence(c,bound);String run=bound.origin().runId();
        var request=one(c,"SELECT request_digest,result_digest FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND effect_id=? AND operation='child-load'",namespace(),run,requestId);
        if(docs.read(request.text("result_digest"),Selection.class).kind()!=SelectionKind.WAIT)throw integrity();
        var input=docs.read(request.text("request_digest"),DurableChildFrame.class);
        if(!input.origin().equals(bound.origin())||input.route()!=DurableChildFrame.Route.LOAD)throw integrity();
        var result=docs.read(evidence.receipt(run,requestId,"child-load:result",request.text("request_digest")).orElseThrow(PostgresChildController::integrity),DurableChildContinuation.class);
        var frame=docs.read(result.frameRef(),DurableChildFrame.class);
        if(!run.equals(result.runId())||!frame.origin().equals(bound.origin())||frame.route()!=DurableChildFrame.Route.WAIT
                ||!requestId.equals(frame.waitRequestId())||!requestId.equals(result.waitRequestId()))throw integrity();
        return result.frameRef();
    }
    private void prepared(Connection c,Bound bound,String kind,String requestId,String frameRef,String requestRef)throws SQLException {
        if("CONTROLLER".equals(kind)){if(!controllerFrame(c,bound,requestId).equals(frameRef))throw integrity();return;}
        var docs=documents(c,bound);var evidence=evidence(c,bound);
        var choice=docs.read(evidence.receipt(bound.origin().runId(),requestId,"child-collect-prepare",frameRef).orElseThrow(PostgresChildController::integrity),CollectChoice.class);
        if(choice.prepared()==null||!choice.prepared().toolEffectId().equals(requestId)||!choice.prepared().requestRef().equals(requestRef))throw integrity();
        var request=docs.read(requestRef,PostgresChildController.CollectRequest.class);
        if(!request.origin().equals(bound.origin())||!request.inputFrameRef().equals(frameRef)||!request.toolEffectId().equals(requestId))throw integrity();
    }
    private PostgresContextEvidence evidence(Connection c,Bound bound)throws SQLException {
        return new PostgresContextEvidence(c,settings,bound.locked().parent().sessionRef().scope(),"TURN",bound.locked().parent().turnId());
    }
    static Source source(OutboundEvent event,Origin origin,EvidenceDocuments docs) {
        if(!accepts(event)||!origin.runId().equals(event.runId().value())||!origin.runId().equals(event.payload().get("runId"))||!event.occurrenceId().toString().equals(event.payload().get("waitId")))throw integrity();
        if(!(event.payload().get("attributes") instanceof Map<?,?> a)||!origin.runId().equals(a.get("runId")))throw integrity();
        Instant deadline=Instant.parse(Objects.toString(a.get("deadline")));String frame;String tool=null,request=null,kind,requestId;
        if(DurableManagedProcess.CHILD_WAIT_NODE.equals(event.payload().get("elementId"))) {
            if(!a.keySet().equals(Set.of("schema","runId","controllerFrameRef","deadline","waitRequestId"))||!"cfa.child-controller-wait/1".equals(a.get("schema"))||!deadline.equals(origin.deadline()))throw integrity();
            frame=Objects.toString(a.get("controllerFrameRef"));var value=docs.read(frame,DurableChildFrame.class);
            requestId=Objects.toString(a.get("waitRequestId"));
            if(!value.origin().equals(origin)||value.route()!=DurableChildFrame.Route.WAIT||!requestId.equals(value.waitRequestId()))throw integrity();kind="CONTROLLER";
        }else {
            if(!a.keySet().equals(Set.of("schema","runId","inputFrameRef","toolEffectId","requestRef","deadline"))||!"cfa.child-collect-wait/1".equals(a.get("schema"))||deadline.isAfter(origin.deadline()))throw integrity();
            frame=Objects.toString(a.get("inputFrameRef"));tool=Objects.toString(a.get("toolEffectId"));request=Objects.toString(a.get("requestRef"));
            var value=docs.read(request,PostgresChildController.CollectRequest.class);
            if(!value.origin().equals(origin)||!value.inputFrameRef().equals(frame)||!value.toolEffectId().equals(tool)||deadline.isAfter(value.work().deadline()))throw integrity();kind="COLLECT";requestId=tool;
        }
        long sequence;try{sequence=Long.parseLong(Objects.toString(event.payload().get("occurrenceSequence")));}catch(NumberFormatException failure){throw integrity();}
        if(sequence<1||!(event.payload().get("waitToken") instanceof String token)||token.isBlank())throw integrity();
        return new Source(kind,frame,tool,request,requestId,deadline,sequence);
    }
    private static Source verifySource(Row row,OutboundEvent event,Origin origin,EvidenceDocuments docs) {
        Source source=source(event,origin,docs);
        if(!origin.runId().equals(row.text("child_run_id"))||!event.occurrenceId().toString().equals(row.text("child_wait_id"))
                ||source.sequence()!=row.number("child_occurrence_sequence")||!source.kind().equals(row.text("child_wait_kind"))
                ||!source.requestId().equals(row.text("child_wait_request_id"))||!source.frameRef().equals(row.text("child_frame_ref"))||!Objects.equals(source.toolEffectId(),row.text("child_tool_effect_id"))
                ||!Objects.equals(source.requestRef(),row.text("child_request_ref"))||!source.deadline().equals(row.instant("child_deadline")))throw integrity();return source;
    }
    private static void verifyWake(Row row,Object wake){if(row.text("child_wake_result_ref")==null)throw integrity();
        if(wake instanceof Wake value){if(!value.runId().equals(row.text("child_run_id"))||!value.controllerFrameRef().equals(row.text("child_frame_ref"))||!value.causeRef().equals(row.text("child_wake_ref"))||!value.waitRequestId().equals(row.text("child_wait_request_id")))throw integrity();}
        else if(wake instanceof CollectWake value){if(!value.runId().equals(row.text("child_run_id"))||!value.inputFrameRef().equals(row.text("child_frame_ref"))||!value.toolEffectId().equals(row.text("child_tool_effect_id"))||!value.requestRef().equals(row.text("child_request_ref"))||!value.causeRef().equals(row.text("child_wake_ref")))throw integrity();}else throw integrity();}
    private Bound lockRun(Connection c,String run)throws SQLException {
        var row=one(c,"SELECT a.child_origin_ref,a.turn_id,h.command_scope_ref FROM cfa_durable_admission a JOIN cfa_durable_session_head h USING(scope_id,session_id) WHERE a.scope_id=? AND a.run_id=?",protocol.scope(),UUID.fromString(run));
        if(row.text("child_origin_ref")==null)throw integrity();var origin=new EvidenceDocuments(new PostgresContextEvidence(c,settings,row.text("command_scope_ref"),"TURN",row.text("turn_id"))).read(row.text("child_origin_ref"),Origin.class);
        return new Bound(origin,children.lockOrigin(c,origin));
    }
    private EvidenceDocuments documents(Connection c,Bound bound)throws SQLException{return new EvidenceDocuments(new PostgresContextEvidence(c,settings,bound.locked().parent().sessionRef().scope(),"TURN",bound.locked().parent().turnId()));}
    private Delivery delivery(OutboundEvent event,Object wake){return new Delivery(event.runId(),new WaitToken(event.payload().get("waitToken").toString()),wake);}
    private static Row optional(Connection c,String sql,Object... args)throws SQLException {
        var rows=PostgresSessionAuthority.rows(c,sql,args);if(rows.size()>1)throw integrity();return rows.isEmpty()?null:rows.get(0);
    }
    private String namespace(){return settings.storageNamespaceRef();}
    record Source(String kind,String frameRef,String toolEffectId,String requestRef,String requestId,Instant deadline,long sequence){}
    record Cause(int schemaVersion,String runId,String eventId,String kind,String frameRef,String basisRef){}
    private record Bound(Origin origin,PostgresSessionChildren.LockedOrigin locked){}
    private record Delivery(ProcessRunId run,WaitToken token,Object wake){}
}
