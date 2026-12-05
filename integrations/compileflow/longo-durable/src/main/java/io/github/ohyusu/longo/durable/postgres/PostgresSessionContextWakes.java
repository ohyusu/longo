package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.effect.DurableWaitObservation;
import com.alibaba.compileflow.durable.api.wait.WaitOutcome;

import com.alibaba.compileflow.engine.ProcessRef;
import io.github.ohyusu.longo.durable.runtime.DurableManagedProcess;
import io.github.ohyusu.longo.durable.context.*;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority.*;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.session.*;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.wait.WaitToken;
import com.alibaba.compileflow.durable.spi.outbox.DurableOutboxSink.OutboundEvent;
import java.sql.*;
import java.time.Instant;
import java.util.*;

/** Original encrypted Inbox delivery participant; it creates neither an execution nor a scheduler. */
final class PostgresSessionContextWakes {
    private final PostgresDurableAgentApplication application;
    private final PostgresDurableAgentProtocol protocol;
    private final SessionContractSettings settings;
    // Only traversal position; the immutable original Inbox row owns every delivery fact.
    private UUID cursor;

    PostgresSessionContextWakes(PostgresDurableAgentApplication application, PostgresDurableAgentProtocol protocol,
            SessionContractSettings settings) {
        this.application=Objects.requireNonNull(application); this.protocol=Objects.requireNonNull(protocol);
        this.settings=Objects.requireNonNull(settings);
    }

    static boolean accepts(OutboundEvent event) {
        return "WAIT_COMMITTED".equals(event.eventType())
                && ProcessRef.DEFAULT_NAMESPACE.equals(event.namespace())
                && DurableManagedProcess.DEFINITION.code().equals(event.processCode())
                && DurableManagedProcess.CONTEXT_WAIT_NODE.equals(event.payload().get("elementId"));
    }

    void receive(OutboundEvent event) {
        if (!accepts(event)) throw integrity();
        protocol.transaction(c -> {
            Bound bound=lockRun(c,event.runId().value());
            requireEventProcess(event,bound);
            var documents=documents(c,bound);
            Origin origin=documents.read(bound.admission.text("context_origin_ref"),Origin.class);
            Source source=source(event,origin,documents);
            if(!prepared(c,bound,origin,source.requestId()).equals(source.frameRef()))throw integrity();
            application.inbox().persist(c,event);
            Row old=one(c,"SELECT * FROM cfa_durable_inbox WHERE tenant=? AND event_id=? FOR UPDATE",namespace(),event.eventId());
            if(old.text("context_frame_ref")!=null) {
                verifySource(old,event,origin,documents);return null;
            }
            if(old.text("scope_id")!=null)throw integrity();
            update(c,"UPDATE cfa_durable_inbox SET context_scope_id=?,context_session_id=?,context_turn_id=?,"
                    +"context_run_id=?,context_wait_id=?,context_occurrence_sequence=?,context_frame_ref=?,context_deadline=?,context_request_id=? "
                    +"WHERE tenant=? AND event_id=? AND context_frame_ref IS NULL",
                    protocol.scope(),bound.admission.text("session_id"),bound.admission.text("turn_id"),UUID.fromString(origin.runId()),
                    event.occurrenceId(),source.sequence(),source.frameRef(),origin.deadline(),source.requestId(),namespace(),event.eventId());
            var retained=evidence(c,bound).receipt(origin.runId(),source.requestId(),"context-wait",source.frameRef());
            if(retained.isPresent())close(c,namespace(),event.eventId(),documents.read(retained.orElseThrow(),DurableContextProcessActions.WakeObservation.class).waitObservation());
            return null;
        });
    }

    /** Called by the existing controls recovery traversal; all CF calls occur outside SQL locks. */
    synchronized void deliver(int limit) {
        if(limit<1||limit>256)throw new IllegalArgumentException("Bounded Context wake traversal required");
        List<UUID> ids=discover(limit,cursor);
        if(ids.isEmpty()&&cursor!=null){cursor=null;ids=discover(limit,null);}
        RuntimeException first=null;
        for(UUID id:ids) {
            cursor=id;
            try {
                Delivery selected=protocol.transaction(c->select(c,id));
                if(selected==null)continue;
                try {application.completeContextWake(selected.run(),selected.token(),selected.wake());}
                catch(RuntimeException uncertain) {
                    // Missing/consumed token and a lost ACK are not proof of adoption. The original
                    // wake action verifies the prepared request and committed outcome and closes the Inbox row in its transaction.
                }
            } catch(RuntimeException failure){if(first==null)first=failure;}
        }
        if(first!=null)throw first;
    }

    private List<UUID> discover(int limit,UUID after) {
        return protocol.transaction(c->{
            List<UUID> ids=new ArrayList<>();
            try(var q=c.prepareStatement("SELECT event_id FROM cfa_durable_inbox i WHERE tenant=? AND context_scope_id=? "
                    +"AND context_frame_ref IS NOT NULL AND NOT resolved "+(after==null?"":"AND event_id>? ")
                    +"AND "+application.executionRouting().sessionPredicate("i.context_scope_id","i.context_session_id")
                    +" ORDER BY event_id LIMIT ?")) {
                bind(q,namespace(),protocol.scope());int next=3;if(after!=null)q.setObject(next++,after);
                next=application.executionRouting().bind(q,next);q.setInt(next,limit);
                try(var r=q.executeQuery()){while(r.next())ids.add(r.getObject(1,UUID.class));}
            }return List.copyOf(ids);
        });
    }

    private Delivery select(Connection c,UUID id)throws SQLException {
        Row located=one(c,"SELECT context_run_id FROM cfa_durable_inbox WHERE tenant=? AND event_id=?",namespace(),id);
        Bound bound=lockRun(c,located.uuid("context_run_id").toString());
        Row work=optional(c,"SELECT prepare_command_id,request_ref FROM cfa_durable_context_work WHERE scope_id=? "
                +"AND session_id=? AND origin_run_id=? AND execution='QUEUED' ORDER BY accepted_at,prepare_command_id LIMIT 1 FOR UPDATE",
                protocol.scope(),bound.admission.text("session_id"),located.uuid("context_run_id"));
        Row inbox=one(c,"SELECT * FROM cfa_durable_inbox WHERE tenant=? AND event_id=? FOR UPDATE",namespace(),id);
        if(inbox.bool("resolved"))return null;
        var documents=documents(c,bound);Origin origin=documents.read(bound.admission.text("context_origin_ref"),Origin.class);
        OutboundEvent original=application.inbox().read(c,id);requireEventProcess(original,bound);verifySource(inbox,original,origin,documents);
        // Immutable native closure is sufficient to stop delivery, but never becomes a wake ACK.
        if(bound.admission.value("released_at")!=null) {
            update(c,"UPDATE cfa_durable_inbox SET resolved=true,context_terminal_ref=? WHERE tenant=? AND event_id=?",
                    bound.admission.text("release_barrier_ref"),namespace(),id);return null;
        }
        if(inbox.text("context_wake_result_ref")!=null) {
            Wake wake=documents.read(inbox.text("context_wake_result_ref"),Wake.class);
            verifyWake(inbox,origin,wake);return delivery(original,wake);
        }
        if(!PostgresSessionAuthority.now(c).isBefore(origin.deadline()))return null;
        String basis=work==null?bound.admission.text("publication_barrier_ref"):work.text("request_ref");
        if(basis==null)return null;
        String cause=documents.save(new Cause(1,origin.runId(),id.toString(),inbox.text("context_frame_ref"),
                work==null?"PUBLICATION_CLOSED":"PREPARE_ACCEPTED",basis));
        Wake wake=new Wake(1,origin.runId(),inbox.text("context_frame_ref"),cause,inbox.text("context_request_id"));
        String result=documents.save(wake);
        update(c,"UPDATE cfa_durable_inbox SET context_wake_ref=?,context_wake_result_ref=? WHERE tenant=? AND event_id=?",
                cause,result,namespace(),id);
        return delivery(original,wake);
    }

    /** Adopts the fixed Process outcome for the explicitly prepared business request. */
    void verify(Connection c,Origin origin,DurableWaitObservation observation,Wake wake,DurableEffectContext effect)throws SQLException {
        PostgresSessionContextOperations.nativeEffect(origin,effect);
        Bound bound=lockRun(c,origin.runId());var documents=documents(c,bound);var evidence=evidence(c,bound);
        String frameRef=prepared(c,bound,origin,observation.requestId());
        var retained=evidence.receipt(origin.runId(),observation.requestId(),"context-wait",frameRef);
        if(retained.isPresent()) {
            if(!documents.read(retained.orElseThrow(),DurableContextProcessActions.WakeObservation.class)
                    .equals(new DurableContextProcessActions.WakeObservation(observation,wake)))throw integrity();
            return;
        }
        Row inbox=optional(c,"SELECT * FROM cfa_durable_inbox WHERE tenant=? AND context_scope_id=? AND context_run_id=? "
                +"AND context_request_id=? FOR UPDATE",namespace(),protocol.scope(),UUID.fromString(origin.runId()),observation.requestId());
        if(observation.outcome()==WaitOutcome.TIMED_OUT) {
            if(wake!=null)throw integrity();
        } else {
            if(inbox==null||wake==null)throw integrity();
            OutboundEvent source=application.inbox().read(c,inbox.uuid("event_id"));
            requireEventProcess(source,bound);verifySource(inbox,source,origin,documents);
            verifyWake(inbox,origin,wake);
            if(!documents.read(inbox.text("context_wake_result_ref"),Wake.class).equals(wake))throw integrity();
        }
        // This request receipt also handles immediate expiry before WAIT_COMMITTED delivery.
        evidence.confirm(origin.runId(),observation.requestId(),"context-wait",frameRef,documents.save(new DurableContextProcessActions.WakeObservation(observation,wake)));
        if(inbox!=null)close(c,namespace(),inbox.uuid("event_id"),observation);
    }

    static void close(Connection c,String tenant,UUID eventId,DurableWaitObservation observation)throws SQLException {
        Row inbox=one(c,"SELECT * FROM cfa_durable_inbox WHERE tenant=? AND event_id=? FOR UPDATE",tenant,eventId);
        if(!observation.requestId().equals(inbox.text("context_request_id")))throw integrity();
        if(inbox.value("context_wake_observed_at")!=null) {
            if(!observation.observedAt().equals(inbox.instant("context_wake_observed_at"))
                    ||!observation.outcome().name().equals(inbox.text("context_wake_resolution")))throw integrity();
            return;
        }
        if(inbox.bool("resolved"))throw integrity();
        update(c,"UPDATE cfa_durable_inbox SET resolved=true,context_wake_observed_at=?,context_wake_resolution=? "
                +"WHERE tenant=? AND event_id=?",observation.observedAt(),observation.outcome().name(),tenant,eventId);
    }

    private String prepared(Connection c,Bound bound,Origin origin,String requestId)throws SQLException {
        var documents=documents(c,bound);var evidence=evidence(c,bound);
        Row request=one(c,"SELECT request_digest,result_digest FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND effect_id=? AND operation='context-load'",
                namespace(),origin.runId(),requestId);
        if(documents.read(request.text("result_digest"),Selection.class).kind()!=SelectionKind.WAIT)throw integrity();
        var input=documents.read(request.text("request_digest"),DurableContextFrame.class);
        if(!input.origin().equals(origin)||input.route()!=DurableContextFrame.Route.LOAD)throw integrity();
        var result=documents.read(evidence.receipt(origin.runId(),requestId,"context-load:result",request.text("request_digest")).orElseThrow(PostgresSessionContextWakes::integrity),DurableContextContinuation.class);
        var frame=documents.read(result.frameRef(),DurableContextFrame.class);
        if(!origin.runId().equals(result.runId())||!frame.origin().equals(origin)||frame.route()!=DurableContextFrame.Route.WAIT
                ||!requestId.equals(frame.waitRequestId())||!requestId.equals(result.waitRequestId()))throw integrity();
        return result.frameRef();
    }

    private PostgresContextEvidence evidence(Connection c,Bound bound)throws SQLException {
        return new PostgresContextEvidence(c,settings,bound.head.text("command_scope_ref"),"TURN",bound.admission.text("turn_id"));
    }

    private static void verifyWake(Row inbox,Origin origin,Wake wake) {
        if(inbox.text("context_wake_result_ref")==null||!origin.runId().equals(wake.runId())
                ||!inbox.text("context_frame_ref").equals(wake.controllerFrameRef())
                ||!Objects.equals(inbox.text("context_wake_ref"),wake.causeRef())
                ||!Objects.equals(inbox.text("context_request_id"),wake.waitRequestId()))throw integrity();
    }

    static Source source(OutboundEvent event,Origin origin,EvidenceDocuments documents) {
        if(!accepts(event)||!origin.runId().equals(event.runId().value())
                ||!origin.runId().equals(event.payload().get("runId"))
                ||!event.occurrenceId().toString().equals(event.payload().get("waitId")))throw integrity();
        if(!(event.payload().get("attributes") instanceof Map<?,?> attrs)
                ||!attrs.keySet().equals(Set.of("schema","runId","controllerFrameRef","deadline","waitRequestId"))
                ||!"cfa.context-controller-wait/1".equals(attrs.get("schema"))
                ||!origin.runId().equals(attrs.get("runId"))
                ||!origin.deadline().equals(Instant.parse(Objects.toString(attrs.get("deadline")))))throw integrity();
        String frameRef=Objects.toString(attrs.get("controllerFrameRef"));
        DurableContextFrame frame=documents.read(frameRef,DurableContextFrame.class);
        if(!frame.origin().equals(origin)||frame.route()!=DurableContextFrame.Route.WAIT
                ||!frame.waitRequestId().equals(Objects.toString(attrs.get("waitRequestId"))))throw integrity();
        long sequence;
        try {sequence=Long.parseLong(Objects.toString(event.payload().get("occurrenceSequence")));}
        catch(NumberFormatException malformed){throw integrity();}
        if(sequence<1||!(event.payload().get("waitToken") instanceof String token)||token.isBlank())throw integrity();
        return new Source(frameRef,frame.waitRequestId(),sequence);
    }

    private static void verifySource(Row row,OutboundEvent event,Origin origin,EvidenceDocuments documents) {
        Source source=source(event,origin,documents);
        if(!row.uuid("context_run_id").toString().equals(origin.runId())
                ||!row.uuid("context_wait_id").equals(event.occurrenceId())
                ||row.number("context_occurrence_sequence")!=source.sequence()
                ||!row.text("context_request_id").equals(source.requestId())
                ||!row.text("context_frame_ref").equals(source.frameRef())
                ||!row.instant("context_deadline").equals(origin.deadline()))throw integrity();
    }

    private Bound lockRun(Connection c,String run)throws SQLException {
        Row located=one(c,"SELECT session_id FROM cfa_durable_admission WHERE scope_id=? AND run_id=?",protocol.scope(),UUID.fromString(run));
        Row head=one(c,"SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=? FOR NO KEY UPDATE",protocol.scope(),located.text("session_id"));
        one(c,"SELECT turn_id FROM cfa_durable_submission WHERE scope_id=? AND run_id=? FOR UPDATE",protocol.scope(),UUID.fromString(run));
        Row admission=one(c,"SELECT * FROM cfa_durable_admission WHERE scope_id=? AND run_id=? FOR UPDATE",protocol.scope(),UUID.fromString(run));
        if(admission.text("context_origin_ref")==null||head.number("max_context_preparations")==0)throw integrity();
        Row process=one(c,"SELECT p.process_code,p.model_type,p.definition_bytes FROM cf_durable_run r JOIN cf_durable_process p ON p.process_id=r.process_id WHERE r.run_id=?",UUID.fromString(run));
        PostgresSessionContextOperations.requireControllerProcess(process.text("process_code"),process.text("model_type"),(byte[])process.value("definition_bytes"));
        return new Bound(head,admission,process.text("process_code"));
    }
    private EvidenceDocuments documents(Connection c,Bound bound)throws SQLException {
        return new EvidenceDocuments(new PostgresContextEvidence(c,settings,bound.head.text("command_scope_ref"),"TURN",bound.admission.text("turn_id")));
    }
    private Delivery delivery(OutboundEvent event,Wake wake) {
        return new Delivery(event.runId(),new WaitToken(event.payload().get("waitToken").toString()),wake);
    }
    private String namespace(){return settings.storageNamespaceRef();}
    record Cause(int schemaVersion,String runId,String eventId,String controllerFrameRef,String kind,String basisRef) {}
    record Source(String frameRef,String requestId,long sequence) {}
    private record Delivery(ProcessRunId run,WaitToken token,Wake wake) {}
    private static void requireEventProcess(OutboundEvent event,Bound bound){if(!bound.processCode().equals(event.processCode()))throw integrity();}
    private record Bound(Row head,Row admission,String processCode) {}
    private record Row(Map<String,Object> values) {
        Object value(String key){return values.get(key);} String text(String key){return (String)value(key);}
        UUID uuid(String key){return (UUID)value(key);} long number(String key){return ((Number)value(key)).longValue();}
        boolean bool(String key){return Boolean.TRUE.equals(value(key));}
        Instant instant(String key){Object v=value(key);return v==null?null:((Timestamp)v).toInstant();}
    }
    private static Row one(Connection c,String sql,Object... args)throws SQLException {
        Row row=optional(c,sql,args);if(row==null)throw integrity();return row;
    }
    private static Row optional(Connection c,String sql,Object... args)throws SQLException {
        try(var q=c.prepareStatement(sql)){bind(q,args);try(var r=q.executeQuery()) {
            if(!r.next())return null;Map<String,Object> values=new HashMap<>();
            for(int i=1;i<=r.getMetaData().getColumnCount();i++)values.put(r.getMetaData().getColumnLabel(i),r.getObject(i));
            if(r.next())throw integrity();return new Row(values);
        }}
    }
    private static void bind(PreparedStatement q,Object... args)throws SQLException {
        q.setQueryTimeout(10);for(int i=0;i<args.length;i++)q.setObject(i+1,args[i] instanceof Instant t?Timestamp.from(t):args[i]);
    }
    private static void update(Connection c,String sql,Object... args)throws SQLException {
        try(var q=c.prepareStatement(sql)){bind(q,args);if(q.executeUpdate()!=1)throw integrity();}
    }
    private static SessionAuthorityException integrity(){return new SessionAuthorityException(SessionAuthorityException.Reason.INTEGRITY_FAILURE);}
}
