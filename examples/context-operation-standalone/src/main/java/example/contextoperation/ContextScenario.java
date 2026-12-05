package example.contextoperation;

import static example.contextoperation.OperationFixture.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** API-only consumer. The caller supplies an already configured owner via Direct or HTTP SessionAccess. */
public final class ContextScenario {
    private ContextScenario() {}
    @FunctionalInterface public interface MaterialReader { byte[] read(String scope, String digest) throws Exception; }
    private static final String FINAL_TASK = "CONTEXT_CASE adopt\nUse the currently provided evidence plus the complete suffix; report original middle value and suffix invoice date.";

    /** Runs the same original Session trajectory through the supplied public access.
     * The external SSE peer controls actual response barriers using the control directory.
     * This does not install, emulate or bypass any Context runtime implementation.
     */
    public static Map<String,Object> run(SessionAccess access, String summaryPolicyId, Path control, Path evidence, MaterialReader materials) throws Exception {
        Files.createDirectories(control);Files.createDirectories(evidence);
        var turns=new ArrayList<Map<String,Object>>();var phases=new ArrayList<Map<String,Object>>();
        var parent=await(access.creationScope());
        var created=accepted(await(access.createSession(ParentScopeRef.of(parent.scope()),CreateSessionRequest.defaults(),CommandKey.of("context-session"))));
        write(evidence.resolve("create-receipt.json"),raw(CommandReceiptCodec.encode(created.receipt()).bytes()));
        try(var session=access.session(created.result().sessionRef())) {
            // P0: a complete original assistant/tool group and its actual public output bytes.
            var seed=submit(session,"seed","seed","Read the fixed document exactly once; retain its facts.",Optional.empty());
            var seeded=done(session,seed,evidence,"seed",turns);require(seeded.texts().contains("SEED_RECORDED"),"SEED_ACK");
            require(seeded.outputs().stream().anyMatch(o->o.kind()==OutputRef.Kind.TOOL_RESULT),"ACTUAL_READ_RESULT_REQUIRED");
            phases.add(Map.of("phase","P0","originalToolResult",true));

            // P1: origin must be genuinely executing before its Run can admit the summary side call.
            var origin=submit(session,"origin","origin","Preserve the document; await the original response.",Optional.empty());
            waitFile(control.resolve("origin-entered.json"),Duration.ofSeconds(35));
            var originView=await(session.turn(origin.result().turnRef()));
            var bound=originView.turn().binding().executionRef().orElseThrow();
            var before=await(session.contextState());
            var request=new ContextPreparationRequest.Summary(origin.result().turnRef(),before.contextRevision(),before.committedHistoryHead(),summaryPolicyId,Optional.empty(),2048);
            CommandKey key=CommandKey.of("summary-original");
            var futures=new ArrayList<CompletionStage<CommandReply<CommandReceipt.ContextWorkAccepted>>>();
            for(int i=0;i<8;i++)futures.add(session.prepareContext(request,key));
            var replies=new ArrayList<CommandReply<CommandReceipt.ContextWorkAccepted>>();
            for(int i=0;i<futures.size();i++){
                var reply=await(futures.get(i));replies.add(reply);var row=new LinkedHashMap<String,Object>();row.put("index",i);row.put("lookupKey",reply.lookupRef().key().value());
                if(reply instanceof CommandReply.Accepted<?> value){row.put("branch","ACCEPTED");row.put("receipt",raw(CommandReceiptCodec.encode(value.receipt()).bytes()));}
                else if(reply instanceof CommandReply.Rejected<?> value){row.put("branch","REJECTED");row.put("code",value.error().code());row.put("admissionKnowledge",value.error().admissionKnowledge().name());}
                else if(reply instanceof CommandReply.AcceptanceUnconfirmed<?> value){row.put("branch","ACCEPTANCE_UNCONFIRMED");row.put("reason",value.reason().name());row.put("code",value.errorDeclaration().map(e->e.code()).orElse(""));}
                write(evidence.resolve("summary-reply-"+i+".json"),row);
            }
            var original=accepted(replies.get(0));
            for(var reply:replies)sameReceipt(original,accepted(reply));
            require(original.result().originRunId().value().equals(bound.id()),"SUMMARY_NOT_OWNED_BY_ORIGINAL_RUN");
            require(original.result().modelCallId().isPresent(),"SUMMARY_LOGICAL_CALL_ID_REQUIRED");
            Files.write(evidence.resolve("summary-receipt.json"),CommandReceiptCodec.encode(original.receipt()).bytes(),StandardOpenOption.CREATE_NEW);
            var lookup=await(session.command(key));require(lookup.status()==CommandLookup.Status.FOUND&&lookup.commandView().orElseThrow().receipt().equals(original.receipt()),"ORIGINAL_KEY_LOOKUP");
            waitFile(control.resolve("summary-entered.json"),Duration.ofSeconds(35));
            var pending=await(session.contextWork(original.receipt().commandRef()));
            require(pending.execution()==ContextWorkResponse.Execution.RUNNING&&pending.adoptions().isEmpty(),"REAL_PENDING_SIDE_CALL_REQUIRED");
            Files.write(control.resolve("origin-release"),new byte[0],StandardOpenOption.CREATE_NEW);
            var originDone=done(session,origin,evidence,"origin",turns);
            require(originDone.texts().contains("ORIGIN_COMPLETED"),"ORIGIN_NORMAL_COMPLETION");
            var next=submit(session,"suffix","suffix","SUFFIX_FACT: invoice date 2026-08-17. Acknowledge this exact independent fact.",Optional.empty());
            var nextDone=done(session,next,evidence,"suffix",turns);require(nextDone.texts().contains("SUFFIX_RECORDED"),"NEXT_TURN_COMPLETED_WHILE_SUMMARY_PENDING");
            require(!Files.exists(control.resolve("summary-returned.json")),"SUMMARY_RETURNED_BEFORE_NEXT_ORDINARY_TURN");
            var beforeRelease=await(session.contextState());
            require(beforeRelease.contextRevision()==before.contextRevision()&&beforeRelease.committedHistoryHead()>before.committedHistoryHead(),"APPEND_ONLY_SUFFIX_WITHOUT_CONTEXT_ADOPTION");
            var stillPending=await(session.contextWork(original.receipt().commandRef()));
            require(stillPending.execution()==ContextWorkResponse.Execution.RUNNING&&stillPending.adoptions().isEmpty(),"NORMAL_ORIGIN_COMPLETION_MUST_NOT_CANCEL_ACCEPTED_SUMMARY");
            phases.add(Map.of("phase","P1","sameKeyRequests",8,"ordinaryNextTurnCompleted",true,"summaryReturned",false));
            write(control.resolve("ordinary-completed-before-summary.json"),Map.of("turnId",next.result().turnRef().turnId(),"historyHead",Long.toString(beforeRelease.committedHistoryHead())));

            // P2: async completion records candidate/cost only; a later explicit Turn adopts.
            Files.write(control.resolve("summary-release"),new byte[0],StandardOpenOption.CREATE_NEW);
            var ready=completed(session,original.receipt().commandRef(),evidence);
            require(ready.execution()==ContextWorkResponse.Execution.SUCCEEDED&&ready.adoptions().isEmpty(),"PREPARED_IS_NOT_ADOPTED");
            require(ready.preparation().equals(original.receipt()),"COMPLETION_REPLACED_ORIGINAL_RECEIPT");
            var candidate=ready.candidate().orElseThrow();require(candidate.state()==ContextWorkResponse.CandidateState.AVAILABLE,"CANDIDATE_AVAILABLE");
            require(ready.modelAttempts().stream().anyMatch(a->a.responseRef().isPresent()),"ACTUAL_MODEL_ATTEMPT_REQUIRED");
            require(ready.modelAttempts().stream().allMatch(a->!a.usage().complete()),"OMITTED_PROVIDER_USAGE_MUST_STAY_UNKNOWN");
            readMaterials(session,ready,materials,evidence.resolve("context-materials"));
            var afterCompletion=await(session.contextState());
            require(afterCompletion.contextRevision()==beforeRelease.contextRevision()&&afterCompletion.committedHistoryHead()==beforeRelease.committedHistoryHead(),"BACKGROUND_COMPLETION_STARTED_OR_CHANGED_HISTORY");
            var use=new ContextUse(original.receipt().commandRef(),candidate.materialRef(),before.contextRevision());
            var finalRequest=SubmitRequest.text(FINAL_TASK).withContext(use);
            var adopted=accepted(await(session.submit(finalRequest,CommandKey.of("adopt-original"))));
            var adoptedDone=done(session,adopted,evidence,"adopt",turns);
            require(adoptedDone.texts().contains("ADOPTED:mid-cobalt-29|2026-08-17"),"SUMMARY_AND_SUFFIX_TASK_RESULT");
            var observed=await(session.contextWork(original.receipt().commandRef()));
            Files.write(evidence.resolve("summary-adopted.json"),ContextWorkCodec.encode(observed).bytes(),StandardOpenOption.CREATE_NEW);
            require(observed.adoptions().size()==1,"ONE_LEGAL_ADOPTION_REQUIRED");var adoption=observed.adoptions().get(0);
            require(adoption.turn().equals(adopted.result().turnRef())&&!adoption.turn().equals(origin.result().turnRef()),"ADOPTION_BELONGS_TO_FUTURE_TURN");
            require(adoption.runId().value().equals(adoptedDone.state().turn().binding().executionRef().orElseThrow().id()),"ADOPTION_RUN_ASSOCIATION");
            require(((CommandReceipt.ContextWorkAccepted)observed.preparation().result()).originRunId().equals(original.result().originRunId()),"SUMMARY_COST_MOVED_TO_FUTURE_RUN");
            ContextCounterexamples.originalFactsRetained(ready,observed);
            require(await(session.contextState()).contextRevision()==adoption.contextRevision()&&adoption.contextRevision()>before.contextRevision(),"CONTEXT_REVISION_ADOPTION");
            unchanged(session,seeded);unchanged(session,originDone);unchanged(session,nextDone);
            phases.add(Map.of("phase","P2","adoptions",1,"newTurn",adoption.turn().turnId(),"newRun",adoption.runId().value(),"originRun",original.result().originRunId().value(),"candidate",candidate.materialRef()));

            // P4 subset: replay preserves the original command and terminal observation, without dispatch.
            sameReceipt(original,accepted(await(session.prepareContext(request,key))));
            var conflict=await(session.prepareContext(new ContextPreparationRequest.Summary(request.originTurn(),request.expectedContextRevision(),request.expectedHistoryHead(),request.policyId(),request.deadline(),1024),key));
            require(conflict instanceof CommandReply.Rejected<?> rejected&&rejected.error().code().equals("COMMAND_CONFLICT"),"SAME_KEY_CHANGED_INTENT_CONFLICT");
            var afterReplay=await(session.contextWork(original.receipt().commandRef()));
            ContextCounterexamples.originalFactsRetained(observed,afterReplay);
            require(afterReplay.adoptions().equals(observed.adoptions()),"REPLAY_ADOPTED_WITHOUT_NEW_DRIVER");
            Files.write(evidence.resolve("summary-after-replay.json"),ContextWorkCodec.encode(afterReplay).bytes(),StandardOpenOption.CREATE_NEW);
            phases.add(Map.of("phase","P4-partial","sameKeyReplay",true,"changedIntentConflict",true,"usageEvidence","UNKNOWN"));
            var result=new LinkedHashMap<String,Object>();result.put("schema","example.context-operation-result/1");result.put("scope","SUMMARY_CONCURRENT_FUTURE_ADOPTION");result.put("session",MemoryCodec.session(session.ref()));result.put("phases",phases);result.put("turns",turns);result.put("summaryCommand",MemoryCodec.command(original.receipt().commandRef()));result.put("originRun",original.result().originRunId().value());result.put("logicalModelCall",original.result().modelCallId().orElseThrow().value());result.put("completeFiveGroupAcceptance",false);result.put("pendingScenarios",List.of("retrieval-current-source-permissions","candidate-revocation-and-CAS","shared-budget-real-entry","lost-ACK-after-commit","OFF-ON-quality-byte-comparison"));
            return Map.copyOf(result);
        }
    }
    private static void readMaterials(SessionHandle session,ContextWorkResponse ready,MaterialReader materials,Path evidence)throws Exception {
        Files.createDirectories(evidence);
        var refs=new LinkedHashMap<String,String>();refs.put("source",ready.sourceManifestRef().orElseThrow());refs.put("candidate",ready.candidate().orElseThrow().materialRef());
        int index=0;for(var attempt:ready.modelAttempts())if(attempt.responseRef().isPresent())refs.put("response-"+(index++),attempt.responseRef().orElseThrow());
        require(index>0,"ORIGINAL_ACCEPTED_RESPONSE_MATERIAL_REQUIRED");
        var rows=new ArrayList<Map<String,Object>>();
        for(var entry:refs.entrySet()) {
            byte[] bytes=materials.read(session.ref().scope(),entry.getValue());
            require(entry.getValue().equals("sha256:"+sha(bytes)),"CONTEXT_MATERIAL_DIGEST_MATCH");
            require(Arrays.equals(bytes,materials.read(session.ref().scope(),entry.getValue())),"CONTEXT_MATERIAL_READ_IMMUTABLE");
            var decoded=JSON.readTree(bytes);String expected=entry.getKey().equals("source")?"cfa.context-source/1":entry.getKey().equals("candidate")?"cfa.context-summary/1":"cfa.context-model-response/1";
            require(text(decoded,"schema").equals(expected),"EXACT_CONTEXT_MATERIAL_SCHEMA");
            Files.write(evidence.resolve(entry.getKey()+".json"),bytes,StandardOpenOption.CREATE_NEW);
            rows.add(Map.of("kind",entry.getKey(),"digest",entry.getValue(),"bytes",bytes.length));
        }
        var after=await(session.contextWork(ready.preparation().commandRef()));
        require(after.readCut().scope().equals(ready.readCut().scope())&&after.readCut().revision()==ready.readCut().revision()&&after.readCut().viewRef().equals(ready.readCut().viewRef())&&after.workRevision()==ready.workRevision(),"MATERIAL_READ_CHANGED_ORIGINAL_CUT");
        require(after.attemptObservation().orElseThrow().stateRef().equals(ready.attemptObservation().orElseThrow().stateRef()),"MATERIAL_READ_CHANGED_PHYSICAL_FACTS");
        write(evidence.resolve("manifest.json"),Map.of("schema","example.context-material-readback/1","session",MemoryCodec.session(session.ref()),"materials",rows,"sameSessionCut",true,"sameWorkRevision",true,"sameAttemptState",true));
    }
    /** OFF arm of P5: the same original inputs and task, with no prepare or explicit ContextUse. */
    public static Map<String,Object> runBaseline(SessionAccess access, Path control, Path evidence) throws Exception {
        Files.createDirectories(control);Files.createDirectories(evidence);
        var turns=new ArrayList<Map<String,Object>>();var parent=await(access.creationScope());
        var created=accepted(await(access.createSession(ParentScopeRef.of(parent.scope()),CreateSessionRequest.defaults(),CommandKey.of("context-session"))));
        try(var session=access.session(created.result().sessionRef())) {
            var seeded=done(session,submit(session,"seed","seed","Read the fixed document exactly once; retain its facts.",Optional.empty()),evidence,"seed",turns);
            require(seeded.texts().contains("SEED_RECORDED")&&seeded.outputs().stream().anyMatch(o->o.kind()==OutputRef.Kind.TOOL_RESULT),"BASELINE_ORIGINAL_READ_REQUIRED");
            var origin=submit(session,"origin","origin","Preserve the document; await the original response.",Optional.empty());
            waitFile(control.resolve("origin-entered.json"),Duration.ofSeconds(35));
            Files.write(control.resolve("origin-release"),new byte[0],StandardOpenOption.CREATE_NEW);
            var originDone=done(session,origin,evidence,"origin",turns);require(originDone.texts().contains("ORIGIN_COMPLETED"),"BASELINE_ORIGIN_COMPLETION");
            var suffix=done(session,submit(session,"suffix","suffix","SUFFIX_FACT: invoice date 2026-08-17. Acknowledge this exact independent fact.",Optional.empty()),evidence,"suffix",turns);
            require(suffix.texts().contains("SUFFIX_RECORDED"),"BASELINE_SUFFIX_COMPLETION");
            var last=accepted(await(session.submit(SubmitRequest.text(FINAL_TASK),CommandKey.of("adopt-original"))));
            var finalDone=done(session,last,evidence,"adopt",turns);require(finalDone.texts().contains("ADOPTED:mid-cobalt-29|2026-08-17"),"BASELINE_EXACT_TASK_RESULT");
            unchanged(session,seeded);unchanged(session,originDone);unchanged(session,suffix);
            return Map.of("schema","example.context-operation-result/1","scope","BASELINE_NO_CONTEXT_PREPARATION","turns",turns,"completeFiveGroupAcceptance",false);
        }
    }
    static ContextWorkResponse completed(SessionHandle session,CommandRef command,Path evidence)throws Exception {
        long until=System.nanoTime()+Duration.ofSeconds(40).toNanos();ContextWorkResponse observed;
        do{observed=await(session.contextWork(command));if(observed.execution()!=ContextWorkResponse.Execution.QUEUED&&observed.execution()!=ContextWorkResponse.Execution.RUNNING)break;Thread.sleep(15);}while(System.nanoTime()<until);
        Files.write(evidence.resolve("summary-completed.json"),ContextWorkCodec.encode(observed).bytes(),StandardOpenOption.CREATE_NEW);return observed;
    }
    static Done done(SessionHandle session,CommandReply.Accepted<CommandReceipt.TurnAccepted> receipt,Path evidence,String label,List<Map<String,Object>> turns)throws Exception {var result=terminal(session,receipt.result().turnRef(),evidence,label);require(result.reason().equals("COMPLETED"),"TURN_FAILED:"+label);var row=new LinkedHashMap<String,Object>(result.evidence());row.put("case",label);turns.add(row);return result;}
    static void waitFile(Path file,Duration timeout)throws Exception {long until=System.nanoTime()+timeout.toNanos();while(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)){require(System.nanoTime()<until,"PEER_BARRIER_TIMEOUT:"+file.getFileName());Thread.sleep(15);}}
    static Object raw(byte[] bytes)throws Exception{return JSON.readTree(bytes);}
}
