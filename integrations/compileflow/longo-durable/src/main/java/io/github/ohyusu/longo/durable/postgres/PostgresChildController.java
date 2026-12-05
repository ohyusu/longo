package io.github.ohyusu.longo.durable.postgres;

import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.*;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionCommands.receipt;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.durable.binding.*;
import io.github.ohyusu.longo.durable.child.*;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.protocol.*;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.protocol.decode.ChildWorkReader;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.durable.effect.DurableWaitObservation;
import com.alibaba.compileflow.durable.api.wait.WaitOutcome;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.Instant;
import java.util.*;

/** Original CF controller Effects over the existing Session participant and original receipt store. @hidden */
public final class PostgresChildController implements DurableChildControllerAuthority {
    private final PostgresDurableAgentProtocol protocol;
    private final PostgresSessionChildren children;
    private final SessionContractSettings settings;
    private final PostgresManagedRuntime runtime;
    private final Map<DurableAgentBindingDigest,DurableToolBinding> collectBindings;
    private final WakeVerifier wakes;

    /** Original Inbox verifier; sending occurs only in the existing controls traversal. */
    public interface WakeVerifier {
        void controller(Connection c,Origin origin,DurableWaitObservation metadata,Wake wake,DurableEffectContext effect)throws SQLException;
        void collect(Connection c,PreparedCollect prepared,DurableWaitObservation metadata,CollectWake wake,DurableEffectContext effect)throws SQLException;
    }
    public PostgresChildController(PostgresDurableAgentProtocol protocol,PostgresSessionChildren children,
            SessionContractSettings settings,PostgresManagedRuntime runtime,
            Map<DurableAgentBindingDigest,DurableToolBinding> collectBindings,WakeVerifier wakes) {
        this.protocol=Objects.requireNonNull(protocol);this.children=Objects.requireNonNull(children);
        this.settings=Objects.requireNonNull(settings);this.runtime=Objects.requireNonNull(runtime);
        this.collectBindings=Map.copyOf(collectBindings);this.wakes=Objects.requireNonNull(wakes);
    }

    @Override public Selection load(Origin origin,String controllerFrameRef,DurableEffectContext effect) {
        nativeEffect(origin,effect);
        return protocol.transaction(c->{
            var locked=children.lockOrigin(c,origin);var evidence=evidence(c,locked);var documents=new EvidenceDocuments(evidence);
            var old=evidence.receipt(origin.runId(),effect.effectId(),"child-load",controllerFrameRef);
            if(old.isPresent())return documents.read(old.orElseThrow(),Selection.class);
            var frame=documents.read(controllerFrameRef,DurableChildFrame.class);
            if(!frame.origin().equals(origin)||frame.route()!=DurableChildFrame.Route.LOAD)throw integrity();
            children.requireParentCurrent(c,locked,TrustedOwner.Action.READ);
            List<Row> rows=works(c,locked);Row ready=null;WorkAction action=null;
            for(var row:rows) {
                if(row.text("settlement_ref")!=null||row.text("delivery_ref")!=null||row.text("closure_ref")!=null||row.text("cancel_evidence_ref")!=null)continue;
                if("ACCEPTED".equals(row.text("state"))){ready=row;action=WorkAction.DISPATCH;break;}
                if(terminal(c,row)){ready=row;action=WorkAction.OBSERVE;break;}
            }
            Selection selected;
            if(ready!=null)selected=new Selection(SelectionKind.WORK,work(locked,ready,action),null);
            else if(Boolean.TRUE.equals(locked.turn().value("child_admission_closed"))
                    &&rows.stream().allMatch(r->r.text("delivery_ref")!=null||r.text("settlement_ref")!=null||r.text("closure_ref")!=null||r.text("cancel_evidence_ref")!=null)) {
                selected=new Selection(SelectionKind.CLOSED,null,documents.save(new Closure(1,origin,
                        locked.turn().number("child_work_revision"),now(c))));
            }else if(!now(c).isBefore(origin.deadline())) {
                // A deadline closes this controller occurrence; unresolved work remains required work.
                selected=new Selection(SelectionKind.CLOSED,null,documents.save(new Closure(1,origin,
                        locked.turn().number("child_work_revision"),now(c))));
            }else selected=new Selection(SelectionKind.WAIT,null,null);
            evidence.confirm(origin.runId(),effect.effectId(),"child-load",controllerFrameRef,documents.save(selected));
            return selected;
        });
    }

    @Override public Observation dispatch(Origin origin,Work work,DurableEffectContext effect) {
        nativeEffect(origin,effect);
        if(work.action()==WorkAction.DISPATCH) {
            var disposed=children.dispatchDisposition(origin,work,effect,true);
            if(disposed.isPresent())return disposed.orElseThrow();
        }
        // No parent or target SQL lock is held while the original Managed execution gate is entered.
        try {
            DurableAgentFrame foreground=foreground(origin);
            runtime.beforeNewExternalInvocation(foreground,effect);
            if(work.action()==WorkAction.DISPATCH)return children.dispatch(origin,children.prepareDispatch(work),effect);
            if(work.action()!=WorkAction.OBSERVE)throw unsupported();
            return protocol.transaction(c->observe(c,origin,work,effect));
        } catch(RuntimeException failure) {
            // SETTLE or an automatic closure can win between the first read and the physical gate/T2.
            if(work.action()==WorkAction.DISPATCH)try {
                var disposed=children.dispatchDisposition(origin,work,effect,true);
                if(disposed.isPresent())return disposed.orElseThrow();
            } catch(RuntimeException recheck) {failure.addSuppressed(recheck);}
            throw failure;
        }
    }

    @Override public Optional<Observation> recover(Origin origin,Work work,DurableEffectContext effect) {
        nativeEffect(origin,effect);
        if(work.action()==WorkAction.DISPATCH) {
            var disposed=children.dispatchDisposition(origin,work,effect,false);
            if(disposed.isPresent())return disposed;
        }
        runtime.beforeExternalInvocation(foreground(origin),effect);
        if(work.action()==WorkAction.DISPATCH)return children.recoverDispatch(origin,work,effect);
        return protocol.transaction(c->{var locked=children.lockOrigin(c,origin);var evidence=evidence(c,locked);
            return evidence.receipt(origin.runId(),effect.effectId(),"pg-child-observe",work.requestRef())
                    .map(ref->new EvidenceDocuments(evidence).read(ref,Observation.class));});
    }

    private Observation observe(Connection c,Origin origin,Work work,DurableEffectContext effect)throws SQLException {
        var locked=children.lockOrigin(c,origin);var evidence=evidence(c,locked);var documents=new EvidenceDocuments(evidence);
        var old=evidence.receipt(origin.runId(),effect.effectId(),"pg-child-observe",work.requestRef());
        if(old.isPresent())return documents.read(old.orElseThrow(),Observation.class);
        children.requireParentCurrent(c,locked,TrustedOwner.Action.READ);
        var row=requireWork(c,locked,work);
        String disposed=disposition(row);
        if(disposed!=null) {
            var observation=new Observation(Disposition.FAILED,disposed,null,now(c));
            evidence.confirm(origin.runId(),effect.effectId(),"pg-child-observe",work.requestRef(),documents.save(observation));return observation;
        }
        var target=children.targetFor(c,work);
        var child=childTurn(c,row);var delivery=PostgresChildDelivery.read(c,target,child).orElseThrow(PostgresChildController::integrity);
        // Parent first, then child head/Turn, then work. Child projection never acquires the parent lock.
        row=one(c,"SELECT * FROM cfa_durable_child_work WHERE scope_id=? AND work_command_id=? FOR UPDATE",protocol.scope(),work.workCommand().commandId());
        if(row.text("delivery_ref")!=null)throw integrity();
        byte[] bytes=InternalMaterialCodec.encode(ChildWorkCodec.delivery(delivery),4_194_304).bytes();
        String ref=PostgresSessionMaterials.retain(c,settings,locked.parent().sessionRef().scope(),"COMMAND",work.workCommand().commandId(),"cfa.pg-child-delivery/1",bytes).substring(7);
        var observation=new Observation(Disposition.DELIVERED,ref,ref,now(c));
        if(update(c,"UPDATE cfa_durable_child_work SET delivery_ref=?,delivery_effect_id=? WHERE scope_id=? AND work_command_id=? AND delivery_ref IS NULL",ref,effect.effectId(),protocol.scope(),work.workCommand().commandId())!=1)throw integrity();
        bump(c,locked,"CHILD_DELIVERED",bytes);
        evidence.confirm(origin.runId(),effect.effectId(),"pg-child-observe",work.requestRef(),documents.save(observation));
        return observation;
    }

    @Override public void record(Origin origin,Work work,String workEffectId,String observationRef,DurableEffectContext effect) {
        nativeEffect(origin,effect);
        protocol.transaction(c->{var locked=children.lockOrigin(c,origin);var evidence=evidence(c,locked);var documents=new EvidenceDocuments(evidence);
            var original=documents.read(observationRef,DurableChildProcessActions.WorkObservation.class);
            if(!original.origin().equals(origin)||!original.work().equals(work)||!original.workEffectId().equals(workEffectId)
                    ||!evidence.receipt(origin.runId(),workEffectId,"child-work",original.controllerFrameRef()).filter(observationRef::equals).isPresent())throw integrity();
            requireWork(c,locked,work);
            evidence.confirm(origin.runId(),effect.effectId(),"pg-child-record",observationRef,observationRef);return null;});
    }
    @Override public void wakeAccepted(Origin origin,DurableWaitObservation metadata,Wake wake,DurableEffectContext effect) {
        nativeEffect(origin,effect);protocol.transaction(c->{wakes.controller(c,origin,metadata,wake,effect);return null;});
    }

    @Override public CollectChoice prepareCollect(DurableAgentContinuation input,DurableAgentFrame frame,DurableEffectContext effect) {
        if(!input.runId().equals(frame.agentRunId()))throw integrity();
        Origin origin=origin(input.runId());nativeEffect(origin,effect);
        return protocol.transaction(c->{var locked=children.lockOrigin(c,origin);var evidence=evidence(c,locked);var documents=new EvidenceDocuments(evidence);
            var old=evidence.receipt(input.runId(),effect.effectId(),"child-collect-prepare",input.frameRef());
            if(old.isPresent())return documents.read(old.orElseThrow(),CollectChoice.class);
            if(!documents.read(input.frameRef(),DurableAgentFrame.class).equals(frame))throw integrity();
            DurableToolBinding binding=trustedBinding(frame);CollectChoice choice;
            if(binding==null)choice=new CollectChoice(null);
            else {
                children.requireParentCurrent(c,locked,TrustedOwner.Action.SUBMIT_CHILD);
                children.requireParentExecution(c,locked,now(c));
                var call=AgentObservationCodec.decodeToolCall(frame.currentToolCall());var requested=ChildWorkReader.toolCollect(call.input().raw());
                Row row=one(c,"SELECT * FROM cfa_durable_child_work WHERE scope_id=? AND session_id=? AND parent_turn_id=? AND work_command_id=?",
                        protocol.scope(),locked.parent().sessionRef().sessionId(),locked.parent().turnId(),requested.workCommand().commandId());
                Work work=work(locked,row,WorkAction.OBSERVE);
                if(!work.workCommand().equals(requested.workCommand())||work.goalRevision()!=requested.goalRevision()||disposition(row)!=null)throw integrity();
                children.targetFor(c,work).owner.require(TrustedOwner.Action.READ);
                Instant deadline=work.deadline().isBefore(effect.deadline())?work.deadline():effect.deadline();
                if(deadline.isAfter(origin.deadline()))deadline=origin.deadline();
                deadline=deadline.truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
                var request=new CollectRequest(1,origin,work,input.frameRef(),effect.effectId(),call.id().value(),frame.bindingDigest(),
                        binding.implementationDigest(),DurableBindingIdentities.toolContract(binding.tool().tool()));
                String requestRef=documents.save(request);
                choice=new CollectChoice(new PreparedCollect(1,input.runId(),input.frameRef(),effect.effectId(),requestRef,deadline));
            }
            evidence.confirm(input.runId(),effect.effectId(),"child-collect-prepare",input.frameRef(),documents.save(choice));return choice;
        });
    }

    @Override public Collected acceptCollect(PreparedCollect prepared,DurableWaitObservation metadata,CollectWake wake,DurableEffectContext effect) {
        Origin origin=origin(prepared.runId());nativeEffect(origin,effect);
        return protocol.transaction(c->{var locked=children.lockOrigin(c,origin);var evidence=evidence(c,locked);var documents=new EvidenceDocuments(evidence);
            var old=evidence.receipt(prepared.runId(),effect.effectId(),"pg-child-collect",prepared.requestRef());
            if(old.isPresent()){var saved=documents.read(old.orElseThrow(),CollectedValue.class);return saved.value();}
            CollectRequest request=collectRequest(documents,evidence,prepared);
            wakes.collect(c,prepared,metadata,wake,effect);
            children.requireParentCurrent(c,locked,TrustedOwner.Action.READ);
            var row=requireWork(c,locked,request.work());
            Collected selected;
            String disposition=disposition(row);
            if(disposition!=null)selected=new Collected(ToolResult.terminalFailure("CHILD_WORK_NOT_ADOPTED","Original required child work has a retained failure disposition"),disposition,metadata.observedAt());
            else {
                // The Wait records why scheduling resumed. Eligibility belongs to the original
                // committed parent observation, even when its notification arrived after the deadline.
                Observation observation=deliveryObservation(documents,evidence,request,row);
                if(observation!=null&&observation.observedAt().isBefore(prepared.deadline())) {
                    children.requireParentCurrent(c,locked,TrustedOwner.Action.SUBMIT_CHILD);
                    children.targetFor(c,request.work()).owner.require(TrustedOwner.Action.READ);
                    byte[] bytes=PostgresSessionMaterials.read(c,settings,"sha256:"+observation.deliveryRef(),"cfa.pg-child-delivery/1");
                    var delivery=PostgresChildDelivery.decode(bytes);
                    if(!delivery.source().turn().turnRef().equals(childTurn(c,row)))throw integrity();
                    Map<String,Object> payload=new LinkedHashMap<>(ChildWorkCodec.delivery(delivery));
                    payload.put("workCommand",ChildWorkCodec.command(request.work().workCommand()));payload.put("goalRevision",Long.toString(request.work().goalRevision()));
                    selected=new Collected(ToolResult.successStructured(delivery.text(),
                            new String(InternalMaterialCodec.encode(payload,4_194_304).bytes(),StandardCharsets.UTF_8)),observation.deliveryRef(),metadata.observedAt());
                }else {
                    // Database wall-clock observations may regress between delivery and wake.
                    // A known late delivery expires even if the native Wait completed after that regression.
                    if(observation==null&&metadata.outcome()!=WaitOutcome.TIMED_OUT)throw integrity();
                    String proof=documents.save(new CollectExpiry(1,prepared,metadata.observedAt()));
                    selected=new Collected(ToolResult.terminalFailure("CHILD_SOURCE_UNAVAILABLE","Original child collection deadline expired; explicit failure settlement is required"),proof,metadata.observedAt());
                }
            }
            evidence.confirm(prepared.runId(),effect.effectId(),"pg-child-collect",prepared.requestRef(),documents.save(CollectedValue.of(selected)));
            return selected;
        });
    }

    private Observation deliveryObservation(EvidenceDocuments documents,PostgresContextEvidence evidence,CollectRequest request,Row row) {
        String deliveryRef=row.text("delivery_ref"),effectId=row.text("delivery_effect_id");
        if((deliveryRef==null)!=(effectId==null))throw integrity();
        if(deliveryRef==null)return null;
        String receipt=evidence.receipt(request.origin().runId(),effectId,"pg-child-observe",request.work().requestRef())
                .orElseThrow(PostgresChildController::integrity);
        Observation observation=documents.read(receipt,Observation.class);
        if(observation.disposition()!=Disposition.DELIVERED||!deliveryRef.equals(observation.evidenceRef())
                ||!deliveryRef.equals(observation.deliveryRef()))throw integrity();
        return observation;
    }

    static String disposition(Row row){for(String field:List.of("settlement_ref","closure_ref","cancel_evidence_ref")){String ref=row.text(field);if(ref!=null)return ref;}return null;}
    CollectRequest collectRequest(EvidenceDocuments documents,PostgresContextEvidence evidence,PreparedCollect prepared) {
        var request=documents.read(prepared.requestRef(),CollectRequest.class);
        if(!request.origin().runId().equals(prepared.runId())||!request.inputFrameRef().equals(prepared.inputFrameRef())
                ||!request.toolEffectId().equals(prepared.toolEffectId())||prepared.deadline().isAfter(request.work().deadline()))throw integrity();
        var choice=documents.read(evidence.receipt(prepared.runId(),prepared.toolEffectId(),"child-collect-prepare",prepared.inputFrameRef()).orElseThrow(PostgresChildController::integrity),CollectChoice.class);
        if(!prepared.equals(choice.prepared()))throw integrity();return request;
    }
    private DurableToolBinding trustedBinding(DurableAgentFrame frame) {
        var digest=new DurableAgentBindingDigest(frame.bindingDigest());var expected=collectBindings.get(digest);
        if(expected==null)return null;
        var call=AgentObservationCodec.decodeToolCall(frame.currentToolCall());
        if(!expected.toolName().equals(call.toolName()))return null;
        var deployment=runtime.assembly().deployments().resolve(digest).orElseThrow(PostgresChildController::integrity);
        var actual=deployment.tools().stream().filter(v->v.toolName().equals(call.toolName())).findFirst().orElseThrow(PostgresChildController::integrity);
        if(actual!=expected||!actual.implementationDigest().equals(expected.implementationDigest())
                ||!DurableBindingIdentities.toolContract(actual.tool().tool()).equals(DurableBindingIdentities.toolContract(expected.tool().tool())))throw integrity();
        return actual;
    }
    Origin origin(String run){return protocol.transaction(c->{var a=one(c,"SELECT a.child_origin_ref,a.turn_id,h.command_scope_ref FROM cfa_durable_admission a JOIN cfa_durable_session_head h USING(scope_id,session_id) WHERE a.scope_id=? AND a.run_id=?",protocol.scope(),UUID.fromString(run));
        if(a.text("child_origin_ref")==null)throw unsupported();return new EvidenceDocuments(new PostgresContextEvidence(c,settings,a.text("command_scope_ref"),"TURN",a.text("turn_id"))).read(a.text("child_origin_ref"),Origin.class);});}
    private DurableAgentFrame foreground(Origin origin){return protocol.transaction(c->{var locked=children.lockOrigin(c,origin);return new EvidenceDocuments(evidence(c,locked)).read(origin.foregroundFrameRef(),DurableAgentFrame.class);});}
    PostgresContextEvidence evidence(Connection c,PostgresSessionChildren.LockedOrigin locked)throws SQLException{return new PostgresContextEvidence(c,settings,locked.parent().sessionRef().scope(),"TURN",locked.parent().turnId());}
    List<Row> works(Connection c,PostgresSessionChildren.LockedOrigin locked)throws SQLException{return rows(c,"SELECT * FROM cfa_durable_child_work WHERE scope_id=? AND session_id=? AND parent_turn_id=? ORDER BY admitted_revision,work_command_id",protocol.scope(),locked.parent().sessionRef().sessionId(),locked.parent().turnId());}
    Row requireWork(Connection c,PostgresSessionChildren.LockedOrigin locked,Work selected)throws SQLException {
        Row row=one(c,"SELECT * FROM cfa_durable_child_work WHERE scope_id=? AND session_id=? AND parent_turn_id=? AND work_command_id=?",protocol.scope(),locked.parent().sessionRef().sessionId(),locked.parent().turnId(),selected.workCommand().commandId());
        if(!work(locked,row,selected.action()).equals(selected))throw integrity();return row;
    }
    Work work(PostgresSessionChildren.LockedOrigin locked,Row row,WorkAction action){return new Work(CommandRef.of(locked.parent().sessionRef().scope(),row.text("work_command_id")),CommandRef.of(locked.parent().sessionRef().scope(),row.text("link_command_id")),row.number("goal_revision"),row.text("request_ref"),row.instant("deadline"),action);}
    boolean terminal(Connection c,Row work)throws SQLException {
        if(work.text("child_submit_command_id")==null)return false;
        var target=childTurn(c,work);var row=one(c,"SELECT state FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=?",protocol.scope(),target.sessionRef().sessionId(),target.turnId());
        return "TERMINAL".equals(row.text("state"));
    }
    TurnRef childTurn(Connection c,Row work)throws SQLException {
        var submit=receipt(one(c,"SELECT * FROM cfa_durable_command WHERE scope_id=? AND command_id=?",protocol.scope(),work.text("child_submit_command_id")));
        if(!(submit.result() instanceof CommandReceipt.TurnAccepted accepted))throw integrity();return accepted.turnRef();
    }
    private void bump(Connection c,PostgresSessionChildren.LockedOrigin locked,String kind,byte[] bytes)throws SQLException {
        long revision=locked.head().number("revision")+1;
        update(c,"UPDATE cfa_durable_session_head SET revision=? WHERE scope_id=? AND session_id=?",revision,protocol.scope(),locked.parent().sessionRef().sessionId());
        update(c,"UPDATE cfa_durable_submission SET child_work_revision=child_work_revision+1 WHERE scope_id=? AND session_id=? AND turn_id=?",protocol.scope(),locked.parent().sessionRef().sessionId(),locked.parent().turnId());
        update(c,"INSERT INTO cfa_durable_session_revision_fact(scope_id,session_id,revision,kind,fact_bytes,fact_digest) VALUES(?,?,?,?,?,?)",protocol.scope(),locked.parent().sessionRef().sessionId(),revision,kind,bytes,io.github.ohyusu.longo.durable.evidence.EvidenceDigests.sha256(bytes));
    }
    static void nativeEffect(Origin origin,DurableEffectContext effect){var actual=effect.invocationAuthority().orElseThrow(PostgresChildController::integrity);if(EffectInvocation.current().orElse(null)!=actual||!origin.runId().equals(actual.runId())||!effect.effectId().equals(actual.effectId()))throw integrity();}
    static List<Row> rows(Connection c,String sql,Object... args)throws SQLException {try(var q=c.prepareStatement(sql)){q.setQueryTimeout(10);for(int i=0;i<args.length;i++)q.setObject(i+1,args[i]);try(var r=q.executeQuery()){List<Row> rows=new ArrayList<>();while(r.next()){Map<String,Object> values=new HashMap<>();for(int i=1;i<=r.getMetaData().getColumnCount();i++)values.put(r.getMetaData().getColumnLabel(i),r.getObject(i));rows.add(new Row(values));}return rows;}}}
    @SuppressWarnings("unchecked") static Map<String,Object> readMap(byte[] bytes){return new tools.jackson.databind.json.JsonMapper().readValue(bytes,Map.class);}
    static SessionAuthorityException integrity(){return new SessionAuthorityException(SessionAuthorityException.Reason.INTEGRITY_FAILURE);}
    static SessionAuthorityException unsupported(){return new SessionAuthorityException(SessionAuthorityException.Reason.UNSUPPORTED);}
    record Closure(int schemaVersion,Origin origin,long workRevision,Instant at){}
    record CollectRequest(int schemaVersion,Origin origin,Work work,String inputFrameRef,String toolEffectId,String callId,String bindingDigest,String implementationDigest,String toolContractRef){}
    record CollectExpiry(int schemaVersion,PreparedCollect prepared,Instant observedAt){}
    record CollectedValue(Map<String,Object> result,String deliveryCutRef,Instant observedAt) {
        static CollectedValue of(Collected value){return new CollectedValue(AgentObservationCodec.encodeToolResult(value.result()),value.deliveryCutRef(),value.observedAt());}
        Collected value(){return new Collected(AgentObservationCodec.decodeToolResult(result),deliveryCutRef,observedAt);}
    }
}
