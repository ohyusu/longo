package io.github.ohyusu.longo.durable.postgres;

import tools.jackson.databind.json.JsonMapper;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.harness.step.SourceMessageDigests;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.*;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.profile.EffectiveProfile.ContextLimits;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.*;
import io.github.ohyusu.longo.durable.runtime.DurableManagedProcess;
import io.github.ohyusu.longo.durable.context.*;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority.*;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.evidence.*;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException.Reason;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.sql.*;
import java.io.*;
import java.time.*;
import java.util.*;

/**
 * Participant in the original Session transaction. It owns no connection, command ledger,
 * scheduler, Run, or source execution pool. Every mutator requires caller-owned transaction.
 * @hidden
 */
public final class PostgresSessionContextOperations {
    private final String scope;
    private final SessionContractSettings settings;
    private final PostgresContextRetrievalBindings bindings;
    private final Optional<PostgresContextSummaryBindings> summaries;
    private static final byte[] CONTROLLER_DEFINITION=controllerDefinition();

    public PostgresSessionContextOperations(String scope, SessionContractSettings settings,
            PostgresContextRetrievalBindings bindings) {
        this(scope,settings,bindings,Optional.empty());
    }
    public PostgresSessionContextOperations(String scope,SessionContractSettings settings,
            PostgresContextRetrievalBindings bindings,Optional<PostgresContextSummaryBindings> summaries){
        this.scope=Objects.requireNonNull(scope);this.settings=Objects.requireNonNull(settings);
        this.bindings=Objects.requireNonNull(bindings);this.summaries=Objects.requireNonNull(summaries);
    }

    private PostgresContextAdoptions sourceAdoptions;
    void sourceAdoptions(PostgresContextAdoptions original) {
        if (sourceAdoptions != null && sourceAdoptions != original) throw fail(Reason.INTEGRITY_FAILURE);
        sourceAdoptions = Objects.requireNonNull(original);
    }
    private PostgresContextAdoptions sourceAdoptions() {
        return sourceAdoptions == null ? new PostgresContextAdoptions(scope, settings, bindings, summaries) : sourceAdoptions;
    }

    /** Calls the original storeCommand, including exact target_context_command_id; never commits. */
    @FunctionalInterface public interface CommandCommit {
        void store(Connection c, TrustedOwner owner, String key, CommandReceipt receipt, CanonicalMaterial intent,
                String targetTurnId, String targetContextCommandId) throws SQLException;
    }

    /**
     * Called only after original-key replay and current PREPARE_CONTEXT authorization in command().
     * Callback, command receipt, work, capacity and event commit or roll back on this same connection.
     */
    public CommandReceipt prepare(Connection c, TrustedOwner owner, String key, PrepareContext input,
            CanonicalMaterial intent, EffectiveProfile profile, Instant now, CommandCommit commands) throws SQLException {
        transaction(c);var head=ownedHead(c,owner,input.target());
        var request=input.request();
        if(request.kind()==ContextPreparationRequest.Kind.SUMMARY&&summaries.isEmpty())throw fail(Reason.UNSUPPORTED);
        if(!owner.actor().equals(input.actor())||!CommandIntentCodec.encode(input).digest().equals(intent.digest()))
            throw fail(Reason.INTEGRITY_FAILURE);
        if(!"OPEN".equals(head.text("lifecycle")))throw fail(Reason.NEW_WORK_CLOSED);
        ContextLimits limits=profile.value().limits().context().orElseThrow(()->fail(Reason.UNSUPPORTED));
        if(!(profile.value().execution() instanceof EffectiveProfile.PgExecution)
                ||!profile.digest().substring(7).equals(head.text("profile_ref")))throw fail(Reason.UNSUPPORTED);
        if(!profile.value().contextCapabilities().filter(capabilities -> capabilities.supports(request.kind(), request.policyId())).isPresent())
            throw fail(Reason.UNSUPPORTED);
        requireBounds(head,limits);
        if(!profile.value().execution().actions().contains(EffectiveProfile.Action.PREPARE_CONTEXT))throw fail(Reason.UNSUPPORTED);
        if(request.expectedContextRevision()!=head.number("context_revision"))throw fail(Reason.CONFIG_REVISION_CONFLICT);
        if(request.expectedHistoryHead()!=head.number("head_position"))throw fail(Reason.INVALID_HISTORY_HEAD);
        var turn=one(c,"SELECT * FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=? FOR UPDATE",
                scope,input.target().sessionId(),request.originTurn().turnId());
        if(!"BOUND".equals(turn.text("state"))||turn.value("publication_released_at")!=null)
            throw fail(Reason.TARGET_TERMINAL);
        var admission=one(c,"SELECT * FROM cfa_durable_admission WHERE scope_id=? AND run_id=? FOR UPDATE",scope,turn.value("run_id"));
        if(admission.value("publication_released_at")!=null||admission.value("released_at")!=null
                ||admission.value("source_release_basis_ref")!=null)throw fail(Reason.TARGET_TERMINAL);
        Origin origin=origin(c,head,turn,admission);
        Instant deadline=request.deadline().filter(d->d.isBefore(origin.deadline())).orElse(origin.deadline());
        if(!now.isBefore(deadline))throw fail(Reason.DEADLINE_EXCEEDED);
        if(request instanceof ContextPreparationRequest.Retrieval retrieval && (retrieval.query().length()>limits.maxQueryCharacters()||retrieval.maxItems()>limits.maxRetrievalItems())
                ||request instanceof ContextPreparationRequest.Summary summary&&summary.maxSummaryCharacters()>limits.maxSummaryCharacters())
            throw fail(Reason.CONFIGURATION_LIMIT_EXCEEDED);
        if(head.number("context_preparation_count")>=limits.maxPreparations()
                ||head.number("context_pending_count")>=limits.maxPendingPreparations()
                ||head.number("accepted_command_count")>=head.number("max_logical_commands"))throw fail(Reason.CAPACITY_EXCEEDED);
        String command=UUID.randomUUID().toString();long revision=Math.addExact(head.number("revision"),1);
        PostgresContextWorkRequest retained;
        if(request instanceof ContextPreparationRequest.Summary summary){
            var source=sourceAdoptions().summarySource(c,head,origin.runId());
            retained=summaries.orElseThrow().freeze(c,origin,input.target(),summary,command,owner,deadline,limits,source.cut(),source.frame());
        }else retained=bindings.freeze(origin,input.target(),(ContextPreparationRequest.Retrieval)request,command,owner,deadline,now,limits);
        var evidence=evidence(c,head,"COMMAND",command);var documents=new EvidenceDocuments(evidence);
        String requestRef=documents.save(retained);
        byte[] source=source(retained,requestRef);
        String sourceRef=PostgresSessionMaterials.retain(c,settings,input.target().scope(),"COMMAND",command,
                retained.kind()==ContextPreparationRequest.Kind.SUMMARY?"cfa.context-source/1":"cfa.context-origin/1",source).substring(7);
        long bytes=Math.addExact(evidence.retainedBytes(),source.length);
        if(bytes>limits.maxRetainedCandidateBytes()-head.number("context_retained_bytes"))throw fail(Reason.CAPACITY_EXCEEDED);
        var receipt=CommandReceipt.of(CommandRef.of(input.target().scope(),command),CommandReceipt.Kind.PREPARE_CONTEXT,
                IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION,intent.digest()),revision,now,profile,
                new CommandReceipt.ContextWorkAccepted(request.kind(),request.originTurn(),
                        RunId.of(origin.runId()),retained instanceof PostgresContextSummaryRequest summary?Optional.of(TurnId.of(summary.logicalCallId())):Optional.empty(),request.expectedContextRevision(),request.expectedHistoryHead()));
        commands.store(c,owner,key,receipt,intent,request.originTurn().turnId(),command);
        update(c,"INSERT INTO cfa_durable_context_work(scope_id,session_id,prepare_command_id,work_id,origin_turn_id,"
                +"origin_run_id,request_ref,source_manifest_ref,policy_id,policy_generation,deadline,candidate_expires_at,"
                +"expected_context_revision,expected_history_head,execution,revision,accepted_at,retained_bytes,kind,logical_call_id) "
                +"VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,'QUEUED',?,?,?,?,?)",scope,input.target().sessionId(),command,command,
                request.originTurn().turnId(),UUID.fromString(origin.runId()),requestRef,sourceRef,retained.policyId(),
                retained.policyGeneration(),deadline,retained.candidateExpiresAt(),request.expectedContextRevision(),
                request.expectedHistoryHead(),revision,now,bytes,retained.kind().name(),retained instanceof PostgresContextSummaryRequest summary?summary.logicalCallId():null);
        update(c,"UPDATE cfa_durable_session_head SET revision=?,accepted_command_count=accepted_command_count+1,"
                +"context_preparation_count=context_preparation_count+1,context_pending_count=context_pending_count+1,"
                +"context_retained_bytes=context_retained_bytes+? WHERE scope_id=? AND session_id=?",revision,bytes,scope,input.target().sessionId());
        event(c,input.target().sessionId(),revision,"CONTEXT_PREPARED",CommandReceiptCodec.encode(receipt).bytes());
        return receipt;
    }

    /** Original-key replay/current CANCEL_CONTEXT_WORK authorization precede this participant. */
    public CommandReceipt cancel(Connection c,TrustedOwner owner,String key,CancelContextWork input,
            CanonicalMaterial intent,EffectiveProfile profile,Instant now,CommandCommit commands)throws SQLException {
        transaction(c);var head=ownedHead(c,owner,input.target());
        if(!owner.actor().equals(input.actor())||!CommandIntentCodec.encode(input).digest().equals(intent.digest()))throw fail(Reason.INTEGRITY_FAILURE);
        if("SEALED".equals(head.text("lifecycle")))throw fail(Reason.COMMANDS_SEALED);
        if(!profile.value().execution().actions().contains(EffectiveProfile.Action.CANCEL_CONTEXT_WORK))throw fail(Reason.UNSUPPORTED);
        var target=work(c,input.target().sessionId(),input.preparation().commandId(),false);
        lockRun(c,head,target.text("origin_run_id"));
        target=work(c,input.target().sessionId(),input.preparation().commandId(),true);
        if(target.value("cancel_command_id")!=null)throw fail(Reason.ALREADY_RELEASED);
        if(head.number("accepted_command_count")>=head.number("max_logical_commands"))throw fail(Reason.CAPACITY_EXCEEDED);
        String command=UUID.randomUUID().toString();long revision=Math.addExact(head.number("revision"),1);
        var receipt=CommandReceipt.of(CommandRef.of(input.target().scope(),command),CommandReceipt.Kind.CANCEL_CONTEXT_WORK,
                IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION,intent.digest()),revision,now,profile,
                new CommandReceipt.ContextWorkTargeted(input.target(),input.preparation()));
        commands.store(c,owner,key,receipt,intent,null,input.preparation().commandId());
        boolean pending=pending(target);
        update(c,"UPDATE cfa_durable_context_work SET cancel_command_id=?,cancelled_at=?,revision=?,"
                +"execution=CASE WHEN execution IN('QUEUED','RUNNING') THEN 'CANCELLED' ELSE execution END,"
                +"failure_code=CASE WHEN execution IN('QUEUED','RUNNING') THEN 'CONTEXT_CANCELLED' ELSE failure_code END "
                +"WHERE scope_id=? AND session_id=? AND prepare_command_id=?",command,now,revision,scope,input.target().sessionId(),input.preparation().commandId());
        update(c,"UPDATE cfa_durable_session_head SET revision=?,accepted_command_count=accepted_command_count+1,"
                +"context_pending_count=context_pending_count-? WHERE scope_id=? AND session_id=?",revision,pending?1:0,scope,input.target().sessionId());
        event(c,input.target().sessionId(),revision,"CONTEXT_CANCELLED",CommandReceiptCodec.encode(receipt).bytes());
        return receipt;
    }

    /** Pins the controller during the original new-graph native admission transaction. */
    public void bindController(Connection c,TurnRef turn,Origin value)throws SQLException {
        transaction(c);var head=one(c,"SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=? AND command_scope_ref=? FOR NO KEY UPDATE",
                scope,turn.sessionRef().sessionId(),turn.sessionRef().scope());
        var original=lockRun(c,head,value.runId());
        if(head.number("max_context_preparations")==0)throw fail(Reason.UNSUPPORTED);
        // Read immutable native registration without taking a native row lock below Session locks.
        var process=one(c,"SELECT p.process_code,p.model_type,p.definition_bytes FROM cf_durable_run r "
                +"JOIN cf_durable_process p ON p.process_id=r.process_id WHERE r.run_id=?",UUID.fromString(value.runId()));
        requireControllerProcess(process.text("process_code"),process.text("model_type"),process.bytes("definition_bytes"));
        if(!turn.turnId().equals(original.turn.text("turn_id"))||original.admission.value("publication_released_at")!=null)
            throw fail(Reason.INTEGRITY_FAILURE);
        var documents=new EvidenceDocuments(evidence(c,head,"TURN",turn.turnId()));String ref=documents.save(value);
        if(original.admission.text("context_origin_ref")!=null) {
            if(!ref.equals(original.admission.text("context_origin_ref")))throw fail(Reason.INTEGRITY_FAILURE);
            return;
        }
        var frame=documents.read(value.foregroundFrameRef(),DurableAgentFrame.class);
        if(!value.runId().equals(frame.agentRunId())||frame.done()
                ||frame.deadline()!=null&&value.deadline().isAfter(frame.deadlineBound()))throw fail(Reason.INTEGRITY_FAILURE);
        if(summaries.isPresent())summaries.orElseThrow().bindOriginal(c,frame);
        update(c,"UPDATE cfa_durable_admission SET context_origin_ref=?,context_deadline=? WHERE scope_id=? AND run_id=?",
                ref,value.deadline(),scope,UUID.fromString(value.runId()));
    }

    /** Atomic original load selection. The actions wrapper observes this same context-load receipt. */
    public Selection load(Connection c,Origin value,String controllerFrameRef,DurableEffectContext effect)throws SQLException {
        transaction(c);nativeEffect(value,effect);var locked=lockOrigin(c,value);
        var evidence=evidence(c,locked.head,"TURN",locked.turn.text("turn_id"));var documents=new EvidenceDocuments(evidence);
        var old=evidence.receipt(value.runId(),effect.effectId(),"context-load",controllerFrameRef);
        if(old.isPresent())return documents.read(old.orElseThrow(),Selection.class);
        var input=documents.read(controllerFrameRef,DurableContextFrame.class);
        if(!input.origin().equals(value)||input.route()!=DurableContextFrame.Route.LOAD)throw fail(Reason.INTEGRITY_FAILURE);
        if(count(c,"SELECT count(*) FROM cfa_durable_context_work WHERE scope_id=? AND origin_run_id=? AND execution='RUNNING'",
                scope,UUID.fromString(value.runId()))!=0)throw fail(Reason.INTEGRITY_FAILURE);
        Instant decisionAt=now(c);
        expireQueued(c,locked,decisionAt);
        List<Row> next=rows(c,"SELECT * FROM cfa_durable_context_work WHERE scope_id=? AND session_id=? AND origin_run_id=? "
                +"AND execution='QUEUED' ORDER BY accepted_at,prepare_command_id LIMIT 1 FOR UPDATE",scope,locked.head.text("session_id"),UUID.fromString(value.runId()));
        Selection selected;
        if(!next.isEmpty()) {
            Row row=next.get(0);long revision=bump(c,locked.head.text("session_id"));
            update(c,"UPDATE cfa_durable_context_work SET execution='RUNNING',load_effect_id=?,revision=? "
                    +"WHERE scope_id=? AND session_id=? AND prepare_command_id=?",UUID.fromString(effect.effectId()),revision,scope,locked.head.text("session_id"),row.text("prepare_command_id"));
            selected=new Selection(SelectionKind.WORK,selectedWork(row),null);
            event(c,locked.head.text("session_id"),revision,"CONTEXT_RUNNING",facts(row.text("work_id"),effect.effectId()));
        } else if(locked.admission.value("publication_released_at")!=null
                && count(c,"SELECT count(*) FROM cfa_durable_context_work WHERE scope_id=? AND origin_run_id=? AND execution IN('QUEUED','RUNNING')",
                        scope,UUID.fromString(value.runId()))==0) {
            selected=new Selection(SelectionKind.CLOSED,null,locked.admission.text("publication_barrier_ref"));
        } else if(!decisionAt.isBefore(value.deadline())) {
            // The original absolute deadline closes preparation even if foreground publication is pending.
            // A RUNNING read without its original receipt was rejected above and is never declared settled.
            String closure=documents.save(new ControllerClosure("cfa.context-controller-closure/1",value,decisionAt));
            selected=new Selection(SelectionKind.CLOSED,null,closure);
        } else {
            selected=new Selection(SelectionKind.WAIT,null,null);
        }
        evidence.confirm(value.runId(),effect.effectId(),"context-load",controllerFrameRef,documents.save(selected));
        return selected;
    }

    /** Captures the immutable request and binds the original native read before lock-free source I/O. */
    public Dispatch prepareDispatch(Connection c,Origin value,Work selected,DurableEffectContext effect)throws SQLException {
        transaction(c);nativeEffect(value,effect);var locked=lockOrigin(c,value);
        Row row=workById(c,locked.head.text("session_id"),selected.workId());sameWork(row,selected,value);
        var documents=new EvidenceDocuments(evidence(c,locked.head,"COMMAND",row.text("prepare_command_id")));
        PostgresContextWorkRequest request=readRequest(documents,row);
        if(!request.origin().equals(value)||!request.commandId().equals(row.text("prepare_command_id")))throw fail(Reason.INTEGRITY_FAILURE);
        if(row.text("read_effect_id")!=null) {
            if(!effect.effectId().equals(row.text("read_effect_id")))throw fail(Reason.INTEGRITY_FAILURE);
        }
        if(!"DISPATCH".equals(effect.invocationAuthority().orElseThrow().operation()))throw fail(Reason.INTEGRITY_FAILURE);
        Disposition blocked=dispatchDecision(row.text("read_effect_id")!=null,
                effect.invocationAuthority().orElseThrow().dispatchAttemptNo(),row.value("cancel_command_id")!=null,
                selected.deadline(),now(c));
        update(c,"UPDATE cfa_durable_context_work SET read_effect_id=? "
                +"WHERE scope_id=? AND session_id=? AND work_id=?",UUID.fromString(effect.effectId()),scope,locked.head.text("session_id"),selected.workId());
        if(blocked==null&&!"RUNNING".equals(row.text("execution")))throw fail(Reason.INTEGRITY_FAILURE);
        return new Dispatch(request,blocked);
    }

    /** Reads only an already bound original Summary dispatch for native reconciliation. */
    public Optional<PostgresContextSummaryRequest> recoveryRequest(Connection c,Origin value,Work selected,DurableEffectContext effect)throws SQLException{
        transaction(c);nativeEffect(value,effect);
        if(!"RECONCILE".equals(effect.invocationAuthority().orElseThrow().operation()))throw fail(Reason.INTEGRITY_FAILURE);
        var locked=lockOrigin(c,value);var row=workById(c,locked.head.text("session_id"),selected.workId());sameWork(row,selected,value);
        if(!"SUMMARY".equals(row.text("kind")))return Optional.empty();
        if(!effect.effectId().equals(row.text("read_effect_id")))throw fail(Reason.OUTCOME_UNKNOWN);
        var documents=new EvidenceDocuments(evidence(c,locked.head,"COMMAND",row.text("prepare_command_id")));
        return Optional.of((PostgresContextSummaryRequest)readRequest(documents,row));
    }
    /** Rechecks the whole original source closure before a new Summary provider entry, without I/O. */
    public void requireSummarySources(Connection c,PostgresContextSummaryRequest request)throws SQLException{
        transaction(c);var locked=lockOrigin(c,request.origin());
        sourceAdoptions().requireCurrentSources(c,locked.head,request.sourceCut(),now(c));
    }
    public CanonicalMaterial summaryManifest(Connection c,Origin value,Work selected)throws SQLException{
        transaction(c);var locked=lockOrigin(c,value);var row=workById(c,locked.head.text("session_id"),selected.workId());sameWork(row,selected,value);
        return InternalMaterialCodec.encode(JsonMapper.builder().build().readValue(
                PostgresSessionMaterials.read(c,settings,"sha256:"+row.text("source_manifest_ref"),"cfa.context-source/1"),Map.class),4_194_304);
    }
    static PostgresContextWorkRequest readRequest(EvidenceDocuments documents,Row row){
        PostgresContextWorkRequest request="SUMMARY".equals(row.text("kind"))
                ?documents.read(row.text("request_ref"),PostgresContextSummaryRequest.class)
                :documents.read(row.text("request_ref"),PostgresContextRequest.class);
        if(!request.kind().name().equals(row.text("kind"))||!request.commandId().equals(row.text("prepare_command_id"))
                ||(request instanceof PostgresContextSummaryRequest summary?!summary.logicalCallId().equals(row.text("logical_call_id")):row.text("logical_call_id")!=null))throw fail(Reason.INTEGRITY_FAILURE);
        return request;
    }

    /** Current cancellation/retention authority used outside I/O locks; no replay or refresh. */
    public boolean usable(Connection c,Origin value,Work selected)throws SQLException {
        transaction(c);var locked=lockOrigin(c,value);var row=workById(c,locked.head.text("session_id"),selected.workId());sameWork(row,selected,value);
        return row.value("cancel_command_id")==null&&locked.turn.value("first_cancel_command_id")==null&&now(c).isBefore(selected.deadline())
                && locked.admission.value("source_release_basis_ref")==null;
    }

    /** Links only the original read receipt. Late cancellation does not erase the original fact. */
    public void record(Connection c,Origin value,Work selected,String readEffectId,String observationRef,
            DurableEffectContext recordEffect)throws SQLException {
        transaction(c);nativeEffect(value,recordEffect);var locked=lockOrigin(c,value);
        Row row=workById(c,locked.head.text("session_id"),selected.workId());sameWork(row,selected,value);
        if(!readEffectId.equals(row.text("read_effect_id"))||readEffectId.equals(recordEffect.effectId()))throw fail(Reason.INTEGRITY_FAILURE);
        if(row.value("observation_ref")!=null) {
            if(!observationRef.equals(row.text("observation_ref"))||!recordEffect.effectId().equals(row.text("record_effect_id")))throw fail(Reason.INTEGRITY_FAILURE);
            return;
        }
        var evidence=evidence(c,locked.head,"COMMAND",row.text("prepare_command_id"));var documents=new EvidenceDocuments(evidence);
        var observed=documents.read(observationRef,DurableContextProcessActions.ReadObservation.class);
        if(!value.equals(observed.origin())||!selected.equals(observed.work())||!readEffectId.equals(observed.readEffectId())
                ||!evidence.receipt(value.runId(),readEffectId,"context-read",observed.controllerFrameRef()).filter(observationRef::equals).isPresent())
            throw fail(Reason.INTEGRITY_FAILURE);
        Observation observation=observed.observation();boolean pending=pending(row);
        SummaryCaptured summaryCapture="SUMMARY".equals(row.text("kind"))?documents.read(observation.evidenceRef(),SummaryCaptured.class):null;
        Captured capture=summaryCapture==null?documents.read(observation.evidenceRef(),Captured.class):summaryCapture.captured();
        if(!capture.requestRef().equals(selected.requestRef())||!capture.readEffectId().equals(readEffectId)
                ||capture.disposition()!=observation.disposition()||!Objects.equals(capture.candidateRef(),observation.candidateRef())
                ||!capture.observedAt().equals(observation.observedAt()))throw fail(Reason.INTEGRITY_FAILURE);
        String execution=row.text("execution");String failure=row.text("failure_code");
        if(pending){execution=observation.disposition()==Disposition.CANDIDATE?"SUCCEEDED":observation.disposition()==Disposition.CANCELLED?"CANCELLED":"FAILED";
            failure=observation.disposition()==Disposition.CANDIDATE?null:summaryCapture!=null&&summaryCapture.failureCode()!=null?summaryCapture.failureCode():"CONTEXT_"+observation.disposition().name();}
        long revision=bump(c,locked.head.text("session_id"));
        update(c,"UPDATE cfa_durable_context_work SET observation_ref=?,candidate_ref=?,candidate_source_manifest_ref=?,record_effect_id=?,recorded_at=?,"
                +"execution=?,failure_code=?,revision=? WHERE scope_id=? AND session_id=? AND work_id=?",observationRef,
                observation.candidateRef(),capture.sourceManifestRef(),UUID.fromString(recordEffect.effectId()),now(c),execution,failure,revision,scope,locked.head.text("session_id"),selected.workId());
        if(pending)update(c,"UPDATE cfa_durable_session_head SET context_pending_count=context_pending_count-1 WHERE scope_id=? AND session_id=?",
                scope,locked.head.text("session_id"));
        event(c,locked.head.text("session_id"),revision,"CONTEXT_RECORDED",facts(selected.workId(),readEffectId,observationRef));
    }

    public record Dispatch(PostgresContextWorkRequest request,Disposition blocked) {}

    /** Original deadline closure, retained under the original Turn; it grants no source-read authority. */
    public record ControllerClosure(String schema,Origin origin,Instant observedAt) {
        public ControllerClosure {
            if(!"cfa.context-controller-closure/1".equals(schema))throw new IllegalArgumentException("Unknown Context closure schema");
            Objects.requireNonNull(origin);Objects.requireNonNull(observedAt);
            if(observedAt.isBefore(origin.deadline()))throw new IllegalArgumentException("Context deadline is not closed");
        }
    }

    /** The source may already have run once a durable read binding exists; time does not resolve it. */
    static Disposition dispatchDecision(boolean originalReadBound,int nativeAttempt,boolean cancelled,
            Instant deadline,Instant now) {
        if(originalReadBound||nativeAttempt!=1)throw fail(Reason.OUTCOME_UNKNOWN);
        return cancelled?Disposition.CANCELLED:!now.isBefore(deadline)?Disposition.EXPIRED:null;
    }

    /**
     * Stores original source observation and its context-read receipt in one Session transaction.
     * Capturing a fact does not select it into a future Step or change context_revision.
     */
    public Observation capture(Connection c,Origin value,Work selected,DurableEffectContext effect,
            PostgresContextWorkRequest expectedRequest,Disposition disposition,CanonicalMaterial candidate,
            CanonicalMaterial retrievalManifest,Instant observedAt) throws SQLException {
        return capture(c,value,selected,effect,expectedRequest,disposition,candidate,retrievalManifest,observedAt,null);
    }
    public Observation captureSummaryFailure(Connection c,Origin value,Work selected,DurableEffectContext effect,
            PostgresContextSummaryRequest request,String failureCode,Instant observedAt)throws SQLException{
        return capture(c,value,selected,effect,request,Disposition.FAILED,null,null,observedAt,WireScalars.opaqueRef(failureCode,"failureCode"));
    }
    private Observation capture(Connection c,Origin value,Work selected,DurableEffectContext effect,
            PostgresContextWorkRequest expectedRequest,Disposition disposition,CanonicalMaterial candidate,
            CanonicalMaterial retrievalManifest,Instant observedAt,String failureCode)throws SQLException{
        transaction(c);
        if(expectedRequest instanceof PostgresContextSummaryRequest && effect.invocationAuthority().orElseThrow().operation().equals("RECONCILE"))
            nativeEffect(value,effect);
        else boundReadAuthority(value,effect);
        var locked=lockOrigin(c,value);
        Row row=workById(c,locked.head.text("session_id"),selected.workId());sameWork(row,selected,value);
        if(!effect.effectId().equals(row.text("read_effect_id")))throw fail(Reason.INTEGRITY_FAILURE);
        var evidence=evidence(c,locked.head,"COMMAND",row.text("prepare_command_id"));var documents=new EvidenceDocuments(evidence);
        PostgresContextWorkRequest request=readRequest(documents,row);
        if(!request.equals(expectedRequest)||!request.origin().equals(value)
                ||!request.commandId().equals(row.text("prepare_command_id")))throw fail(Reason.INTEGRITY_FAILURE);
        String inputRef=documents.save(new DurableContextFrame(1,value,DurableContextFrame.Route.READ,selected,null,null,null,null));
        var original=evidence.receipt(value.runId(),effect.effectId(),"context-read",inputRef);
        if(original.isPresent())return documents.read(original.orElseThrow(),DurableContextProcessActions.ReadObservation.class).observation();
        boolean succeeded=disposition==Disposition.CANDIDATE;
        if(succeeded!=(candidate!=null&&retrievalManifest!=null)||!succeeded&&(candidate!=null||retrievalManifest!=null))throw fail(Reason.INTEGRITY_FAILURE);
        String candidateRef=null,manifestRef=null;long materialBytes=0;
        if(succeeded) {
            if(candidate.byteLength()>request.limits().maxCandidateBytes())throw fail(Reason.CAPACITY_EXCEEDED);
            if(request instanceof PostgresContextSummaryRequest){
                candidateRef=PostgresSessionMaterials.retain(c,settings,locked.head.text("command_scope_ref"),"COMMAND",row.text("prepare_command_id"),"cfa.context-summary/1",candidate.bytes()).substring(7);
                if(!Arrays.equals(retrievalManifest.bytes(),PostgresSessionMaterials.read(c,settings,"sha256:"+row.text("source_manifest_ref"),"cfa.context-source/1")))throw fail(Reason.INTEGRITY_FAILURE);
                manifestRef=row.text("source_manifest_ref");materialBytes=candidate.byteLength();
            }else{
                candidateRef=PostgresSessionMaterials.retain(c,settings,locked.head.text("command_scope_ref"),"COMMAND",row.text("prepare_command_id"),"cfa.retrieved-context/1",candidate.bytes()).substring(7);
                String retrievalRef=PostgresSessionMaterials.retain(c,settings,locked.head.text("command_scope_ref"),"COMMAND",row.text("prepare_command_id"),"cfa.retrieval-manifest/1",retrievalManifest.bytes()).substring(7);
                var combined=InternalMaterialCodec.encode(Map.of("schema","cfa.context-retrieval-source/1","originalSourceRef","sha256:"+row.text("source_manifest_ref"),"retrievalManifestRef","sha256:"+retrievalRef),8192);
                manifestRef=PostgresSessionMaterials.retain(c,settings,locked.head.text("command_scope_ref"),"COMMAND",row.text("prepare_command_id"),"cfa.context-retrieval-source/1",combined.bytes()).substring(7);
                materialBytes=Math.addExact(candidate.byteLength(),Math.addExact(retrievalManifest.byteLength(),combined.byteLength()));
            }
        }
        var details=new Captured(1,selected.requestRef(),effect.effectId(),disposition,manifestRef,candidateRef,observedAt);
        String detailRef=documents.save(request instanceof PostgresContextSummaryRequest?new SummaryCaptured(1,details,failureCode):details);
        var observation=new Observation(disposition,detailRef,candidateRef,observedAt);
        String observationRef=documents.save(new DurableContextProcessActions.ReadObservation(1,value,selected,inputRef,effect.effectId(),observation));
        long retained=Math.addExact(materialBytes,evidence.retainedBytes());
        if(retained>locked.head.number("max_context_retained_bytes")-locked.head.number("context_retained_bytes"))throw fail(Reason.CAPACITY_EXCEEDED);
        update(c,"UPDATE cfa_durable_session_head SET context_retained_bytes=context_retained_bytes+? WHERE scope_id=? AND session_id=?",retained,scope,locked.head.text("session_id"));
        update(c,"UPDATE cfa_durable_context_work SET retained_bytes=retained_bytes+? WHERE scope_id=? AND session_id=? AND work_id=?",retained,scope,locked.head.text("session_id"),selected.workId());
        evidence.confirm(value.runId(),effect.effectId(),"context-read",inputRef,observationRef);
        return observation;
    }

    /** Summary-only envelope preserves the original accepted model failure code without changing Retrieval evidence bytes. */
    public record SummaryCaptured(int schemaVersion,Captured captured,String failureCode){
        public SummaryCaptured{
            if(schemaVersion!=1)throw new IllegalArgumentException("Unknown Summary capture schema");
            Objects.requireNonNull(captured);
            if(failureCode!=null){WireScalars.opaqueRef(failureCode,"failureCode");if(captured.disposition()!=Disposition.FAILED)throw new IllegalArgumentException("Summary failure association");}
        }
    }

    public record Captured(int schemaVersion,String requestRef,String readEffectId,Disposition disposition,
            String sourceManifestRef,String candidateRef,Instant observedAt) {
        public Captured {
            if(schemaVersion!=1)throw new IllegalArgumentException("Unknown Context capture schema");
            EvidenceDigests.require(requestRef);UUID.fromString(readEffectId);Objects.requireNonNull(disposition);Objects.requireNonNull(observedAt);
            if(disposition==Disposition.CANDIDATE?(sourceManifestRef==null||candidateRef==null):(sourceManifestRef!=null||candidateRef!=null))throw new IllegalArgumentException("Context capture fields");
            if(sourceManifestRef!=null)EvidenceDigests.require(sourceManifestRef);if(candidateRef!=null)EvidenceDigests.require(candidateRef);
        }
    }

    /** A callback retains a previously admitted read; it grants no new dispatch authority. */
    static void boundReadAuthority(Origin origin,DurableEffectContext effect) {
        var original=effect.invocationAuthority().orElseThrow(()->fail(Reason.INTEGRITY_FAILURE));
        if(!origin.runId().equals(original.runId())||!effect.effectId().equals(original.effectId())
                ||!"DISPATCH".equals(original.operation())||original.dispatchAttemptNo()!=1)throw fail(Reason.INTEGRITY_FAILURE);
    }
    static void requireControllerProcess(String code,String type,byte[] bytes) {
        var definition=DurableManagedProcess.DEFINITION;
        if(!definition.code().equals(code)||!definition.modelType().name().equals(type)
                ||!Arrays.equals(CONTROLLER_DEFINITION,bytes))throw fail(Reason.INTEGRITY_FAILURE);
    }
    private static byte[] controllerDefinition() {
        try(var input=DurableManagedProcess.class.getClassLoader().getResourceAsStream(DurableManagedProcess.DEFINITION.resourcePath())) {
            if(input==null)throw new IllegalStateException("Bundled Managed process unavailable");
            return input.readAllBytes();
        }catch(IOException failure){throw new IllegalStateException("Bundled Managed process unavailable",failure);}
    }

    private Row ownedHead(Connection c,TrustedOwner owner,SessionRef session)throws SQLException {
        owner.require(TrustedOwner.Action.READ);
        var row=one(c,"SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=? AND command_scope_ref=? FOR NO KEY UPDATE",scope,session.sessionId(),session.scope());
        if(!owner.ownerBindingRef().substring(7).equals(row.text("owner_binding_ref")))throw fail(Reason.UNAUTHORIZED);
        return row;
    }
    private Locked lockOrigin(Connection c,Origin value)throws SQLException {
        Row discovered=one(c,"SELECT session_id FROM cfa_durable_admission WHERE scope_id=? AND run_id=?",scope,UUID.fromString(value.runId()));
        Row head=one(c,"SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=? FOR NO KEY UPDATE",scope,discovered.text("session_id"));
        Locked locked=lockRun(c,head,value.runId());
        if(!value.equals(origin(c,head,locked.turn,locked.admission))||locked.admission.value("source_release_basis_ref")!=null)
            throw fail(Reason.INTEGRITY_FAILURE);
        return locked;
    }
    private Locked lockRun(Connection c,Row head,String run)throws SQLException {
        Row turn=one(c,"SELECT * FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND run_id=? FOR UPDATE",scope,head.text("session_id"),UUID.fromString(run));
        Row admission=one(c,"SELECT * FROM cfa_durable_admission WHERE scope_id=? AND session_id=? AND run_id=? FOR UPDATE",scope,head.text("session_id"),UUID.fromString(run));
        return new Locked(head,turn,admission);
    }
    private Origin origin(Connection c,Row head,Row turn,Row admission)throws SQLException {
        if(admission.text("context_origin_ref")==null)throw fail(Reason.UNSUPPORTED);
        Origin value=new EvidenceDocuments(evidence(c,head,"TURN",turn.text("turn_id"))).read(admission.text("context_origin_ref"),Origin.class);
        if(!value.runId().equals(admission.text("run_id"))||!value.deadline().equals(admission.instant("context_deadline")))throw fail(Reason.INTEGRITY_FAILURE);
        return value;
    }
    private PostgresContextEvidence evidence(Connection c,Row head,String kind,String owner)throws SQLException {
        return new PostgresContextEvidence(c,settings,head.text("command_scope_ref"),kind,owner);
    }
    private Row work(Connection c,String session,String command,boolean lock)throws SQLException {
        return one(c,"SELECT * FROM cfa_durable_context_work WHERE scope_id=? AND session_id=? AND prepare_command_id=?"+(lock?" FOR UPDATE":""),scope,session,command);
    }
    private Row workById(Connection c,String session,String id)throws SQLException {
        return one(c,"SELECT * FROM cfa_durable_context_work WHERE scope_id=? AND session_id=? AND work_id=? FOR UPDATE",scope,session,id);
    }
    private static Work selectedWork(Row row){return new Work(row.text("work_id"),row.text("request_ref"),row.instant("deadline"),null);}
    private static void sameWork(Row row,Work work,Origin origin){if(!selectedWork(row).equals(work)||!origin.runId().equals(row.text("origin_run_id")))throw fail(Reason.INTEGRITY_FAILURE);}
    private static boolean pending(Row row){return "QUEUED".equals(row.text("execution"))||"RUNNING".equals(row.text("execution"));}
    private long bump(Connection c,String session)throws SQLException {
        return one(c,"UPDATE cfa_durable_session_head SET revision=revision+1 WHERE scope_id=? AND session_id=? RETURNING revision",scope,session).number("revision");
    }
    private void expireQueued(Connection c,Locked locked,Instant now)throws SQLException {
        var expired=rows(c,"SELECT * FROM cfa_durable_context_work WHERE scope_id=? AND origin_run_id=? AND execution='QUEUED' AND deadline<=? ORDER BY prepare_command_id FOR UPDATE",scope,locked.admission.value("run_id"),now);
        for(Row row:expired){long revision=bump(c,locked.head.text("session_id"));update(c,"UPDATE cfa_durable_context_work SET execution='FAILED',failure_code='CONTEXT_EXPIRED',revision=? WHERE scope_id=? AND session_id=? AND work_id=?",revision,scope,locked.head.text("session_id"),row.text("work_id"));
            update(c,"UPDATE cfa_durable_session_head SET context_pending_count=context_pending_count-1 WHERE scope_id=? AND session_id=?",scope,locked.head.text("session_id"));event(c,locked.head.text("session_id"),revision,"CONTEXT_EXPIRED",facts(row.text("work_id")));}
    }
    private void event(Connection c,String session,long revision,String kind,byte[] bytes)throws SQLException {
        update(c,"INSERT INTO cfa_durable_session_revision_fact(scope_id,session_id,revision,kind,fact_bytes,fact_digest) VALUES(?,?,?,?,?,?)",scope,session,revision,kind,bytes,sha(bytes));
    }
    private static void requireBounds(Row row,ContextLimits limits){if(row.number("max_context_preparations")!=limits.maxPreparations()||row.number("max_context_pending")!=limits.maxPendingPreparations()||row.number("max_context_retained_bytes")!=limits.maxRetainedCandidateBytes())throw fail(Reason.INTEGRITY_FAILURE);}
    static void nativeEffect(Origin origin,DurableEffectContext effect){var actual=effect.invocationAuthority().orElseThrow(()->fail(Reason.INTEGRITY_FAILURE));if(EffectInvocation.current().orElse(null)!=actual||!origin.runId().equals(actual.runId())||!effect.effectId().equals(actual.effectId()))throw fail(Reason.INTEGRITY_FAILURE);}
    private static void transaction(Connection c)throws SQLException {if(c.getAutoCommit()||c.isReadOnly())throw new IllegalArgumentException("Original writable Session transaction required");}
    private static byte[] source(PostgresContextWorkRequest request,String ref){
        if(request instanceof PostgresContextRequest retrieval)return retrievalSource(retrieval,ref);
        var summary=(PostgresContextSummaryRequest)request;
        return PostgresSessionMaterials.canonical(Map.of("schema","cfa.context-source/1","operation",MemoryCodec.command(request.command()),
                "policyId",request.policyId(),"generation",request.policyGeneration(),"sourceMessages",summary.sourceCut().prefix().stream()
                .map(SourceMessageDigests::messageDigest).toList(),
                "sourceRoots",List.of("sha256:"+summary.sourceCut().selectedProofRef()),"contextRevision",Long.toString(request.expectedContextRevision()),
                "requestRef","sha256:"+ref,"logicalCallId",summary.logicalCallId()));
    }
    private static byte[] retrievalSource(PostgresContextRequest request,String ref){return PostgresSessionMaterials.canonical(Map.of("schema","cfa.context-origin/1","requestRef","sha256:"+ref,"operation",MemoryCodec.command(request.command()),"policyId",request.policyId(),"policyGeneration",request.policyGeneration(),"sources",request.sources().stream().map(s->Map.of("sourceId",s.id(),"generation",s.generation())).toList(),"contextRevision",Long.toString(request.expectedContextRevision()),"historyHead",Long.toString(request.expectedHistoryHead())));}
    private record Locked(Row head,Row turn,Row admission){}
}
