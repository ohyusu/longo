package io.github.ohyusu.longo.durable.postgres;

import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.*;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority.*;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.protocol.*;
import io.github.ohyusu.longo.durable.runtime.DurableAgentManagedRuntime;
import io.github.ohyusu.longo.durable.runtime.DurableAgentManagedRuntime.ResultSelection;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.protocol.runtime.AgentRunLimitsCodec;
import io.github.ohyusu.longo.harness.step.SourceMessageDigests;
import java.sql.*;
import java.time.Instant;
import java.util.*;

/** Original collected Tool messages retain Child provenance independently of a later Step selection. @hidden */
final class PostgresChildSelections {
    private final PostgresDurableAgentProtocol protocol;
    private final SessionContractSettings settings;
    private final PostgresSessionChildren children;
    PostgresChildSelections(PostgresDurableAgentProtocol protocol,SessionContractSettings settings,PostgresSessionChildren children) {
        this.protocol=protocol;this.settings=settings;this.children=children;
    }
    record Source(PreparedCollect prepared,PostgresChildController.CollectRequest request,
            DurableAgentProcessActions.CollectObservation collected,String acceptEffectId,
            AgentMessage message,long messagePosition,String originalToolResultRef,Row work) {}
    record Locked(PostgresSessionChildren.LockedOrigin parent,List<Source> sources,boolean materialize) {}
    record AdoptionProof(int schemaVersion,String schema,String runId,String parentTurnId,String commandScope,String workCommandId,String linkCommandId,long goalRevision,
            String requestRef,String collectEffectId,String callId,String acceptEffectId,String toolResultRef,String collectRequestRef,String deliveryRef,
            String inputFrameRef,String observationRef,String resultRef,String sourceProofRef,String stepRef,String messageId,
            String messageDigest,long messageIndex,Instant adoptedAt) {
        AdoptionProof {
            if(schemaVersion!=1||!"cfa.pg-child-adoption/1".equals(schema)||goalRevision<1||messageIndex<0)throw integrity();
            UUID.fromString(runId);Objects.requireNonNull(parentTurnId);CommandRef.of(commandScope,workCommandId);CommandRef.of(commandScope,linkCommandId);
            for(String ref:List.of(requestRef,toolResultRef,collectRequestRef,deliveryRef,inputFrameRef,observationRef,resultRef,sourceProofRef,stepRef,messageDigest))
                io.github.ohyusu.longo.durable.evidence.EvidenceDigests.require(ref);
            Objects.requireNonNull(adoptedAt);
        }
    }
    Locked lock(Connection c,PostgresManagedRuntime.Origin original,ResultSelection selection)throws SQLException {
        var parent=origin(c,original);var docs=documents(c,parent);List<Source> sources=new ArrayList<>();
        if("tool".equals(selection.operation())) {
            Row choice=optional(c,"SELECT * FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND effect_id=? AND operation='child-collect-prepare' AND request_digest=?",
                    settings.storageNamespaceRef(),selection.input().runId(),selection.effectId(),selection.input().frameRef());
            if(choice!=null) {
                var prepared=docs.read(choice.text("result_digest"),CollectChoice.class).prepared();
                if(prepared!=null)sources.add(source(c,parent,docs,prepared,selection.observed(),null));
            }
        }
        if(!selection.observed().currentStep().isEmpty())
            sources.addAll(inherited(c,parent,docs,original,documents(c,parent).read(selection.input().frameRef(),DurableAgentFrame.class),selection.observed()));
        return new Locked(parent,List.copyOf(sources),"materialize".equals(selection.operation()));
    }
    private List<Source> inherited(Connection c,PostgresSessionChildren.LockedOrigin parent,EvidenceDocuments docs,
            PostgresManagedRuntime.Origin original,DurableAgentFrame input,DurableAgentFrame frame)throws SQLException {
        List<Source> sources=new ArrayList<>();
        var step=originalStep(c,parent,docs,original,frame);
        // selectResult verified this observed frame against the original SUBMIT before entering lock().
        var committed=messages(input);int bound=AgentRunLimitsCodec.decode(frame.runLimits()).maxToolCalls();
        visitCollectedTools(c,settings,parent,docs,bound,collected -> {
            if(collected.message()==null)return;
            Source source=source(c,parent,docs,collected.prepared(),collected.observed(),collected.selected());
            if(!collected.message().equals(source.message()))throw integrity();
            int position=exactPosition(committed,source.message());
            if(position>=0&&exactPosition(step.messages(),source.message())>=0)
                sources.add(new Source(source.prepared(),source.request(),source.collected(),source.acceptEffectId(),source.message(),position,collected.resultRef(),source.work()));
        });
        if(input.invocationHistory()!=null&&input.invocationHistory().snapshotHead()>0) {
            var history=PostgresForkHistory.readPrefix(c,protocol.scope(),settings,parent.parent().sessionRef(),input.invocationHistory().snapshotHead());
            for(Source source:historical(c,history,messages(input)))
                if(sources.stream().noneMatch(old->old.request().work().equals(source.request().work())))sources.add(source);
        }
        return List.copyOf(sources);
    }

    /** A retained original Tool message needs its source even if the next Step was never selected. */
    private record CollectedTool(PreparedCollect prepared,DurableAgentFrame observed,DurableAgentFrame selected,
            String resultRef,AgentMessage message) {}
    @FunctionalInterface
    private interface CollectedToolConsumer { void accept(CollectedTool collected)throws SQLException; }
    /** Decode and consume one original collection in the caller's transaction, without retaining every full frame. */
    private static void visitCollectedTools(Connection c,SessionContractSettings settings,
            PostgresSessionChildren.LockedOrigin parent,EvidenceDocuments docs,int bound,CollectedToolConsumer consumer)throws SQLException {
        String run=parent.turn().text("run_id");
        var choices=rows(c,"SELECT * FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND operation='child-collect-prepare' ORDER BY effect_id LIMIT ?",
                settings.storageNamespaceRef(),run,bound+1);
        if(choices.size()>bound)throw integrity();
        for(Row choice:choices) {
            var prepared=docs.read(choice.text("result_digest"),CollectChoice.class).prepared();
            if(prepared==null)continue;
            if(!run.equals(prepared.runId())||!prepared.toolEffectId().equals(choice.text("effect_id"))
                    ||!prepared.inputFrameRef().equals(choice.text("request_digest")))throw integrity();
            Row selected=optional(c,"SELECT * FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND effect_id=? AND operation='tool:result' AND request_digest=?",
                    settings.storageNamespaceRef(),run,prepared.toolEffectId(),prepared.inputFrameRef());
            if(selected==null)continue;
            Row observed=one(c,"SELECT * FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND effect_id=? AND operation='tool' AND request_digest=?",
                    settings.storageNamespaceRef(),run,prepared.toolEffectId(),prepared.inputFrameRef());
            var proof=docs.read(selected.text("adoption_ref"),PostgresContextAdoptions.ResultProof.class);
            if(!proof.allowed())continue;
            checkSelectionProof(proof,parent,prepared.toolEffectId(),"tool",prepared.inputFrameRef(),observed.text("result_digest"),selected.text("result_digest"));
            var continuation=docs.read(selected.text("result_digest"),DurableAgentContinuation.class);
            var selectedFrame=docs.read(continuation.frameRef(),DurableAgentFrame.class);
            var tool=docs.read(observed.text("result_digest"),DurableAgentProcessActions.Observation.class).frame();
            var input=docs.read(prepared.inputFrameRef(),DurableAgentFrame.class);
            if(!run.equals(continuation.runId())||!run.equals(input.agentRunId())||!run.equals(tool.agentRunId())||!run.equals(selectedFrame.agentRunId())
                    ||!input.bindingDigest().equals(tool.bindingDigest())||!input.bindingDigest().equals(selectedFrame.bindingDigest())
                    ||!input.currentToolCall().equals(tool.currentToolCall()))throw integrity();
            var request=docs.read(prepared.requestRef(),PostgresChildController.CollectRequest.class);
            var call=AgentObservationCodec.decodeToolCall(tool.currentToolCall());
            if(request.schemaVersion()!=1||!run.equals(request.origin().runId())||!prepared.toolEffectId().equals(request.toolEffectId())
                    ||!prepared.inputFrameRef().equals(request.inputFrameRef())||!input.bindingDigest().equals(request.bindingDigest())
                    ||!call.id().value().equals(request.callId()))throw integrity();
            ToolResult value=AgentObservationCodec.decodeToolResult(tool.currentToolResult());
            AgentMessage message=originalToolMessage(request.callId(),value,messages(selectedFrame),
                    selectedFrame.stagedToolMessages().stream().map(AgentObservationCodec::decodeMessage).toList());
            consumer.accept(new CollectedTool(prepared,tool,selectedFrame,selected.text("result_digest"),message));
        }
    }

    /** Original collect/Tool proof owns history provenance; a Step selection is additional evidence. */
    private List<Source> historical(Connection c,PostgresForkHistory.History history,List<AgentMessage> selected)throws SQLException {
        var result=new ArrayList<Source>();var runs=new HashSet<String>();
        for(var fact:history.facts())if(runs.add(fact.runId())) {
            var parent=originalOrigin(c,fact.runId());
            if(!parent.parent().sessionRef().equals(fact.source()))throw integrity();
            var docs=documents(c,parent);
            visitCollectedTools(c,settings,parent,docs,PostgresForkHistory.MAX_FACTS,collected -> {
                AgentMessage message=collected.message();
                if(message==null||exactPosition(history.messages(),message)<0)return;
                int position=exactPosition(selected,message);if(position<0)return;
                Source original=source(c,parent,docs,collected.prepared(),collected.observed(),collected.selected());
                if(!message.equals(original.message()))throw integrity();
                var source=new Source(original.prepared(),original.request(),original.collected(),original.acceptEffectId(),
                        message,position,collected.resultRef(),original.work());
                verifyHistoricalSelection(c,parent,docs,source);
                result.add(source);if(result.size()>PostgresForkHistory.MAX_FACTS)throw integrity();
            });
        }
        return List.copyOf(result);
    }

    private void verifyHistoricalSelection(Connection c,PostgresSessionChildren.LockedOrigin parent,
            EvidenceDocuments docs,Source source)throws SQLException {
        Row work=source.work();if(work.text("adoption_ref")==null)return;
        var proof=docs.read(work.text("adoption_ref"),AdoptionProof.class);
        if(!proof.runId().equals(parent.turn().text("run_id"))||!proof.commandScope().equals(parent.parent().sessionRef().scope())
                ||!proof.parentTurnId().equals(parent.parent().turnId())||!proof.workCommandId().equals(work.text("work_command_id"))
                ||!proof.linkCommandId().equals(work.text("link_command_id"))||proof.goalRevision()!=work.number("goal_revision")
                ||!proof.requestRef().equals(work.text("request_ref")))throw integrity();
        // Repeated original collections can carry the same work in distinct Tool messages.
        if(!proof.messageId().equals(source.message().id().value()))return;
        if(!proof.messageDigest().equals(raw(SourceMessageDigests.messageDigest(source.message())))
                ||!proof.collectEffectId().equals(source.prepared().toolEffectId())||!proof.collectRequestRef().equals(source.prepared().requestRef())
                ||!proof.toolResultRef().equals(source.originalToolResultRef())||!proof.acceptEffectId().equals(source.acceptEffectId())
                ||!proof.callId().equals(source.request().callId())||!proof.deliveryRef().equals(source.collected().deliveryCutRef()))throw integrity();
        var selectedProof=docs.read(proof.sourceProofRef(),PostgresContextAdoptions.ResultProof.class);
        checkSelectionProof(selectedProof,parent,selectedProof.effectId(),"materialize",proof.inputFrameRef(),proof.observationRef(),proof.resultRef());
        Row materialized=one(c,"SELECT * FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND effect_id=? AND operation='materialize:result' AND request_digest=?",
                settings.storageNamespaceRef(),proof.runId(),selectedProof.effectId(),proof.inputFrameRef());
        if(!proof.resultRef().equals(materialized.text("result_digest"))||!proof.sourceProofRef().equals(materialized.text("adoption_ref")))throw integrity();
        Row materialization=one(c,"SELECT * FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND effect_id=? AND operation='materialize' AND request_digest=?",
                settings.storageNamespaceRef(),proof.runId(),selectedProof.effectId(),proof.inputFrameRef());
        if(!proof.observationRef().equals(materialization.text("result_digest"))||selectedProof.sourceFrameRef()==null)throw integrity();
        var originalStepFrame=docs.read(selectedProof.sourceFrameRef(),DurableAgentFrame.class);
        var originalResult=docs.read(proof.resultRef(),DurableAgentContinuation.class);
        if(!originalResult.runId().equals(proof.runId())||!originalStepFrame.equals(docs.read(originalResult.frameRef(),DurableAgentFrame.class))
                ||!originalStepFrame.equals(docs.read(proof.observationRef(),DurableAgentProcessActions.Observation.class).frame()))throw integrity();
        var step=DurableStepEvidence.decode(originalStepFrame.currentStep());
        var input=docs.read(proof.inputFrameRef(),DurableAgentFrame.class);
        if(!proof.runId().equals(input.agentRunId())||proof.messageIndex()>=messages(input).size()
                ||!messages(input).get(Math.toIntExact(proof.messageIndex())).equals(source.message())
                ||!proof.stepRef().equals(raw(step.stepDigest()))||exactPosition(step.messages(),source.message())<0)throw integrity();
    }
    private static void checkSelectionProof(PostgresContextAdoptions.ResultProof proof,PostgresSessionChildren.LockedOrigin parent,
            String effect,String operation,String input,String observation,String result) {
        if(!proof.allowed()||!proof.sessionId().equals(parent.parent().sessionRef().sessionId())||!proof.turnId().equals(parent.parent().turnId())
                ||!proof.runId().equals(parent.turn().text("run_id"))||!proof.effectId().equals(effect)||!proof.operation().equals(operation)
                ||!proof.inputFrameRef().equals(input)||!proof.observationRef().equals(observation)||!proof.resultRef().equals(result))throw integrity();
    }
    private PostgresSessionChildren.LockedOrigin originalOrigin(Connection c,String run)throws SQLException {
        return originalOrigin(c,protocol.scope(),run);
    }
    private static PostgresSessionChildren.LockedOrigin originalOrigin(Connection c,String domain,String run)throws SQLException {
        // Ancestors are immutable provenance. Do not acquire another Session lock after the current source head.
        Row admission=one(c,"SELECT * FROM cfa_durable_admission WHERE scope_id=? AND run_id=?",domain,UUID.fromString(run));
        Row head=one(c,"SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=?",domain,admission.text("session_id"));
        Row turn=one(c,"SELECT * FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND run_id=?",domain,head.text("session_id"),UUID.fromString(run));
        return new PostgresSessionChildren.LockedOrigin(TurnRef.of(SessionRef.of(head.text("command_scope_ref"),head.text("session_id")),turn.text("turn_id")),head,turn,admission);
    }
    static boolean requiresBinding(Connection c,String domain,SessionContractSettings settings,PostgresForkHistory.Snapshot history)throws SQLException {
        var seen=new HashSet<String>();
        for(var fact:history.facts())if(seen.add(fact.runId())) {
            var parent=originalOrigin(c,domain,fact.runId());
            if(!parent.parent().sessionRef().equals(fact.source()))throw integrity();
            var docs=new EvidenceDocuments(new PostgresContextEvidence(c,settings,fact.sourceScope(),"TURN",parent.parent().turnId()));
            boolean[] required={false};
            visitCollectedTools(c,settings,parent,docs,PostgresForkHistory.MAX_FACTS,collected -> {
                if(collected.message()!=null&&exactPosition(history.messages(),collected.message())>=0)required[0]=true;
            });
            // Preserve validation of the entire original Run, including receipts after the first match.
            if(required[0])return true;
        }
        return false;
    }
    void requireForkSources(Connection c,PostgresForkHistory.Snapshot history,io.github.ohyusu.longo.api.profile.EffectiveProfile target,TrustedOwner owner)throws SQLException {
        var sources=historical(c,history,history.messages());if(sources.isEmpty())return;
        if(!ManagedProfileCapabilities.child(target))throw new SessionAuthorityException(SessionAuthorityException.Reason.UNSUPPORTED);
        owner.require(TrustedOwner.Action.SUBMIT_CHILD);
        for(Source source:sources)requireSourceCurrent(c,source);
    }
    /** Provider reduction compacts the Step; provenance still comes from its original selected materialization. */
    private DurableStepEvidence originalStep(Connection c,PostgresSessionChildren.LockedOrigin parent,EvidenceDocuments docs,
            PostgresManagedRuntime.Origin original,DurableAgentFrame frame)throws SQLException {
        var current=DurableStepEvidence.decode(frame.currentStep());
        if(!current.conversation().isEmpty())return current; // A new materialization is not selected yet.
        int bound=AgentRunLimitsCodec.decode(frame.runLimits()).maxProviderTurns();
        var receipts=rows(c,"SELECT * FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND operation='materialize:result' ORDER BY effect_id LIMIT ?",
                settings.storageNamespaceRef(),frame.agentRunId(),bound+1);
        if(receipts.size()>bound)throw integrity();
        DurableStepEvidence selectedStep=null;
        for(Row selectedReceipt:receipts) {
            if(selectedReceipt.text("adoption_ref")==null)continue;
            var proof=docs.read(selectedReceipt.text("adoption_ref"),PostgresContextAdoptions.ResultProof.class);
            if(!proof.sessionId().equals(parent.parent().sessionRef().sessionId())||!proof.turnId().equals(parent.parent().turnId())
                    ||!proof.runId().equals(frame.agentRunId())||!proof.effectId().equals(selectedReceipt.text("effect_id"))
                    ||!"materialize".equals(proof.operation())||!proof.inputFrameRef().equals(selectedReceipt.text("request_digest"))
                    ||!proof.resultRef().equals(selectedReceipt.text("result_digest")))throw integrity();
            Row observation=one(c,"SELECT request_digest,result_digest FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND effect_id=? AND operation='materialize'",
                    settings.storageNamespaceRef(),frame.agentRunId(),proof.effectId());
            if(!proof.inputFrameRef().equals(observation.text("request_digest"))||!proof.observationRef().equals(observation.text("result_digest")))throw integrity();
            if(!proof.allowed())continue;
            if(proof.sourceFrameRef()==null)throw integrity();
            var observed=docs.read(proof.observationRef(),DurableAgentProcessActions.Observation.class).frame();
            var source=docs.read(proof.sourceFrameRef(),DurableAgentFrame.class);
            var input=docs.read(proof.inputFrameRef(),DurableAgentFrame.class);
            var selected=docs.read(proof.resultRef(),DurableAgentContinuation.class);
            var selectedFrame=docs.read(selected.frameRef(),DurableAgentFrame.class);
            if(!source.equals(observed)||!source.equals(selectedFrame)||!selected.runId().equals(frame.agentRunId())
                    ||!input.agentRunId().equals(frame.agentRunId())||!input.bindingDigest().equals(frame.bindingDigest())
                    ||source.currentStep().isEmpty())throw integrity();
            selectedStep=selectOriginalStep(frame.agentRunId(),frame.bindingDigest(),current,selectedStep,
                    new SelectedStep(source.agentRunId(),source.bindingDigest(),DurableStepEvidence.decode(source.currentStep())));
        }
        if(selectedStep==null)throw integrity();return selectedStep;
    }
    record SelectedStep(String runId,String bindingDigest,DurableStepEvidence step) {}
    static DurableStepEvidence selectOriginalStep(String runId,String bindingDigest,DurableStepEvidence compact,
            DurableStepEvidence selected,SelectedStep original) {
        if(!compact.conversation().isEmpty())throw integrity();
        if(!runId.equals(original.runId())||!bindingDigest.equals(original.bindingDigest())||original.step().conversation().isEmpty())throw integrity();
        if(!original.step().compactAfterProvider().equals(compact))return selected;
        if(selected!=null)throw integrity();return original.step();
    }
    void beforeNewInvocation(Connection c,PostgresManagedRuntime.Origin original,DurableAgentFrame frame)throws SQLException {
        if(frame.currentStep().isEmpty())return;
        var parent=origin(c,original);var docs=documents(c,parent);
        requireCurrent(c,new Locked(parent,inherited(c,parent,docs,original,frame,frame),false));
    }
    void requireCurrent(Connection c,PostgresManagedRuntime.Origin original,ResultSelection selection,Locked locked)throws SQLException {
        requireCurrent(c,locked);
    }
    private void requireCurrent(Connection c,Locked locked)throws SQLException {
        if(locked.sources().isEmpty())return;
        try {
            children.requireParentCurrent(c,locked.parent(),TrustedOwner.Action.SUBMIT_CHILD);
            for(Source source:locked.sources()) {
                requireSourceCurrent(c,source);
            }
            children.requireParentCurrent(c,locked.parent(),TrustedOwner.Action.SUBMIT_CHILD);
        }catch(SessionAuthorityException denied) {
            if(denied.reason()==SessionAuthorityException.Reason.UNAUTHORIZED)throw refused("child.source-unavailable");throw denied;
        }
    }
    private void requireSourceCurrent(Connection c,Source source)throws SQLException {
                children.requireParentCurrent(c,originalOrigin(c,source.request().origin().runId()),TrustedOwner.Action.READ);
                Row current=one(c,"SELECT * FROM cfa_durable_child_work WHERE scope_id=? AND work_command_id=?",protocol.scope(),source.request().work().workCommand().commandId());
                if(current.text("settlement_ref")!=null||current.text("closure_ref")!=null)throw refused("child.work-unsettled");
                var target=children.targetFor(c,source.request().work());target.owner.require(TrustedOwner.Action.READ);
                var creation=PostgresSessionCommands.receipt(one(c,"SELECT c.* FROM cfa_durable_command c JOIN cfa_durable_child_link l ON l.creation_command_id=c.command_id WHERE l.scope_id=? AND l.link_command_id=?",protocol.scope(),source.request().work().linkCommand().commandId()));
                var child=((CommandReceipt.SessionCreated)creation.result()).sessionRef();
                var read=target.authority.readSession(c,target.owner,child);
                if(!read.observations().outputsDisclosable(c,target.owner,child))throw refused("child.source-unavailable");
                target.owner.require(TrustedOwner.Action.READ);
    }
    void adopt(Connection c,PostgresManagedRuntime.Origin original,ResultSelection selection,Locked locked,String selected,String proofRef)throws SQLException {
        if(!locked.materialize()||locked.sources().isEmpty())return;
        var docs=documents(c,locked.parent());var step=DurableStepEvidence.decode(selection.observed().currentStep());
        List<String> adopted=new ArrayList<>();Instant at=now(c);
        for(Source source:locked.sources()) {
            // Historical provenance stays owned by its original Run; reuse cannot select old work anew.
            if(!source.prepared().runId().equals(selection.input().runId()))continue;
            if(!source.request().origin().runId().equals(selection.input().runId())
                    ||!source.work().text("session_id").equals(locked.parent().parent().sessionRef().sessionId())
                    ||!source.work().text("parent_turn_id").equals(locked.parent().parent().turnId()))throw integrity();
            Row row=one(c,"SELECT * FROM cfa_durable_child_work WHERE scope_id=? AND work_command_id=? FOR UPDATE",protocol.scope(),source.request().work().workCommand().commandId());
            if(row.text("adoption_ref")!=null)continue;
            if(row.text("settlement_ref")!=null||row.text("closure_ref")!=null||source.messagePosition()<0)throw integrity();
            var work=source.request().work();
            var proof=new AdoptionProof(1,"cfa.pg-child-adoption/1",selection.input().runId(),locked.parent().parent().turnId(),work.workCommand().scope(),work.workCommand().commandId(),work.linkCommand().commandId(),work.goalRevision(),work.requestRef(),preparedEffect(source),source.request().callId(),source.acceptEffectId(),source.originalToolResultRef(),source.prepared().requestRef(),source.collected().deliveryCutRef(),selection.input().frameRef(),selection.observationRef(),selected,Objects.requireNonNull(proofRef),raw(step.stepDigest()),source.message().id().value(),raw(SourceMessageDigests.messageDigest(source.message())),source.messagePosition(),at);
            String ref=docs.save(proof);
            if(update(c,"UPDATE cfa_durable_child_work SET adoption_ref=? WHERE scope_id=? AND work_command_id=? AND adoption_ref IS NULL AND settlement_ref IS NULL",ref,protocol.scope(),work.workCommand().commandId())!=1)throw integrity();
            adopted.add(ref);
        }
        if(!adopted.isEmpty()) {
            long revision=one(c,"UPDATE cfa_durable_session_head SET revision=revision+1 WHERE scope_id=? AND session_id=? RETURNING revision",protocol.scope(),locked.parent().parent().sessionRef().sessionId()).number("revision");
            update(c,"UPDATE cfa_durable_submission SET child_work_revision=child_work_revision+1 WHERE scope_id=? AND session_id=? AND turn_id=?",protocol.scope(),locked.parent().parent().sessionRef().sessionId(),locked.parent().parent().turnId());
            byte[] bytes=InternalMaterialCodec.encode(Map.of("schema","cfa.pg-child-adopted/1","turnId",locked.parent().parent().turnId(),"proofs",adopted),1_048_576).bytes();
            update(c,"INSERT INTO cfa_durable_session_revision_fact(scope_id,session_id,revision,kind,fact_bytes,fact_digest) VALUES(?,?,?,?,?,?)",protocol.scope(),locked.parent().parent().sessionRef().sessionId(),revision,"CHILD_ADOPTED",bytes,sha(bytes));
        }
    }
    void verify(Connection c,PostgresManagedRuntime.Origin original,DurableAgentContinuation input,String effect,String operation,String resultRef)throws SQLException {
        var parent=origin(c,original);var docs=documents(c,parent);var selected=docs.read(resultRef,DurableAgentContinuation.class);var frame=docs.read(selected.frameRef(),DurableAgentFrame.class);
        if(frame.done()&&frame.outcome().termination()==io.github.ohyusu.longo.api.runtime.RunTermination.COMPLETED) {
            if(!resultRef.equals(parent.turn().text("child_success_result_ref"))||!Boolean.TRUE.equals(parent.turn().value("child_admission_closed")))throw integrity();
            if(!rows(c,"SELECT work_command_id FROM cfa_durable_child_work WHERE scope_id=? AND session_id=? AND parent_turn_id=? AND adoption_ref IS NULL",protocol.scope(),parent.parent().sessionRef().sessionId(),parent.parent().turnId()).isEmpty())throw integrity();
        }
        for(Row work:rows(c,"SELECT * FROM cfa_durable_child_work WHERE scope_id=? AND session_id=? AND parent_turn_id=? AND adoption_ref IS NOT NULL",protocol.scope(),parent.parent().sessionRef().sessionId(),parent.parent().turnId())) {
            var proof=docs.read(work.text("adoption_ref"),AdoptionProof.class);
            if(!proof.workCommandId().equals(work.text("work_command_id"))||!proof.runId().equals(input.runId())||!proof.requestRef().equals(work.text("request_ref"))||proof.goalRevision()!=work.number("goal_revision"))throw integrity();
            if(!proof.commandScope().equals(parent.parent().sessionRef().scope())||!proof.linkCommandId().equals(work.text("link_command_id"))||!proof.parentTurnId().equals(parent.parent().turnId()))throw integrity();
            Row choice=one(c,"SELECT * FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND effect_id=? AND operation='child-collect-prepare'",settings.storageNamespaceRef(),input.runId(),proof.collectEffectId());
            var prepared=docs.read(choice.text("result_digest"),CollectChoice.class).prepared();
            if(prepared==null||!prepared.requestRef().equals(proof.collectRequestRef()))throw integrity();
            Row toolReceipt=one(c,"SELECT * FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND effect_id=? AND operation='tool:result' AND request_digest=?",settings.storageNamespaceRef(),input.runId(),proof.collectEffectId(),prepared.inputFrameRef());
            if(!proof.toolResultRef().equals(toolReceipt.text("result_digest")))throw integrity();
            var toolSelected=docs.read(proof.toolResultRef(),DurableAgentContinuation.class);
            var toolObserved=one(c,"SELECT result_digest FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND effect_id=? AND operation='tool' AND request_digest=?",settings.storageNamespaceRef(),input.runId(),proof.collectEffectId(),prepared.inputFrameRef());
            var source=source(c,parent,docs,prepared,docs.read(toolObserved.text("result_digest"),DurableAgentProcessActions.Observation.class).frame(),docs.read(toolSelected.frameRef(),DurableAgentFrame.class));
            if(source.message()==null||!proof.acceptEffectId().equals(source.acceptEffectId())||!proof.callId().equals(source.request().callId())||!proof.messageId().equals(source.message().id().value())||!proof.messageDigest().equals(raw(SourceMessageDigests.messageDigest(source.message())))||!proof.deliveryRef().equals(source.collected().deliveryCutRef()))throw integrity();
            if(!proof.resultRef().equals(resultRef))continue;
            if(!"materialize".equals(operation)||!proof.inputFrameRef().equals(input.frameRef()))throw integrity();
            Row receipt=one(c,"SELECT * FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND effect_id=? AND operation='materialize:result'",settings.storageNamespaceRef(),input.runId(),effect);
            if(!proof.sourceProofRef().equals(receipt.text("adoption_ref"))||!proof.resultRef().equals(receipt.text("result_digest")))throw integrity();
            var step=DurableStepEvidence.decode(frame.currentStep());if(!raw(step.stepDigest()).equals(proof.stepRef()))throw integrity();
            var inputFrame=docs.read(input.frameRef(),DurableAgentFrame.class);var committed=messages(inputFrame);
            if(proof.messageIndex()>=committed.size())throw integrity();var message=committed.get(Math.toIntExact(proof.messageIndex()));
            if(!message.id().value().equals(proof.messageId())||!raw(SourceMessageDigests.messageDigest(message)).equals(proof.messageDigest())||exactPosition(step.messages(),message)<0)throw integrity();
        }
    }
    private Source source(Connection c,PostgresSessionChildren.LockedOrigin parent,EvidenceDocuments docs,PreparedCollect prepared,DurableAgentFrame tool,DurableAgentFrame selected)throws SQLException {
        var request=docs.read(prepared.requestRef(),PostgresChildController.CollectRequest.class);
        if(!request.origin().runId().equals(parent.turn().text("run_id"))||!prepared.toolEffectId().equals(request.toolEffectId())||!prepared.inputFrameRef().equals(request.inputFrameRef()))throw integrity();
        Row row=one(c,"SELECT * FROM cfa_durable_child_work WHERE scope_id=? AND session_id=? AND parent_turn_id=? AND work_command_id=?",protocol.scope(),parent.parent().sessionRef().sessionId(),parent.parent().turnId(),request.work().workCommand().commandId());
        children.targetFor(c,request.work());
        var accepts=rows(c,"SELECT * FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND operation='child-collect-accept' AND request_digest=? LIMIT 2",settings.storageNamespaceRef(),prepared.runId(),prepared.inputFrameRef());
        if(accepts.size()!=1)throw integrity();Row accept=accepts.get(0);
        var collected=docs.read(accept.text("result_digest"),DurableAgentProcessActions.CollectObservation.class);
        var pg=one(c,"SELECT * FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND effect_id=? AND operation='pg-child-collect' AND request_digest=?",settings.storageNamespaceRef(),prepared.runId(),accept.text("effect_id"),prepared.requestRef());
        var value=docs.read(pg.text("result_digest"),PostgresChildController.CollectedValue.class);
        if(!prepared.equals(collected.prepared())||!value.result().equals(collected.result())||!value.deliveryCutRef().equals(collected.deliveryCutRef())||!value.observedAt().equals(collected.observedAt())||!tool.currentToolResult().equals(collected.result()))throw integrity();
        if(request.schemaVersion()!=1||!prepared.runId().equals(request.origin().runId())||prepared.deadline().isAfter(request.work().deadline())||prepared.deadline().isAfter(request.origin().deadline()))throw integrity();
        var inputFrame=docs.read(prepared.inputFrameRef(),DurableAgentFrame.class);
        if(!inputFrame.agentRunId().equals(prepared.runId())||!inputFrame.currentToolCall().equals(tool.currentToolCall())||!inputFrame.bindingDigest().equals(request.bindingDigest()))throw integrity();
        var call=AgentObservationCodec.decodeToolCall(tool.currentToolCall());if(!call.id().value().equals(request.callId())||!tool.bindingDigest().equals(request.bindingDigest()))throw integrity();
        ToolResult result=AgentObservationCodec.decodeToolResult(collected.result());AgentMessage message=null;
        if(result.outcome()==ToolResult.Outcome.SUCCEEDED) {
            if(!collected.deliveryCutRef().equals(row.text("delivery_ref")))throw integrity();
            var delivery=PostgresChildDelivery.decode(PostgresSessionMaterials.read(c,settings,"sha256:"+row.text("delivery_ref"),"cfa.pg-child-delivery/1"));
            var payload=new LinkedHashMap<String,Object>(ChildWorkCodec.delivery(delivery));payload.put("workCommand",ChildWorkCodec.command(request.work().workCommand()));payload.put("goalRevision",Long.toString(request.work().goalRevision()));
            var expected=ToolResult.successStructured(delivery.text(),new String(InternalMaterialCodec.encode(payload,4_194_304).bytes(),java.nio.charset.StandardCharsets.UTF_8));
            if(!AgentObservationCodec.encodeToolResult(expected).equals(collected.result()))throw integrity();
            if(selected!=null)message=originalToolMessage(request.callId(),expected,messages(selected),
                    selected.stagedToolMessages().stream().map(AgentObservationCodec::decodeMessage).toList());
        }
        return new Source(prepared,request,collected,accept.text("effect_id"),message,-1,null,row);
    }
    /** Recovers exactly the original result message, including a not-yet-committed Tool batch. */
    static AgentMessage originalToolMessage(String callId,ToolResult result,List<AgentMessage> transcript,List<AgentMessage> staged) {
        if(result.outcome()!=ToolResult.Outcome.SUCCEEDED)return null;
        var all=new ArrayList<>(transcript);all.addAll(staged);
        var matches=all.stream().filter(m->m.role()==MessageRole.TOOL
                &&m.inResponseTo().map(id->id.value().equals(callId)).orElse(false)
                &&m.toolResultPayload().filter(result.payload()::equals).isPresent()).toList();
        if(matches.size()!=1)throw integrity();
        return matches.get(0);
    }
    private PostgresSessionChildren.LockedOrigin origin(Connection c,PostgresManagedRuntime.Origin original)throws SQLException {
        Row admission=one(c,"SELECT * FROM cfa_durable_admission WHERE scope_id=? AND run_id=?",protocol.scope(),UUID.fromString(original.invocation.runId()));
        var documents=new EvidenceDocuments(new PostgresContextEvidence(c,settings,original.invocation.sessionRef().scope(),"TURN",original.invocation.turnRef().turnId()));
        return children.lockOrigin(c,documents.read(admission.text("child_origin_ref"),Origin.class));
    }
    private EvidenceDocuments documents(Connection c,PostgresSessionChildren.LockedOrigin parent)throws SQLException{return new EvidenceDocuments(new PostgresContextEvidence(c,settings,parent.parent().sessionRef().scope(),"TURN",parent.parent().turnId()));}
    static ChildWorkResponse.Adoption publicAdoption(AdoptionProof proof) {
        return new ChildWorkResponse.Adoption(proof.runId(),proof.callId(),proof.messageId(),
                new ChildWorkResponse.RunTranscript(Math.addExact(proof.messageIndex(),1)),proof.stepRef(),proof.adoptedAt());
    }
    private static String preparedEffect(Source source){return source.prepared().toolEffectId();}
    private static List<AgentMessage> messages(DurableAgentFrame frame){return AgentObservationCodec.decodeMessages(frame.agentState().get("messages"));}
    static int exactPosition(List<AgentMessage> messages,AgentMessage exact){int index=-1;for(int i=0;i<messages.size();i++)if(messages.get(i).id().equals(exact.id())){if(index!=-1||!messages.get(i).equals(exact))throw integrity();index=i;}return index;}
    private static String raw(String ref){return ref.startsWith("sha256:")?ref.substring(7):ref;}
    private static Row optional(Connection c,String sql,Object...values)throws SQLException{var found=rows(c,sql,values);if(found.size()>1)throw integrity();return found.isEmpty()?null:found.get(0);}
    private static List<Row> rows(Connection c,String sql,Object...values)throws SQLException{return PostgresChildController.rows(c,sql,values);}
    private static SessionAuthorityException integrity(){return new SessionAuthorityException(SessionAuthorityException.Reason.INTEGRITY_FAILURE);}
    private static DurableAgentManagedRuntime.ExecutionRefused refused(String code){return new DurableAgentManagedRuntime.ExecutionRefused(code);}
}
