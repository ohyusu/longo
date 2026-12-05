package io.github.ohyusu.longo.durable.postgres;

import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.*;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionCommands.digest;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionCommands.receipt;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.durable.runtime.DurableManagedProcess;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException.Reason;
import io.github.ohyusu.longo.protocol.decode.*;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.sql.*;
import java.time.Instant;
import java.util.*;

/** Original Session transaction participant. It owns no scheduler, Run or replacement command ledger. @hidden */
public final class PostgresSessionChildren {
    @FunctionalInterface
    public interface ChildAuthorization {
        ChildAuthorization DENY = (actor,owner,action) -> false;
        boolean permits(CommandIntentInput.IntentActor actor, String ownerBindingRef, TrustedOwner.Action action);
    }
    private final PostgresSessionAuthority authority;
    private final PostgresDurableAgentProtocol protocol;
    private final SessionContractSettings settings;
    private final Map<ChildTargetRef,PostgresChildTarget> targets;
    private final ChildAuthorization authorization;
    private final PostgresChildSelections selections;
    private final PostgresChildLifecycle lifecycle;

    PostgresSessionChildren(PostgresSessionAuthority authority, PostgresDurableAgentProtocol protocol,
            SessionContractSettings settings, List<PostgresChildTarget> targets, ChildAuthorization authorization) {
        this.authority=Objects.requireNonNull(authority);this.protocol=Objects.requireNonNull(protocol);
        this.settings=Objects.requireNonNull(settings);this.authorization=Objects.requireNonNull(authorization);
        var values=new LinkedHashMap<ChildTargetRef,PostgresChildTarget>();
        if(targets.isEmpty()||targets.size()>64)throw new IllegalArgumentException("Child target bound");
        for(var target:targets) {
            if(!authority.sameChildSource(target.authority)||target.authority==authority)
                throw new IllegalArgumentException("Child target must use the same actual transaction source and independent authority");
            if(values.putIfAbsent(target.ref(),target)!=null)throw new IllegalArgumentException("Duplicate child target");
        }
        this.targets=Map.copyOf(values);
        this.selections=new PostgresChildSelections(protocol,settings,this);
        this.lifecycle=new PostgresChildLifecycle(authority,protocol,settings);
    }

    PostgresChildSelections selections(){return selections;}
    PostgresChildLifecycle lifecycle(){return lifecycle;}

    /** Caller owns the original parent head and original-key lookup. No target command is sent here. */
    CommandReceipt accept(Connection c,TrustedOwner owner,String key,CommandIntentInput.SubmitChild input,
            CanonicalMaterial intent,EffectiveProfile profile,Instant at) throws SQLException {
        transaction(c); owner.require(TrustedOwner.Action.READ);owner.require(TrustedOwner.Action.SUBMIT_CHILD);
        if(!owner.actor().equals(input.actor())||!intent.digest().equals(CommandIntentCodec.encode(input).digest()))throw fail(Reason.INTEGRITY_FAILURE);
        TurnRef parent=input.target();Row head=lockHead(c,parent.sessionRef(),owner);
        Row turn=lockTurn(c,parent);requireAdmission(head,turn,at);
        if(profile.value().limits().session().maxChildGoals()==0||!profile.digest().substring(7).equals(head.text("profile_ref")))throw fail(Reason.UNSUPPORTED);
        if(input.request().submission().memory().isPresent()||input.request().submission().context().isPresent())throw fail(Reason.UNSUPPORTED);
        if(!rows(c,"SELECT 1 FROM cfa_durable_child_link WHERE scope_id=? AND child_session_id=?",protocol.scope(),parent.sessionRef().sessionId()).isEmpty())throw fail(Reason.UNSUPPORTED);
        authority.requireChildSources(c,parent.sessionRef(),parent);
        boolean create=input.request().destination() instanceof ChildDestination.NewSession;
        if(head.number("child_goal_count")>=head.number("max_child_goals")
                ||create&&head.number("child_session_count")>=head.number("max_child_sessions")
                ||head.number("accepted_command_count")>=head.number("max_logical_commands")
                ||intent.byteLength()>head.number("max_input_bytes_per_command")
                ||intent.byteLength()>head.number("max_retained_input_bytes")-head.number("retained_input_bytes"))throw fail(Reason.CAPACITY_EXCEEDED);
        String command=UUID.randomUUID().toString();String link;long goal;PostgresChildTarget target;
        String createKey,configurationKey;
        if(create){
            target=target(((ChildDestination.NewSession)input.request().destination()).target());link=command;goal=1;
            createKey="child-create-"+command;configurationKey="child-config-"+command;
        } else {
            var follow=(ChildDestination.FollowUp)input.request().destination();
            if(!follow.linkCommand().scope().equals(parent.sessionRef().scope()))throw fail(Reason.NOT_FOUND);
            Row previous=link(c,parent.sessionRef().sessionId(),follow.linkCommand().commandId(),true);
            if(previous.number("latest_goal_revision")!=follow.expectedGoalRevision())throw fail(Reason.CONFIG_REVISION_CONFLICT);
            if(previous.text("creation_command_id")==null)throw fail(Reason.OBSERVATION_UNAVAILABLE);
            target=target(new ChildTargetRef(previous.text("target_id"),"sha256:"+previous.text("target_binding_ref")));
            link=previous.text("link_command_id");goal=Math.addExact(previous.number("latest_goal_revision"),1);
            createKey=previous.text("create_key");configurationKey=previous.text("configuration_key");
        }
        target.owner.require(TrustedOwner.Action.READ);
        Instant deadline=workDeadline(authorizedDeadline(c,parent,turn),input.request().submission().deadline());
        if(!at.isBefore(deadline))throw fail(Reason.DEADLINE_EXCEEDED);
        long revision=Math.addExact(head.number("revision"),1);String submitKey="child-submit-"+command;
        var frozen=requestMaterial(input,target,command,createKey,configurationKey,submitKey,deadline);
        String requestRef=PostgresSessionMaterials.retain(c,settings,parent.sessionRef().scope(),"COMMAND",command,"cfa.pg-child-request/1",frozen.bytes());
        var accepted=CommandReceipt.of(CommandRef.of(parent.sessionRef().scope(),command),CommandReceipt.Kind.SUBMIT_CHILD,
                IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION,intent.digest()),revision,at,profile,
                new CommandReceipt.ChildWorkAccepted(parent,CommandRef.of(parent.sessionRef().scope(),link),goal));
        authority.childCommand(c,owner,key,accepted,intent,parent);
        if(create)update(c,"INSERT INTO cfa_durable_child_link(scope_id,session_id,link_command_id,target_id,target_binding_ref,target_parent_scope,create_key,configuration_key,latest_goal_revision) VALUES(?,?,?,?,?,?,?,?,?)",
                protocol.scope(),parent.sessionRef().sessionId(),link,target.ref().targetId(),digest(target.ref().bindingRef()),target.parent.value(),createKey,configurationKey,goal);
        else if(update(c,"UPDATE cfa_durable_child_link SET latest_goal_revision=? WHERE scope_id=? AND link_command_id=? AND latest_goal_revision=?",goal,protocol.scope(),link,goal-1)!=1)throw fail(Reason.INTEGRITY_FAILURE);
        update(c,"INSERT INTO cfa_durable_child_work(scope_id,session_id,work_command_id,parent_turn_id,link_command_id,goal_revision,request_ref,submit_key,deadline,admitted_revision) VALUES(?,?,?,?,?,?,?,?,?,?)",
                protocol.scope(),parent.sessionRef().sessionId(),command,parent.turnId(),link,goal,digest(requestRef),submitKey,deadline,revision);
        update(c,"UPDATE cfa_durable_session_head SET revision=?,accepted_command_count=accepted_command_count+1,child_session_count=child_session_count+?,child_goal_count=child_goal_count+1,retained_input_bytes=retained_input_bytes+? WHERE scope_id=? AND session_id=?",
                revision,create?1:0,intent.byteLength(),protocol.scope(),parent.sessionRef().sessionId());
        update(c,"UPDATE cfa_durable_submission SET child_work_revision=child_work_revision+1 WHERE scope_id=? AND session_id=? AND turn_id=?",protocol.scope(),parent.sessionRef().sessionId(),parent.turnId());
        event(c,parent.sessionRef().sessionId(),revision,"CHILD_WORK_ACCEPTED",CommandReceiptCodec.encode(accepted).bytes());
        return accepted;
    }

    /** Pins the exact original graph/frame at native admission; not a public dispatch capability. */
    void bindController(Connection c, TurnRef parent, DurableChildControllerAuthority.Origin origin) throws SQLException {
        transaction(c);
        Row head=one(c,"SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=? AND command_scope_ref=? FOR NO KEY UPDATE",
                protocol.scope(),parent.sessionRef().sessionId(),parent.sessionRef().scope());
        Row turn=lockTurn(c,parent);
        Row admission=one(c,"SELECT * FROM cfa_durable_admission WHERE scope_id=? AND session_id=? AND run_id=? FOR UPDATE",
                protocol.scope(),parent.sessionRef().sessionId(),UUID.fromString(origin.runId()));
        if(!origin.runId().equals(turn.text("run_id"))||head.number("max_child_goals")==0
                ||admission.value("publication_released_at")!=null
                ||turn.instant("execution_deadline")!=null&&origin.deadline().isAfter(turn.instant("execution_deadline")))throw fail(Reason.INTEGRITY_FAILURE);
        Row process=one(c,"SELECT p.process_code,p.model_type,p.definition_bytes FROM cf_durable_run r JOIN cf_durable_process p ON p.process_id=r.process_id WHERE r.run_id=?",UUID.fromString(origin.runId()));
        requireManagedProcess(process);
        var documents=new EvidenceDocuments(new PostgresContextEvidence(c,settings,parent.sessionRef().scope(),"TURN",parent.turnId()));
        var frame=documents.read(origin.foregroundFrameRef(),DurableAgentFrame.class);
        if(!origin.runId().equals(frame.agentRunId())||frame.done()
                ||frame.deadline()!=null&&origin.deadline().isAfter(frame.deadlineBound()))throw fail(Reason.INTEGRITY_FAILURE);
        String ref=documents.save(origin);
        if(admission.text("child_origin_ref")!=null){if(!ref.equals(admission.text("child_origin_ref")))throw fail(Reason.INTEGRITY_FAILURE);return;}
        update(c,"UPDATE cfa_durable_admission SET child_origin_ref=?,child_deadline=? WHERE scope_id=? AND run_id=?",
                ref,origin.deadline(),protocol.scope(),UUID.fromString(origin.runId()));
    }
    private void requireOrigin(Connection c,TurnRef parent,Row admission,DurableChildControllerAuthority.Origin origin)throws SQLException {
        if(admission.text("child_origin_ref")==null)throw fail(Reason.UNSUPPORTED);
        var original=new EvidenceDocuments(new PostgresContextEvidence(c,settings,parent.sessionRef().scope(),"TURN",parent.turnId()))
                .read(admission.text("child_origin_ref"),DurableChildControllerAuthority.Origin.class);
        if(!original.equals(origin)||!origin.deadline().equals(admission.instant("child_deadline")))throw fail(Reason.INTEGRITY_FAILURE);
    }
    private static void requireManagedProcess(Row process) {
        var definition=DurableManagedProcess.DEFINITION;
        try(var input=DurableManagedProcess.class.getClassLoader().getResourceAsStream(definition.resourcePath())) {
            if(input==null||!definition.code().equals(process.text("process_code"))||!definition.modelType().name().equals(process.text("model_type"))
                    ||!Arrays.equals(input.readAllBytes(),process.bytes("definition_bytes")))throw fail(Reason.INTEGRITY_FAILURE);
        }catch(java.io.IOException failure){throw new IllegalStateException("Original Managed process unavailable",failure);}
    }

    record LockedOrigin(TurnRef parent,Row head,Row turn,Row admission) {}
    LockedOrigin lockOrigin(Connection c,DurableChildControllerAuthority.Origin origin)throws SQLException {
        transaction(c);Row discovered=one(c,"SELECT session_id FROM cfa_durable_admission WHERE scope_id=? AND run_id=?",protocol.scope(),UUID.fromString(origin.runId()));
        Row head=one(c,"SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=? FOR NO KEY UPDATE",protocol.scope(),discovered.text("session_id"));
        Row turn=one(c,"SELECT * FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND run_id=? FOR UPDATE",protocol.scope(),head.text("session_id"),UUID.fromString(origin.runId()));
        TurnRef parent=TurnRef.of(SessionRef.of(head.text("command_scope_ref"),head.text("session_id")),turn.text("turn_id"));
        Row admission=one(c,"SELECT * FROM cfa_durable_admission WHERE scope_id=? AND run_id=? FOR UPDATE",protocol.scope(),UUID.fromString(origin.runId()));
        requireOrigin(c,parent,admission,origin);return new LockedOrigin(parent,head,turn,admission);
    }
    PostgresChildTarget targetFor(Connection c,DurableChildControllerAuthority.Work selected)throws SQLException {
        Row work=work(c,selected.workCommand());requireWork(work,selected);
        Row link=link(c,work.text("session_id"),work.text("link_command_id"),false);
        return target(new ChildTargetRef(link.text("target_id"),"sha256:"+link.text("target_binding_ref")));
    }
    void requireParentCurrent(Connection c,LockedOrigin locked,TrustedOwner.Action action)throws SQLException {
        Row original=one(c,"SELECT * FROM cfa_durable_command WHERE scope_id=? AND owner_session_id=? AND command_id=?",
                protocol.scope(),locked.parent().sessionRef().sessionId(),locked.turn().text("submit_command_id"));
        CommandReceipt saved=receipt(original);
        if(!(saved.result() instanceof CommandReceipt.TurnAccepted accepted)||!accepted.turnRef().equals(locked.parent()))throw fail(Reason.INTEGRITY_FAILURE);
        var parsed=tools.jackson.databind.json.JsonMapper.builder().build().readValue(original.bytes("intent_bytes"),Map.class);
        Map<?,?> actor=(Map<?,?>)parsed.get("actor");
        var identity=new CommandIntentInput.IntentActor((String)actor.get("issuerId"),(String)actor.get("subjectId"),CommandIntentInput.ActorKind.valueOf((String)actor.get("kind")));
        PostgresSessionCommands.match(original,StrictJsonReader.read(PostgresSessionMaterials.canonical(parsed.get("request")),1_048_576),
                new CommandReadContext.Submit(locked.parent().sessionRef(),identity,Optional.empty()));
        String binding="sha256:"+original.text("trusted_context_ref");
        var current=new TrustedOwner(identity,binding,requested->authorization.permits(identity,binding,requested));
        if(!digest(binding).equals(locked.head().text("owner_binding_ref")))throw fail(Reason.NOT_FOUND);
        current.require(TrustedOwner.Action.READ);current.require(action);
    }
    /** Lifecycle/source gate only; the caller must also recheck the original work actor and target permissions. */
    void requireParentExecution(Connection c,LockedOrigin locked,Instant at)throws SQLException {
        requireAdmission(locked.head(),locked.turn(),at);
        if(locked.admission().value("publication_released_at")!=null||locked.admission().value("released_at")!=null
                ||locked.admission().value("source_release_basis_ref")!=null)throw fail(Reason.TARGET_TERMINAL);
        if(!at.isBefore(locked.admission().instant("child_deadline")))throw fail(Reason.DEADLINE_EXCEEDED);
        if(PostgresSessionPauses.queuedCount(c,protocol.scope(),locked.parent())>0)throw fail(Reason.NOT_QUIESCENT);
        authority.requireChildSources(c,locked.parent().sessionRef(),locked.parent());
    }

    /** Sealed preparation: only this participant can bind a target preparation to an original work identity. */
    public static final class PreparedDispatch {
        private final PostgresSessionChildren owner;
        private final DurableChildControllerAuthority.Work work;
        private final TurnRef parent;
        private final PostgresChildTarget target;
        private final PostgresSessionAuthority.PreparedChildCreate create;
        private PreparedDispatch(PostgresSessionChildren owner,DurableChildControllerAuthority.Work work,TurnRef parent,
                PostgresChildTarget target,PostgresSessionAuthority.PreparedChildCreate create){this.owner=owner;this.work=work;this.parent=parent;this.target=target;this.create=create;}
    }
    public PreparedDispatch prepareDispatch(DurableChildControllerAuthority.Work work) {
        if(work.action()!=DurableChildControllerAuthority.WorkAction.DISPATCH)throw fail(Reason.UNSUPPORTED);
        var saved=protocol.transaction(c->{Row w=work(c,work.workCommand());requireWork(w,work);Row head=one(c,"SELECT command_scope_ref FROM cfa_durable_session_head WHERE scope_id=? AND session_id=?",protocol.scope(),w.text("session_id"));
            Row link=link(c,w.text("session_id"),w.text("link_command_id"),false);return new Preparation(w,link,TurnRef.of(SessionRef.of(head.text("command_scope_ref"),w.text("session_id")),w.text("parent_turn_id")));});
        var target=target(new ChildTargetRef(saved.link.text("target_id"),"sha256:"+saved.link.text("target_binding_ref")));
        var prepared=saved.work.text("dispatch_evidence_ref")==null&&saved.link.text("creation_command_id")==null
                ? target.authority.prepareChildCreate(work.workCommand(),target):null;
        return new PreparedDispatch(this,work,saved.parent,target,prepared);
    }
    private record Preparation(Row work,Row link,TurnRef parent) {}

    /** Retained non-dispatch facts are read before a new physical-execution gate; this sends no target command. */
    Optional<DurableChildControllerAuthority.Observation> dispatchDisposition(DurableChildControllerAuthority.Origin origin,
            DurableChildControllerAuthority.Work selected,DurableEffectContext effect,boolean record) {
        if(record)requireNative(origin,effect);else requireReconcile(origin,effect);
        return protocol.transaction(c->{var locked=lockOrigin(c,origin);return dispatchDisposition(c,locked,origin,selected,effect,record);});
    }
    private Optional<DurableChildControllerAuthority.Observation> dispatchDisposition(Connection c,LockedOrigin locked,
            DurableChildControllerAuthority.Origin origin,DurableChildControllerAuthority.Work selected,DurableEffectContext effect,boolean record)throws SQLException {
        if(selected.action()!=DurableChildControllerAuthority.WorkAction.DISPATCH)throw fail(Reason.INTEGRITY_FAILURE);
        Row row=work(c,selected.workCommand());requireWork(row,selected);
        if(!locked.parent().sessionRef().scope().equals(selected.workCommand().scope())||!locked.parent().sessionRef().sessionId().equals(row.text("session_id"))||!locked.parent().turnId().equals(row.text("parent_turn_id")))throw fail(Reason.INTEGRITY_FAILURE);
        var evidence=new PostgresContextEvidence(c,settings,locked.parent().sessionRef().scope(),"COMMAND",selected.workCommand().commandId());
        boolean original=evidence.receipt(origin.runId(),effect.effectId(),"pg-child-dispatch-disposition",selected.requestRef()).isPresent();
        if(!record&&!original)return Optional.empty();
        if(row.text("dispatch_evidence_ref")!=null||row.text("child_submit_command_id")!=null){if(original)throw fail(Reason.INTEGRITY_FAILURE);return Optional.empty();}
        var disposition=lifecycle.undispatchedDisposition(c,locked.parent(),locked.turn(),row);
        if(disposition.isEmpty()){if(original)throw fail(Reason.INTEGRITY_FAILURE);return Optional.empty();}
        Row command=one(c,"SELECT * FROM cfa_durable_command WHERE scope_id=? AND command_id=?",protocol.scope(),selected.workCommand().commandId());
        var input=originalChild(command,locked.parent());String owner="sha256:"+command.text("trusted_context_ref");
        if(!owner.equals("sha256:"+locked.head().text("owner_binding_ref")))throw fail(Reason.NOT_FOUND);
        new TrustedOwner(input.actor(),owner,action->authorization.permits(input.actor(),owner,action)).require(TrustedOwner.Action.READ);
        return PostgresChildLifecycle.dispatchDisposition(evidence,origin,selected,effect.effectId(),disposition.orElseThrow(),now(c),record);
    }

    /** Only a real admitted CF DISPATCH stack may enter the original authority transaction. */
    public DurableChildControllerAuthority.Observation dispatch(DurableChildControllerAuthority.Origin origin,
            PreparedDispatch prepared,DurableEffectContext effect) {
        var actual=requireNative(origin,effect);
        if(prepared.owner!=this)throw fail(Reason.INTEGRITY_FAILURE);
        var result=protocol.transaction(c->dispatch(c,origin,prepared,effect));
        if(EffectInvocation.current().orElse(null)!=actual)throw fail(Reason.INTEGRITY_FAILURE);
        return result;
    }
    private DurableChildControllerAuthority.Observation dispatch(Connection c,DurableChildControllerAuthority.Origin origin,
            PreparedDispatch prepared,DurableEffectContext effect)throws SQLException {
        transaction(c);Row original=one(c,"SELECT * FROM cfa_durable_command WHERE scope_id=? AND command_id=?",protocol.scope(),prepared.work.workCommand().commandId());
        var decoded=originalChild(original,prepared.parent);var current=new TrustedOwner(decoded.actor(),"sha256:"+original.text("trusted_context_ref"),
                action->authorization.permits(decoded.actor(),"sha256:"+original.text("trusted_context_ref"),action));
        current.require(TrustedOwner.Action.READ);
        Row head=lockHead(c,prepared.parent.sessionRef(),current);Row turn=lockTurn(c,prepared.parent);
        if(!origin.runId().equals(turn.text("run_id")))throw fail(Reason.INTEGRITY_FAILURE);
        Row admission=one(c,"SELECT * FROM cfa_durable_admission WHERE scope_id=? AND run_id=? FOR UPDATE",protocol.scope(),UUID.fromString(origin.runId()));
        requireOrigin(c,prepared.parent,admission,origin);
        Row w=work(c,prepared.work.workCommand());requireWork(w,prepared.work);
        if(w.text("dispatch_evidence_ref")!=null)return verifiedDispatch(c,origin,prepared.parent,w,decoded,prepared.target,effect);
        var disposed=dispatchDisposition(c,new LockedOrigin(prepared.parent,head,turn,admission),origin,prepared.work,effect,true);
        if(disposed.isPresent())return disposed.orElseThrow();
        current.require(TrustedOwner.Action.SUBMIT_CHILD);
        if(!"ACCEPTED".equals(w.text("state"))||w.text("settlement_ref")!=null||w.text("closure_ref")!=null)throw fail(Reason.TARGET_TERMINAL);
        Instant at=now(c);requireParentExecution(c,new LockedOrigin(prepared.parent,head,turn,admission),at);
        if(!at.isBefore(w.instant("deadline"))||!at.isBefore(origin.deadline())||!at.isBefore(effect.deadline()))throw fail(Reason.DEADLINE_EXCEEDED);
        Row link=link(c,w.text("session_id"),w.text("link_command_id"),false);var target=prepared.target;
        if(!target.ref().bindingRef().equals("sha256:"+link.text("target_binding_ref")))throw fail(Reason.INTEGRITY_FAILURE);
        var retainedRequest=PostgresSessionMaterials.read(c,settings,"sha256:"+w.text("request_ref"),"cfa.pg-child-request/1");
        if(!Arrays.equals(retainedRequest,requestMaterial(decoded,target,w.text("work_command_id"),link.text("create_key"),
                link.text("configuration_key"),w.text("submit_key"),w.instant("deadline")).bytes()))throw fail(Reason.INTEGRITY_FAILURE);
        boolean create=link.text("creation_command_id")==null;Row parent=null;SessionRef child=null;
        if(create){if(prepared.create==null||!prepared.create.work().equals(prepared.work.workCommand()))throw fail(Reason.INTEGRITY_FAILURE);
            parent=target.authority.lockChildParent(c,target);target.authority.lockChildRelease(c,prepared.create);
        }else{child=SessionRef.of(link.text("child_command_scope"),link.text("child_session_id"));target.authority.lockChildSession(c,target,child);}
        // Target parent/head and Release precede the link/work locks.
        link=link(c,w.text("session_id"),w.text("link_command_id"),true);
        w=one(c,"SELECT * FROM cfa_durable_child_work WHERE scope_id=? AND work_command_id=? FOR UPDATE",protocol.scope(),prepared.work.workCommand().commandId());
        requireWork(w,prepared.work);if(w.text("dispatch_evidence_ref")!=null)return verifiedDispatch(c,origin,prepared.parent,w,decoded,target,effect);
        target.requireCurrent(create);current.require(TrustedOwner.Action.READ);current.require(TrustedOwner.Action.SUBMIT_CHILD);
        CommandReceipt creation,configurationReceipt;SessionConfiguration configuration;
        if(create){
            creation=target.authority.createChild(c,parent,link.text("create_key"),prepared.create);
            child=((CommandReceipt.SessionCreated)creation.result()).sessionRef();
            configurationReceipt=target.authority.configureChild(c,target,child,link.text("configuration_key"));
            configuration=((CommandReceipt.SessionUpdated)configurationReceipt.result()).configuration();
        }else{
            creation=receipt(one(c,"SELECT * FROM cfa_durable_command WHERE command_id=?",link.text("creation_command_id")));
            configurationReceipt=receipt(one(c,"SELECT * FROM cfa_durable_command WHERE command_id=?",link.text("configuration_command_id")));
            configuration=target.authority.childConfiguration(c,target,child);
            if(!configuration.digest().equals("sha256:"+link.text("configuration_ref"))||configuration.revision()!=link.number("configuration_revision"))throw fail(Reason.CONFIG_REVISION_CONFLICT);
        }
        if(!SessionConfigurationCodec.limits(configuration.runLimits()).equals(SessionConfigurationCodec.limits(target.limits)))throw fail(Reason.CONFIGURATION_LIMIT_EXCEEDED);
        var request=decoded.request().submission();
        if(request.expectedConfigRevision().isPresent()&&request.expectedConfigRevision().getAsLong()!=configuration.revision())throw fail(Reason.CONFIG_REVISION_CONFLICT);
        var submitted=new CommandIntentInput.SubmitRequest(new CommandIntentInput.UserInput(request.content(),request.metadata()),
                request.history().map(PostgresSessionChildren::history),OptionalLong.of(configuration.revision()),Optional.of(w.instant("deadline")));
        var submission=target.authority.submitChildOwned(c,target,child,w.text("submit_key"),submitted);
        var material=dispatchMaterial(prepared.work.workCommand(),w,target,origin.runId(),effect.effectId(),creation,configurationReceipt,submission,configuration.digest(),at);
        String evidence=PostgresSessionMaterials.retain(c,settings,prepared.parent.sessionRef().scope(),"COMMAND",prepared.work.workCommand().commandId(),"cfa.pg-child-dispatch/1",material.bytes());
        if(create)update(c,"UPDATE cfa_durable_child_link SET child_session_id=?,child_command_scope=?,creation_command_id=?,configuration_command_id=?,configuration_ref=?,configuration_revision=? WHERE scope_id=? AND link_command_id=? AND creation_command_id IS NULL",
                child.sessionId(),child.scope(),creation.commandRef().commandId(),configurationReceipt.commandRef().commandId(),digest(configuration.digest()),configuration.revision(),protocol.scope(),link.text("link_command_id"));
        update(c,"UPDATE cfa_durable_child_work SET state='DISPATCHED',child_submit_command_id=?,dispatch_effect_id=?,dispatch_evidence_ref=?,dispatched_at=? WHERE scope_id=? AND work_command_id=? AND state='ACCEPTED'",
                submission.commandRef().commandId(),effect.effectId(),digest(evidence),at,protocol.scope(),w.text("work_command_id"));
        long revision=head.number("revision")+1;
        update(c,"UPDATE cfa_durable_session_head SET revision=? WHERE scope_id=? AND session_id=?",revision,protocol.scope(),prepared.parent.sessionRef().sessionId());
        update(c,"UPDATE cfa_durable_submission SET child_work_revision=child_work_revision+1 WHERE scope_id=? AND session_id=? AND turn_id=?",protocol.scope(),prepared.parent.sessionRef().sessionId(),prepared.parent.turnId());
        event(c,prepared.parent.sessionRef().sessionId(),revision,"CHILD_DISPATCHED",material.bytes());
        return new DurableChildControllerAuthority.Observation(DurableChildControllerAuthority.Disposition.DISPATCHED,digest(evidence),null,at);
    }

    /** Recovery may return only the original committed dispatch; it never repairs or resends missing commands. */
    public Optional<DurableChildControllerAuthority.Observation> recoverDispatch(DurableChildControllerAuthority.Origin origin,
            DurableChildControllerAuthority.Work selected,DurableEffectContext effect) {
        requireReconcile(origin,effect);
        return protocol.transaction(c->{Row w=work(c,selected.workCommand());requireWork(w,selected);
            Row h=one(c,"SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=? FOR NO KEY UPDATE",protocol.scope(),w.text("session_id"));
            TurnRef parent=TurnRef.of(SessionRef.of(h.text("command_scope_ref"),w.text("session_id")),w.text("parent_turn_id"));
            Row turn=lockTurn(c,parent);if(!origin.runId().equals(turn.text("run_id")))throw fail(Reason.INTEGRITY_FAILURE);
            Row a=one(c,"SELECT * FROM cfa_durable_admission WHERE scope_id=? AND run_id=? FOR UPDATE",protocol.scope(),UUID.fromString(origin.runId()));requireOrigin(c,parent,a,origin);
            if(w.text("dispatch_evidence_ref")==null)return Optional.empty();
            Row original=one(c,"SELECT * FROM cfa_durable_command WHERE scope_id=? AND command_id=?",protocol.scope(),selected.workCommand().commandId());
            var input=originalChild(original,parent);var current=new TrustedOwner(input.actor(),"sha256:"+original.text("trusted_context_ref"),action->authorization.permits(input.actor(),"sha256:"+original.text("trusted_context_ref"),action));
            current.require(TrustedOwner.Action.READ);
            if(!digest(current.ownerBindingRef()).equals(h.text("owner_binding_ref")))throw fail(Reason.NOT_FOUND);
            Row l=link(c,w.text("session_id"),w.text("link_command_id"),false);
            return Optional.of(verifiedDispatch(c,origin,parent,w,input,target(new ChildTargetRef(l.text("target_id"),"sha256:"+l.text("target_binding_ref"))),effect));});
    }
    private DurableChildControllerAuthority.Observation verifiedDispatch(Connection c,DurableChildControllerAuthority.Origin origin,
            TurnRef parent,Row work,CommandIntentInput.SubmitChild input,PostgresChildTarget target,DurableEffectContext effect)throws SQLException {
        return verifiedDispatch(c,origin,parent,work,input,target,effect.effectId());
    }
    private DurableChildControllerAuthority.Observation verifiedDispatch(Connection c,DurableChildControllerAuthority.Origin origin,
            TurnRef parent,Row work,CommandIntentInput.SubmitChild input,PostgresChildTarget target,String effectId)throws SQLException {
        if(!effectId.equals(work.text("dispatch_effect_id")))throw fail(Reason.INTEGRITY_FAILURE);
        Row link=link(c,work.text("session_id"),work.text("link_command_id"),false);
        if(!target.ref().bindingRef().equals("sha256:"+link.text("target_binding_ref")))throw fail(Reason.INTEGRITY_FAILURE);
        target.owner.require(TrustedOwner.Action.READ);
        SessionRef child=SessionRef.of(link.text("child_command_scope"),link.text("child_session_id"));
        var createInput=new CommandIntentInput.CreateSession(target.parent.value(),target.owner.actor(),target.creation,Optional.empty());
        var updateInput=new CommandIntentInput.UpdateSession(child,target.owner.actor(),target.initialUpdate,Optional.empty());
        Row creationRow=originalTarget(c,link.text("creation_command_id"),target.parent.value(),link.text("create_key"));
        Row configurationRow=originalTarget(c,link.text("configuration_command_id"),child.scope(),link.text("configuration_key"));
        CommandReceipt creation=PostgresSessionCommands.match(creationRow,StrictJsonReader.read(CommandIntentCodec.encodeRequest(createInput).bytes(),1_048_576),new CommandReadContext.Create(target.parent.value(),target.owner.actor(),Optional.empty()));
        CommandReceipt configurationReceipt=PostgresSessionCommands.match(configurationRow,StrictJsonReader.read(CommandIntentCodec.encodeRequest(updateInput).bytes(),1_048_576),new CommandReadContext.UpdateSession(child,target.owner.actor(),Optional.empty()));
        if(!(creation.result() instanceof CommandReceipt.SessionCreated created)||!created.sessionRef().equals(child)
                ||!(configurationReceipt.result() instanceof CommandReceipt.SessionUpdated updated))throw fail(Reason.INTEGRITY_FAILURE);
        SessionConfiguration configuration=updated.configuration();
        if(!configuration.digest().equals("sha256:"+link.text("configuration_ref"))||configuration.revision()!=link.number("configuration_revision")
                ||!SessionConfigurationCodec.limits(configuration.runLimits()).equals(SessionConfigurationCodec.limits(target.limits)))throw fail(Reason.INTEGRITY_FAILURE);
        var request=input.request().submission();
        var submitted=new CommandIntentInput.Submit(child,target.owner.actor(),new CommandIntentInput.SubmitRequest(new CommandIntentInput.UserInput(request.content(),request.metadata()),
                request.history().map(PostgresSessionChildren::history),OptionalLong.of(configuration.revision()),Optional.of(work.instant("deadline"))),Optional.empty());
        Row submissionRow=originalTarget(c,work.text("child_submit_command_id"),child.scope(),work.text("submit_key"));
        CommandReceipt submission=PostgresSessionCommands.match(submissionRow,StrictJsonReader.read(CommandIntentCodec.encodeRequest(submitted).bytes(),1_048_576),new CommandReadContext.Submit(child,target.owner.actor(),Optional.empty()));
        if(!(submission.result() instanceof CommandReceipt.TurnAccepted accepted)||!accepted.turnRef().sessionRef().equals(child))throw fail(Reason.INTEGRITY_FAILURE);
        Row childTurn=one(c,"SELECT * FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=?",protocol.scope(),child.sessionId(),accepted.turnRef().turnId());
        if(!submission.commandRef().commandId().equals(childTurn.text("submit_command_id")))throw fail(Reason.INTEGRITY_FAILURE);
        byte[] requestBytes=PostgresSessionMaterials.read(c,settings,"sha256:"+work.text("request_ref"),"cfa.pg-child-request/1");
        if(!Arrays.equals(requestBytes,requestMaterial(input,target,work.text("work_command_id"),link.text("create_key"),link.text("configuration_key"),work.text("submit_key"),work.instant("deadline")).bytes()))throw fail(Reason.INTEGRITY_FAILURE);
        var expected=dispatchMaterial(CommandRef.of(parent.sessionRef().scope(),work.text("work_command_id")),work,target,origin.runId(),work.text("dispatch_effect_id"),creation,configurationReceipt,submission,configuration.digest(),work.instant("dispatched_at"));
        byte[] original=PostgresSessionMaterials.read(c,settings,"sha256:"+work.text("dispatch_evidence_ref"),"cfa.pg-child-dispatch/1");
        if(!Arrays.equals(expected.bytes(),original))throw fail(Reason.INTEGRITY_FAILURE);
        return new DurableChildControllerAuthority.Observation(DurableChildControllerAuthority.Disposition.DISPATCHED,work.text("dispatch_evidence_ref"),null,work.instant("dispatched_at"));
    }
    private Row originalTarget(Connection c,String id,String scope,String key)throws SQLException {
        Row row=one(c,"SELECT * FROM cfa_durable_command WHERE scope_id=? AND command_id=? AND scope_ref=? AND command_key=?",protocol.scope(),id,scope,key);
        return row;
    }
    private static CanonicalMaterial dispatchMaterial(CommandRef command,Row work,PostgresChildTarget target,String run,String effect,
            CommandReceipt creation,CommandReceipt configuration,CommandReceipt submission,String configurationRef,Instant at) {
        var fields=new LinkedHashMap<String,Object>();fields.put("schema","cfa.pg-child-dispatch/1");fields.put("workCommand",MemoryCodec.command(command));
        fields.put("requestRef","sha256:"+work.text("request_ref"));fields.put("targetBindingRef",target.ref().bindingRef());fields.put("parentRunId",run);fields.put("effectId",effect);
        fields.put("creation",Base64.getEncoder().encodeToString(CommandReceiptCodec.encode(creation).bytes()));fields.put("configuration",Base64.getEncoder().encodeToString(CommandReceiptCodec.encode(configuration).bytes()));
        fields.put("submission",Base64.getEncoder().encodeToString(CommandReceiptCodec.encode(submission).bytes()));fields.put("configurationRef",configurationRef);fields.put("observedAt",WireScalars.microInstant(at));
        return InternalMaterialCodec.encode(fields,4_194_304);
    }

    ChildWorkResponse observe(Connection c,Row head,SessionRef session,CommandRef command,io.github.ohyusu.longo.api.session.ReadCut cut)throws SQLException {
        Row work=work(c,command);
        if(!session.sessionId().equals(work.text("session_id")))throw fail(Reason.NOT_FOUND);
        TurnRef parent=TurnRef.of(session,work.text("parent_turn_id"));Row turn=lockTurn(c,parent);
        Row original=one(c,"SELECT * FROM cfa_durable_command WHERE scope_id=? AND owner_session_id=? AND command_id=?",protocol.scope(),session.sessionId(),command.commandId());
        var input=originalChild(original,parent);var accepted=(CommandReceipt.ChildWorkAccepted)receipt(original).result();
        if(!accepted.linkCommand().commandId().equals(work.text("link_command_id"))||accepted.goalRevision()!=work.number("goal_revision"))throw fail(Reason.INTEGRITY_FAILURE);
        Row link=link(c,session.sessionId(),work.text("link_command_id"),false);
        var target=target(new ChildTargetRef(link.text("target_id"),"sha256:"+link.text("target_binding_ref")));
        target.owner.require(TrustedOwner.Action.READ);
        byte[] retained=PostgresSessionMaterials.read(c,settings,"sha256:"+work.text("request_ref"),"cfa.pg-child-request/1");
        if(!Arrays.equals(retained,requestMaterial(input,target,command.commandId(),link.text("create_key"),link.text("configuration_key"),work.text("submit_key"),work.instant("deadline")).bytes()))throw fail(Reason.INTEGRITY_FAILURE);
        Optional<CommandReceipt> creation=Optional.empty(),submission=Optional.empty();Optional<CommandLookupRef> submitLookup=Optional.empty();
        Optional<SessionConfiguration> configuration=Optional.empty();Optional<ChildWorkResponse.Delivery> delivery=Optional.empty();
        Optional<ChildWorkResponse.Adoption> adoption=Optional.empty();
        if(work.text("dispatch_evidence_ref")!=null) {
            var documents=new EvidenceDocuments(new PostgresContextEvidence(c,settings,session.scope(),"TURN",parent.turnId()));
            Row admission=one(c,"SELECT child_origin_ref FROM cfa_durable_admission WHERE scope_id=? AND run_id=?",protocol.scope(),turn.value("run_id"));
            var origin=documents.read(admission.text("child_origin_ref"),DurableChildControllerAuthority.Origin.class);
            verifiedDispatch(c,origin,parent,work,input,target,work.text("dispatch_effect_id"));
            creation=Optional.of(receipt(originalTarget(c,link.text("creation_command_id"),target.parent.value(),link.text("create_key"))));
            SessionRef child=((CommandReceipt.SessionCreated)creation.orElseThrow().result()).sessionRef();
            var read=target.authority.readSession(c,target.owner,child);
            if(!read.observations().outputsDisclosable(c,target.owner,child))throw fail(Reason.UNAUTHORIZED);
            var updated=receipt(originalTarget(c,link.text("configuration_command_id"),child.scope(),link.text("configuration_key")));
            configuration=Optional.of(((CommandReceipt.SessionUpdated)updated.result()).configuration());
            submitLookup=Optional.of(CommandLookupRef.of(child.scope(),CommandKey.of(work.text("submit_key"))));
            submission=Optional.of(receipt(originalTarget(c,work.text("child_submit_command_id"),child.scope(),work.text("submit_key"))));
            if(work.text("delivery_ref")!=null) {
                var saved=PostgresChildDelivery.decode(PostgresSessionMaterials.read(c,settings,"sha256:"+work.text("delivery_ref"),"cfa.pg-child-delivery/1"));
                if(!saved.source().turn().turnRef().equals(((CommandReceipt.TurnAccepted)submission.orElseThrow().result()).turnRef()))throw fail(Reason.INTEGRITY_FAILURE);
                delivery=Optional.of(saved);
            }
            if(work.text("adoption_ref")!=null) {
                var proof=documents.read(work.text("adoption_ref"),PostgresChildSelections.AdoptionProof.class);
                if(!proof.commandScope().equals(command.scope())||!proof.workCommandId().equals(command.commandId())||!proof.linkCommandId().equals(link.text("link_command_id"))||proof.goalRevision()!=work.number("goal_revision")||!proof.requestRef().equals(work.text("request_ref"))||!proof.runId().equals(turn.text("run_id")))throw fail(Reason.INTEGRITY_FAILURE);
                adoption=Optional.of(PostgresChildSelections.publicAdoption(proof));
            }
        }
        Optional<ChildWorkResponse.Settlement> settlement=work.text("settlement_ref")==null?Optional.empty():Optional.of(lifecycle.readSettlement(c,parent,work));
        target.owner.require(TrustedOwner.Action.READ);
        return new ChildWorkResponse(cut,parent,command,accepted.linkCommand(),accepted.goalRevision(),turn.number("child_work_revision"),target.ref(),work.instant("deadline"),
                CommandLookupRef.of(target.parent.value(),CommandKey.of(link.text("create_key"))),creation,submitLookup,submission,configuration,delivery,settlement,adoption,Optional.ofNullable(work.text("failure_code")),Boolean.TRUE.equals(turn.value("child_admission_closed"))||"CLOSED".equals(work.text("state"))||!now(c).isBefore(work.instant("deadline")));
    }

    /** Participant in the existing selected-result transaction; it never writes a separate result receipt. */
    void beforeSuccessfulSelection(Connection c,TurnRef parent,String resultRef)throws SQLException {
        transaction(c);Row turn=lockTurn(c,parent);
        if(turn.text("child_success_result_ref")!=null){if(!turn.text("child_success_result_ref").equals(resultRef))throw fail(Reason.INTEGRITY_FAILURE);return;}
        if(!rows(c,"SELECT work_command_id FROM cfa_durable_child_work WHERE scope_id=? AND session_id=? AND parent_turn_id=? AND adoption_ref IS NULL",protocol.scope(),parent.sessionRef().sessionId(),parent.turnId()).isEmpty())throw new io.github.ohyusu.longo.durable.runtime.DurableAgentManagedRuntime.ExecutionRefused("child.work-unsettled");
        update(c,"UPDATE cfa_durable_submission SET child_admission_closed=true,child_success_result_ref=? WHERE scope_id=? AND session_id=? AND turn_id=?",resultRef,protocol.scope(),parent.sessionRef().sessionId(),parent.turnId());
    }
    private static CanonicalMaterial requestMaterial(CommandIntentInput.SubmitChild input,PostgresChildTarget target,String command,
            String createKey,String configurationKey,String submitKey,Instant deadline){
        TurnRef parent=input.target();
        var material=new LinkedHashMap<String,Object>();material.put("schema","cfa.pg-child-request/1");
        material.put("parentTurn",MemoryCodec.turn(parent));material.put("workCommand",MemoryCodec.command(CommandRef.of(parent.sessionRef().scope(),command)));
        material.put("targetBindingRef",target.ref().bindingRef());material.put("targetDescriptor",Base64.getEncoder().encodeToString(target.descriptor.bytes()));
        material.put("originalRequest",Base64.getEncoder().encodeToString(CommandIntentCodec.encodeRequest(input).bytes()));
        material.put("createIntent",Base64.getEncoder().encodeToString(CommandIntentCodec.encode(new CommandIntentInput.CreateSession(target.parent.value(),target.owner.actor(),target.creation,Optional.empty())).bytes()));
        material.put("createKey",createKey);material.put("configurationKey",configurationKey);material.put("submitKey",submitKey);
        material.put("runLimits",SessionConfigurationCodec.limits(target.limits));material.put("deadline",WireScalars.microInstant(deadline));
        return InternalMaterialCodec.encode(material,2_097_152);
    }
    private PostgresChildTarget target(ChildTargetRef ref){var value=targets.get(ref);if(value==null)throw fail(Reason.NOT_FOUND);return value;}
    private Row lockHead(Connection c,SessionRef ref,TrustedOwner owner)throws SQLException{
        Row h=one(c,"SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=? AND command_scope_ref=? FOR NO KEY UPDATE",protocol.scope(),ref.sessionId(),ref.scope());
        if(!digest(owner.ownerBindingRef()).equals(h.text("owner_binding_ref")))throw fail(Reason.NOT_FOUND);return h;
    }
    private Row lockTurn(Connection c,TurnRef parent)throws SQLException{return one(c,"SELECT * FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=? FOR UPDATE",protocol.scope(),parent.sessionRef().sessionId(),parent.turnId());}
    private Row work(Connection c,CommandRef ref)throws SQLException{return one(c,"SELECT w.* FROM cfa_durable_child_work w JOIN cfa_durable_session_head h USING(scope_id,session_id) WHERE w.scope_id=? AND w.work_command_id=? AND h.command_scope_ref=?",protocol.scope(),ref.commandId(),ref.scope());}
    private Row link(Connection c,String session,String id,boolean lock)throws SQLException{return one(c,"SELECT * FROM cfa_durable_child_link WHERE scope_id=? AND session_id=? AND link_command_id=?"+(lock?" FOR UPDATE":""),protocol.scope(),session,id);}
    private static void requireWork(Row row,DurableChildControllerAuthority.Work work){if(!work.workCommand().scope().equals(work.linkCommand().scope())||!row.text("work_command_id").equals(work.workCommand().commandId())||!row.text("link_command_id").equals(work.linkCommand().commandId())||row.number("goal_revision")!=work.goalRevision()||!row.text("request_ref").equals(work.requestRef())||!row.instant("deadline").equals(work.deadline()))throw fail(Reason.INTEGRITY_FAILURE);}
    private Instant authorizedDeadline(Connection c,TurnRef parent,Row turn)throws SQLException {
        var command=io.github.ohyusu.longo.durable.admission.DurableAgentCommand.decode(turn.bytes("request_payload"));
        if(!command.requestId().equals(turn.text("submit_command_id"))||!parent.sessionRef().sessionId().equals(command.sessionId())
                ||!command.definitionDigest().equals(turn.text("definition_id"))||!Arrays.equals(command.encode(),turn.bytes("canonical_intent")))throw fail(Reason.INTEGRITY_FAILURE);
        PostgresSessionConfigurations.forSubmission(c,settings,protocol.scope(),parent,turn.text("configuration_ref"),command);
        return authorizedDeadline(turn.instant("accepted_at"),command.request().limits(),Optional.ofNullable(turn.instant("execution_deadline")));
    }
    static Instant authorizedDeadline(Instant originalAcceptedAt,io.github.ohyusu.longo.api.RunLimits originalLimits,Optional<Instant> originalDeadline) {
        return originalDeadline.orElseGet(()->originalAcceptedAt.plus(originalLimits.maxDuration()));
    }
    static Instant workDeadline(Instant originalDeadline,Optional<Instant> requestedDeadline) {
        return requestedDeadline.filter(value->value.isBefore(originalDeadline)).orElse(originalDeadline);
    }
    private static void requireAdmission(Row head,Row turn,Instant at){if(!"OPEN".equals(head.text("lifecycle"))||"TERMINAL".equals(turn.text("state"))||turn.value("first_cancel_command_id")!=null||turn.value("publication_released_at")!=null||Boolean.TRUE.equals(turn.value("child_admission_closed")))throw fail(Reason.TARGET_TERMINAL);if(turn.instant("execution_deadline")!=null&&!at.isBefore(turn.instant("execution_deadline")))throw fail(Reason.DEADLINE_EXCEEDED);}
    private static void requireReconcile(DurableChildControllerAuthority.Origin origin,DurableEffectContext effect){var actual=effect.invocationAuthority().orElseThrow(()->fail(Reason.INTEGRITY_FAILURE));if(EffectInvocation.current().orElse(null)!=actual||!"RECONCILE".equals(actual.operation())||!origin.runId().equals(actual.runId())||!effect.effectId().equals(actual.effectId()))throw fail(Reason.INTEGRITY_FAILURE);}
    private static EffectInvocation requireNative(DurableChildControllerAuthority.Origin origin,DurableEffectContext effect){var actual=effect.invocationAuthority().orElseThrow(()->fail(Reason.INTEGRITY_FAILURE));if(EffectInvocation.current().orElse(null)!=actual||!"DISPATCH".equals(actual.operation())||!origin.runId().equals(actual.runId())||!effect.effectId().equals(actual.effectId()))throw fail(Reason.INTEGRITY_FAILURE);return actual;}
    private CommandIntentInput.SubmitChild originalChild(Row original,TurnRef parent){
        CommandReceipt originalReceipt=receipt(original);
        if(!(originalReceipt.result() instanceof CommandReceipt.ChildWorkAccepted accepted)||!accepted.parentTurn().equals(parent)
                ||!sha(original.bytes("intent_bytes")).equals(original.text("intent_digest")))throw fail(Reason.INTEGRITY_FAILURE);
        var intent=io.github.ohyusu.longo.protocol.json.StrictJsonReader.read(original.bytes("intent_bytes"),1_048_576);
        var parsed=tools.jackson.databind.json.JsonMapper.builder().build().readValue(original.bytes("intent_bytes"),Map.class);
        Map<?,?> savedActor=(Map<?,?>)parsed.get("actor");
        var actor=new CommandIntentInput.IntentActor((String)savedActor.get("issuerId"),(String)savedActor.get("subjectId"),CommandIntentInput.ActorKind.valueOf((String)savedActor.get("kind")));
        intent=StrictJsonReader.read(PostgresSessionMaterials.canonical(parsed.get("request")),1_048_576);
        var decoded=SelectedCommandReader.forVersion(original.text("intent_schema")).read(intent,new CommandReadContext.SubmitChild(parent,actor,Optional.empty()));
        if(!digest(decoded.canonicalIntent().digest()).equals(original.text("intent_digest"))
                ||!Arrays.equals(decoded.canonicalIntent().bytes(),original.bytes("intent_bytes")))throw fail(Reason.INTEGRITY_FAILURE);
        return (CommandIntentInput.SubmitChild)decoded.input();
    }
    private static CommandIntentInput.History history(SubmitRequest.History history){return history.kind()==SubmitRequest.History.Kind.EXACT_COMMITTED_HEAD?new CommandIntentInput.ExactCommittedHead(history.head().orElseThrow()):new CommandIntentInput.SerialCommittedAtStart();}
    private void event(Connection c,String session,long revision,String kind,byte[] bytes)throws SQLException{authority.event(c,session,revision,kind,bytes);}
    private static List<Row> rows(Connection c,String sql,Object... args)throws SQLException {
        try(var q=c.prepareStatement(sql)){for(int i=0;i<args.length;i++){Object value=args[i];if(value instanceof Instant at)q.setTimestamp(i+1,Timestamp.from(at));else q.setObject(i+1,value);}try(var r=q.executeQuery()){
            var values=new ArrayList<Row>();var meta=r.getMetaData();while(r.next()){var row=new LinkedHashMap<String,Object>();
                for(int i=1;i<=meta.getColumnCount();i++){Object value=r.getObject(i);row.put(meta.getColumnLabel(i),value);}values.add(new Row(row));}return List.copyOf(values);}}
    }
    private static void transaction(Connection c)throws SQLException{if(c.getAutoCommit()||c.isReadOnly())throw fail(Reason.INTEGRITY_FAILURE);}
}
