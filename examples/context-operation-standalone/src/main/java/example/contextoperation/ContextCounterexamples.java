package example.contextoperation;

import static example.contextoperation.OperationFixture.*;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Predicate;

/** Reusable API-only methods for the remaining five-group acceptance checks; no runtime replacement. */
public final class ContextCounterexamples {
    private ContextCounterexamples() {}

    /** Counters must be captured at actual peer/reader/ranker/tool entry, never inferred from operation status. */
    public record Entries(long providers, long sourceReads, long unauthorizedSourceReads, long forbiddenRanks, long tools) {
        public Entries {require(providers>=0&&sourceReads>=0&&unauthorizedSourceReads>=0&&forbiddenRanks>=0&&tools>=0,"NONNEGATIVE_ACTUAL_ENTRIES");}
        Entries delta(Entries before){return new Entries(providers-before.providers,sourceReads-before.sourceReads,unauthorizedSourceReads-before.unauthorizedSourceReads,forbiddenRanks-before.forbiddenRanks,tools-before.tools);}
    }
    @FunctionalInterface public interface Probe {Entries actualEntries() throws Exception;}
    @FunctionalInterface public interface Action {void run() throws Exception;}
    public enum FailureAt { ADMISSION, TURN_TERMINAL, WORK_TERMINAL }
    /** A frozen concrete production outcome, supplied after Host integration; no arbitrary failure is accepted. */
    public record ExpectedFailure(FailureAt at,String code,Optional<TurnView.Termination.Reason> turnReason,
            Optional<ContextWorkResponse.Execution> execution) {
        public ExpectedFailure {
            Objects.requireNonNull(at);Objects.requireNonNull(code);Objects.requireNonNull(turnReason);Objects.requireNonNull(execution);
            require(!code.isBlank(),"EXACT_FAILURE_CODE_REQUIRED");
            require((at==FailureAt.TURN_TERMINAL)==turnReason.isPresent(),"TURN_FAILURE_REASON_REQUIRED");
            require((at==FailureAt.WORK_TERMINAL)==execution.isPresent(),"WORK_FAILURE_STATE_REQUIRED");
            execution.ifPresent(state->require(state==ContextWorkResponse.Execution.FAILED||state==ContextWorkResponse.Execution.CANCELLED,"DEFINITE_WORK_FAILURE_REQUIRED"));
        }
        public static ExpectedFailure admission(String code){return new ExpectedFailure(FailureAt.ADMISSION,code,Optional.empty(),Optional.empty());}
        public static ExpectedFailure turn(String code,TurnView.Termination.Reason reason){return new ExpectedFailure(FailureAt.TURN_TERMINAL,code,Optional.of(reason),Optional.empty());}
        public static ExpectedFailure work(String code,ContextWorkResponse.Execution execution){return new ExpectedFailure(FailureAt.WORK_TERMINAL,code,Optional.empty(),Optional.of(execution));}
    }

    /** Origin is held at a real model boundary. One authorized source is selected, query-denied sources never read,
     * and document-denied decoys never reach the ranker. All these claims use Host entry instrumentation. */
    public static ContextWorkResponse authorizedRetrieval(SessionHandle session,TurnRef origin,String policyId,String query,
            int maxItems,CommandKey key,Probe probe,Path evidence)throws Exception {
        Files.createDirectories(evidence);Entries baseline=probe.actualEntries();var cut=await(session.contextState());
        var originState=await(session.turn(origin));var binding=originState.turn().binding().executionRef().orElseThrow();
        require(origin.sessionRef().equals(session.ref()),"EXACT_ORIGIN_SESSION");
        var request=new ContextPreparationRequest.Retrieval(origin,cut.contextRevision(),cut.committedHistoryHead(),policyId,Optional.empty(),query,maxItems);
        var receipt=accepted(await(session.prepareContext(request,key)));sameReceipt(receipt,accepted(await(session.prepareContext(request,key))));
        require(receipt.result().kind()==ContextPreparationRequest.Kind.RETRIEVAL&&receipt.result().modelCallId().isEmpty(),"RETRIEVAL_MUST_NOT_INVENT_MODEL_CALL");
        require(receipt.result().originRunId().value().equals(binding.id()),"RETRIEVAL_ORIGIN_RUN_ASSOCIATION");
        var work=awaitWork(session,receipt.receipt().commandRef(),ContextCounterexamples::workTerminal);
        require(work.execution()==ContextWorkResponse.Execution.SUCCEEDED&&work.candidate().orElseThrow().state()==ContextWorkResponse.CandidateState.AVAILABLE,"AUTHORIZED_RETRIEVAL_CANDIDATE_REQUIRED");
        require(work.modelAttempts().isEmpty()&&work.adoptions().isEmpty(),"RETRIEVAL_HAS_NO_MODEL_OR_IMPLICIT_ADOPTION");
        Entries delta=probe.actualEntries().delta(baseline);require(delta.providers()==0&&delta.sourceReads()>0&&delta.unauthorizedSourceReads()==0&&delta.forbiddenRanks()==0&&delta.tools()==0,"AUTHORIZATION_BEFORE_SOURCE_READ_AND_RANK");
        save(evidence,"retrieval",work);write(evidence.resolve("retrieval-entry-delta.json"),entries(delta));return work;
    }

    /** Completes a separate future Turn using the actual selected retrieval text. The controlled provider checks
     * that no forbidden document body reached its real request and answers only from RETRIEVED_FACT. */
    public static void adoptRetrieval(SessionHandle session,ContextWorkResponse ready,Action releaseOrigin,
            Probe probe,Path evidence)throws Exception {
        Files.createDirectories(evidence);releaseOrigin.run();Entries baseline=probe.actualEntries();
        var reply=accepted(await(session.submit(SubmitRequest.text("CONTEXT_CASE retrieval\nReport the retained document retention period from current evidence.")
                .withContext(use(ready)),CommandKey.of("retrieval-adopt"))));
        var result=terminal(session,reply.result().turnRef(),evidence,"retrieval-adopt");
        require(result.reason().equals("COMPLETED")&&result.texts().contains("RETRIEVED:30 days"),"ACTUAL_RETRIEVAL_ADOPTION_RESULT");
        var observed=await(session.contextWork(ready.preparation().commandRef()));require(observed.adoptions().size()==1&&observed.adoptions().get(0).turn().equals(reply.result().turnRef()),"RETRIEVAL_PUBLIC_ADOPTION_ASSOCIATION");
        originalFactsRetained(ready,observed);require(observed.modelAttempts().isEmpty(),"RETRIEVAL_INVENTED_PREPARATION_MODEL_USAGE");
        Entries delta=probe.actualEntries().delta(baseline);require(delta.providers()==1&&delta.sourceReads()==0&&delta.unauthorizedSourceReads()==0&&delta.forbiddenRanks()==0&&delta.tools()==0,"ADOPTION_MUST_NOT_RETRIEVE_OR_DISPATCH_TWICE");
        save(evidence,"retrieval-adopted",observed);write(evidence.resolve("retrieval-adopt-entry-delta.json"),entries(delta));
    }

    /** Revocation is a trusted Host action, not a permission field supplied by a client. The origin must already
     * be settled, so no unrelated provider entry can be hidden in the measured zero-entry interval. */
    public static void revokeBeforeAdoption(SessionHandle session,ContextWorkResponse ready,Action revokeSource,
            ExpectedFailure expected,Probe probe,Path evidence)throws Exception {
        Files.createDirectories(evidence);require(expected.at()!=FailureAt.WORK_TERMINAL,"ADOPTION_REJECTION_STAGE_REQUIRED");
        var before=await(session.contextState());require(before.contextRevision()==ready.request().expectedContextRevision(),"CANDIDATE_BASE_STILL_CURRENT");
        Entries baseline=probe.actualEntries();revokeSource.run();
        var reply=await(session.submit(SubmitRequest.text("CONTEXT_CASE revoked\nThis invalid source must never reach a new provider request.").withContext(use(ready)),CommandKey.of("revoked-use")));
        stoppedSubmission(session,reply,expected,evidence,"revoked-use");
        var observed=await(session.contextWork(ready.preparation().commandRef()));
        require(observed.adoptions().equals(ready.adoptions())&&await(session.contextState()).contextRevision()==before.contextRevision(),"REVOKED_CANDIDATE_ADOPTED");
        originalFactsRetained(ready,observed);Entries delta=probe.actualEntries().delta(baseline);
        require(delta.providers()==0&&delta.sourceReads()==0&&delta.tools()==0,"REVOKED_SOURCE_REACHED_EXECUTION");
        save(evidence,"revoked-observation",observed);write(evidence.resolve("revoked-entry-delta.json"),entries(delta));
    }

    /** Two candidates with the same original revision compete through actual future Turn submissions.
     * The one losing the owner CAS must stop at the exact configured production boundary. */
    public static void sameRevisionCompetition(SessionHandle session,ContextWorkResponse first,ContextWorkResponse second,
            ExpectedFailure loser,Probe probe,Path evidence,Action releaseBothAccepted)throws Exception {
        Files.createDirectories(evidence);require(loser.at()!=FailureAt.WORK_TERMINAL,"SUBMISSION_CAS_OUTCOME_REQUIRED");
        require(!first.preparation().commandRef().equals(second.preparation().commandRef())&&first.request().originTurn().equals(second.request().originTurn())
                &&first.request().expectedContextRevision()==second.request().expectedContextRevision()
                &&first.request().expectedHistoryHead()==second.request().expectedHistoryHead(),"SAME_SOURCE_CUT_DISTINCT_CANDIDATES");
        long revision=first.request().expectedContextRevision();require(await(session.contextState()).contextRevision()==revision,"ORIGINAL_CAS_REVISION_REQUIRED");
        Entries baseline=probe.actualEntries();
        var left=session.submit(SubmitRequest.text("CONTEXT_CASE cas-a\nAdopt exactly this candidate.").withContext(use(first)),CommandKey.of("cas-a"));
        var right=session.submit(SubmitRequest.text("CONTEXT_CASE cas-b\nAdopt exactly this candidate.").withContext(use(second)),CommandKey.of("cas-b"));
        int successful=0;List<CommandReply<CommandReceipt.TurnAccepted>> replies=List.of(await(left),await(right));
        for(var reply:replies)require(reply instanceof CommandReply.Accepted<?>,"BOTH_CAS_COMMANDS_MUST_BE_ACCEPTED_BEFORE_STEP_RELEASE");
        releaseBothAccepted.run();
        for(int i=0;i<replies.size();i++) {
            var reply=replies.get(i);String name=i==0?"cas-a":"cas-b";
            if(reply instanceof CommandReply.Accepted<?> value) {
                var accepted=(CommandReceipt.TurnAccepted)value.result();var result=terminal(session,accepted.turnRef(),evidence,name);
                if(result.reason().equals("COMPLETED")){successful++;require(result.texts().contains("CAS_WINNER:"+name),"ACTUAL_CAS_WINNER_PROVIDER_RESULT");}
                else {require(loser.at()==FailureAt.TURN_TERMINAL,"CAS_LOSER_CHANGED_FAILURE_STAGE");stoppedTurn(result,loser);}
            } else stoppedSubmission(session,reply,loser,evidence,name);
        }
        require(successful==1,"EXACTLY_ONE_CAS_WINNER");
        var a=await(session.contextWork(first.preparation().commandRef()));var b=await(session.contextWork(second.preparation().commandRef()));
        require(a.adoptions().size()+b.adoptions().size()==1&&await(session.contextState()).contextRevision()==Math.addExact(revision,1),"PUBLIC_CAS_SINGLE_REVISION_ADVANCE");
        originalFactsRetained(first,a);originalFactsRetained(second,b);Entries delta=probe.actualEntries().delta(baseline);
        require(delta.providers()==1&&delta.sourceReads()==0&&delta.tools()==0,"CAS_LOSER_DISPATCHED");
        save(evidence,"cas-a-observation",a);save(evidence,"cas-b-observation",b);write(evidence.resolve("cas-entry-delta.json"),entries(delta));
    }

    /** Main call has already consumed/reserved the only shared logical slot or cost allowance and is held by
     * the real peer. The side call cannot obtain a second budget merely by using a different logical call ID. */
    public static void sharedBudgetDeniesExtraDispatch(SessionHandle session,TurnRef origin,String policyId,
            ExpectedFailure expected,Probe probe,Path evidence)throws Exception {
        Files.createDirectories(evidence);require(expected.at()!=FailureAt.TURN_TERMINAL,"PREPARATION_FAILURE_STAGE_REQUIRED");
        var cut=await(session.contextState());var binding=await(session.turn(origin)).turn().binding().executionRef().orElseThrow();
        var request=new ContextPreparationRequest.Summary(origin,cut.contextRevision(),cut.committedHistoryHead(),policyId,Optional.empty(),1024);
        Entries baseline=probe.actualEntries();var reply=await(session.prepareContext(request,CommandKey.of("shared-budget-summary")));
        if(expected.at()==FailureAt.ADMISSION) {
            rejectedExactly(reply,expected.code());require(await(session.command(CommandKey.of("shared-budget-summary"))).status()==CommandLookup.Status.ABSENT_AT_READ,"REJECTED_BUDGET_COMMAND_APPEARED");
        } else {
            var accepted=accepted(reply);require(accepted.result().originRunId().value().equals(binding.id()),"SIDE_CALL_ESCAPED_ORIGINAL_RUN");
            var observed=awaitWork(session,accepted.receipt().commandRef(),ContextCounterexamples::workTerminal);
            require(observed.execution()==expected.execution().orElseThrow()&&observed.failureCode().equals(Optional.of(expected.code()))&&observed.adoptions().isEmpty(),"EXACT_SHARED_BUDGET_FAILURE");
            sameReceipt(accepted,accepted(await(session.prepareContext(request,CommandKey.of("shared-budget-summary")))));save(evidence,"shared-budget-observation",observed);
        }
        Entries delta=probe.actualEntries().delta(baseline);require(delta.providers()==0&&delta.tools()==0,"SIDE_CALL_ENTERED_PROVIDER_WITHOUT_SHARED_BUDGET");
        write(evidence.resolve("shared-budget-entry-delta.json"),entries(delta));
    }

    /** Call only after the real summary provider has entered and while its response is gated.
     * releaseAndAwaitActualLateResponse must wait for the trusted model observer to receive a real late response;
     * peer send alone does not establish the runtime observed it. No physical-stop claim is made. */
    public static void cancelAfterDispatchRetainsLateUsage(SessionHandle session,CommandRef preparation,
            String expectedCancellationCode,Action releaseAndAwaitActualLateResponse,ModelUsage expectedLateUsage,
            boolean expectCompleteResponse,Probe probe,Path evidence)throws Exception {
        Files.createDirectories(evidence);var before=await(session.contextWork(preparation));require(before.execution()==ContextWorkResponse.Execution.RUNNING,"ACTUAL_DISPATCH_PENDING");
        Entries baseline=probe.actualEntries();var key=CommandKey.of("cancel-context-original");
        var cancelled=accepted(await(session.cancelContextWork(preparation,key)));sameReceipt(cancelled,accepted(await(session.cancelContextWork(preparation,key))));
        require(cancelled.result().preparation().equals(preparation)&&cancelled.result().sessionRef().equals(session.ref()),"CANCELLATION_TARGET_CHANGED");
        var closed=awaitWork(session,preparation,w->w.execution()==ContextWorkResponse.Execution.CANCELLED);
        require(closed.failureCode().equals(Optional.of(expectedCancellationCode))&&closed.adoptions().isEmpty(),"EXACT_CONTEXT_CANCELLATION");
        originalFactsRetained(before,closed);releaseAndAwaitActualLateResponse.run();
        var late=awaitWork(session,preparation,w->w.modelAttempts().stream().anyMatch(a->a.responseRef().isPresent()==expectCompleteResponse&&sameUsage(a.usage(),expectedLateUsage)));
        require(late.execution()==ContextWorkResponse.Execution.CANCELLED&&late.failureCode().equals(closed.failureCode())&&late.adoptions().isEmpty(),"LATE_RESPONSE_REOPENED_CANCELLED_WORK");
        lateAttemptCut(closed,late);originalFactsRetained(closed,late);require(late.preparation().equals(before.preparation())&&late.deadline().equals(before.deadline()),"CANCELLATION_REFRESHED_ORIGINAL_IDENTITY");
        Entries delta=probe.actualEntries().delta(baseline);require(delta.providers()==0&&delta.tools()==0,"CANCELLATION_OR_OBSERVATION_REDISPATCHED");
        save(evidence,"cancelled-before-late",closed);save(evidence,"cancelled-after-late",late);write(evidence.resolve("cancel-entry-delta.json"),entries(delta));
    }

    /** The original explicit Context deadline closes candidate selection; late physical facts remain original. */
    public static void deadlineRetainsLateUsage(SessionHandle session,CommandRef preparation,
            Action releaseAndAwaitActualLateResponse,ModelUsage expectedLateUsage,Probe probe,Path evidence)throws Exception {
        Files.createDirectories(evidence);var before=await(session.contextWork(preparation));require(before.execution()==ContextWorkResponse.Execution.RUNNING,"ACTUAL_DEADLINE_DISPATCH_PENDING");
        require(before.request().deadline().isPresent()&&before.deadline().equals(before.request().deadline().orElseThrow()),"EXPLICIT_ORIGINAL_DEADLINE_REQUIRED");Entries baseline=probe.actualEntries();
        var expired=awaitWork(session,preparation,w->w.execution()==ContextWorkResponse.Execution.FAILED);
        require(expired.failureCode().equals(Optional.of("context.deadline"))&&expired.adoptions().isEmpty(),"EXACT_CONTEXT_DEADLINE_FAILURE");originalFactsRetained(before,expired);
        releaseAndAwaitActualLateResponse.run();var late=awaitWork(session,preparation,w->w.modelAttempts().stream().anyMatch(a->a.responseRef().isEmpty()&&sameUsage(a.usage(),expectedLateUsage)));
        require(late.execution()==ContextWorkResponse.Execution.FAILED&&late.failureCode().equals(expired.failureCode())&&late.adoptions().isEmpty(),"LATE_USAGE_REOPENED_EXPIRED_WORK");lateAttemptCut(expired,late);originalFactsRetained(expired,late);
        Entries delta=probe.actualEntries().delta(baseline);require(delta.providers()==0&&delta.tools()==0&&delta.sourceReads()==0,"DEADLINE_OR_OBSERVATION_REDISPATCHED");
        save(evidence,"expired-before-late",expired);save(evidence,"expired-after-late",late);write(evidence.resolve("deadline-entry-delta.json"),entries(delta));
    }

    private static void lateAttemptCut(ContextWorkResponse before,ContextWorkResponse after) {
        var origin=(CommandReceipt.ContextWorkAccepted)before.preparation().result();
        var previous=before.attemptObservation().orElseThrow();var current=after.attemptObservation().orElseThrow();
        require(previous.stateRef().equals(ContextWorkCodec.attemptStateRef(origin,before.modelAttempts()))&&current.stateRef().equals(ContextWorkCodec.attemptStateRef(origin,after.modelAttempts())),"EXACT_ATTEMPT_OBSERVATION_FINGERPRINT");
        require(!previous.stateRef().equals(current.stateRef()),"LATE_USAGE_MUST_CHANGE_ATTEMPT_FINGERPRINT");
        require(before.readCut().scope().equals(after.readCut().scope())&&before.readCut().viewRef().equals(after.readCut().viewRef())&&before.readCut().revision()==after.readCut().revision()&&before.workRevision()==after.workRevision(),"LATE_PHYSICAL_FACTS_MUST_NOT_CHANGE_SESSION_CUT");
    }

    /** Original query disclosure still requires current READ after a preparation has succeeded. */
    public static void currentReadPermission(SessionHandle session,ContextWorkResponse original,Action denyRead,
            Action restoreRead,Probe probe,Path evidence)throws Exception {
        Files.createDirectories(evidence);Entries baseline=probe.actualEntries();denyRead.run();boolean denied=false;
        try {await(session.contextWork(original.preparation().commandRef()));}
        catch(ExecutionException failure){require(failure.getCause() instanceof ReadFailure,"READ_FAILURE_TYPE");var read=(ReadFailure)failure.getCause();require(read.reason()==ReadFailure.Reason.AUTHORITY_ERROR&&read.errorDeclaration().orElseThrow().code().equals("FORBIDDEN"),"CURRENT_READ_FORBIDDEN");denied=true;}
        finally{restoreRead.run();}
        require(denied,"ORIGINAL_QUERY_DISCLOSED_WITHOUT_CURRENT_READ");var observed=await(session.contextWork(original.preparation().commandRef()));originalFactsRetained(original,observed);
        Entries delta=probe.actualEntries().delta(baseline);require(delta.providers()==0&&delta.sourceReads()==0&&delta.tools()==0,"OBSERVATION_STARTED_WORK");save(evidence,"restored-read",observed);
    }

    /** Explicit stale history/context cuts fail before any new source or provider dispatch. Origin is still held. */
    public static void staleCutsRejected(SessionHandle session,TurnRef origin,String policyId,String exactCode,
            Probe probe,Path evidence)throws Exception {
        Files.createDirectories(evidence);var cut=await(session.contextState());Entries baseline=probe.actualEntries();
        var requests=List.of(new ContextPreparationRequest.Summary(origin,Math.addExact(cut.contextRevision(),1),cut.committedHistoryHead(),policyId,Optional.empty(),1024),
                new ContextPreparationRequest.Summary(origin,cut.contextRevision(),Math.addExact(cut.committedHistoryHead(),1),policyId,Optional.empty(),1024));
        for(int i=0;i<requests.size();i++) {var key=CommandKey.of("stale-cut-"+i);rejectedExactly(await(session.prepareContext(requests.get(i),key)),exactCode);require(await(session.command(key)).status()==CommandLookup.Status.ABSENT_AT_READ,"STALE_CUT_ADMITTED");}
        Entries delta=probe.actualEntries().delta(baseline);require(delta.providers()==0&&delta.sourceReads()==0&&delta.tools()==0,"STALE_CUT_STARTED_WORK");write(evidence.resolve("stale-cut-entry-delta.json"),entries(delta));
    }

    /** The future Turn has already adopted and entered its provider. Revoke before releasing an old Tool/final
     * response; the existing driver boundary must reject it without another Tool entry or forbidden output. */
    public static void revokeBeforeOldResponseBoundary(SessionHandle session,TurnRef futureTurn,CommandRef preparation,
            Action revokeSource,Action releaseOldResponse,ExpectedFailure expected,String forbiddenOutput,
            Probe probe,Path evidence,String label)throws Exception {
        Files.createDirectories(evidence);require(expected.at()==FailureAt.TURN_TERMINAL,"EXACT_LATE_BOUNDARY_OUTCOME_REQUIRED");
        var before=await(session.contextWork(preparation));require(before.adoptions().stream().anyMatch(a->a.turn().equals(futureTurn)),"ALREADY_ADOPTED_SOURCE_REQUIRED");
        Entries baseline=probe.actualEntries();revokeSource.run();releaseOldResponse.run();
        var stopped=terminal(session,futureTurn,evidence,label);stoppedTurn(stopped,expected);
        require(stopped.texts().stream().noneMatch(text->text.contains(forbiddenOutput))&&stopped.outputs().stream().noneMatch(o->o.kind()==OutputRef.Kind.TOOL_RESULT),"OLD_SOURCE_RESPONSE_ESCAPED_BOUNDARY");
        var observed=await(session.contextWork(preparation));originalFactsRetained(before,observed);
        Entries delta=probe.actualEntries().delta(baseline);require(delta.providers()==0&&delta.sourceReads()==0&&delta.tools()==0,"LATE_INVALID_RESPONSE_STARTED_EXECUTION");save(evidence,label+"-operation",observed);write(evidence.resolve(label+"-entry-delta.json"),entries(delta));
    }

    /** The HTTP proxy must drop the first actual 202 only after forwarding it from the real authority. A pure
     * connection failure before admission is not accepted as this oracle. The peer gate proves one real dispatch. */
    public static CommandReceipt recoverCommittedAckLoss(SessionHandle session,ContextPreparationRequest request,
            CommandIntentInput.IntentActor actor,CommandKey key,Action armDrop,Action awaitDroppedCommittedResponseAndProviderEntry,
            Probe probe,Path evidence)throws Exception {
        Files.createDirectories(evidence);require(request.kind()==ContextPreparationRequest.Kind.SUMMARY,"SUMMARY_ACK_ORACLE_REQUIRES_PROVIDER_DISPATCH");Entries baseline=probe.actualEntries();armDrop.run();
        var uncertain=await(session.prepareContext(request,key));
        require(uncertain instanceof CommandReply.AcceptanceUnconfirmed<?> u&&u.lookupRef().equals(CommandLookupRef.of(session.ref().scope(),key)),"LOST_ACK_MUST_RETAIN_ORIGINAL_LOOKUP");
        awaitDroppedCommittedResponseAndProviderEntry.run();var lookup=await(session.command(key));require(lookup.status()==CommandLookup.Status.FOUND,"REAL_COMMITTED_RECEIPT_REQUIRED");
        CommandReceipt original=lookup.commandView().orElseThrow().receipt();
        var intent=CommandIntentCodec.encode(new CommandIntentInput.PrepareContext(session.ref(),actor,request,Optional.empty()));
        require(original.kind()==CommandReceipt.Kind.PREPARE_CONTEXT&&original.intentFingerprint().digest().equals(intent.digest())&&original.commandRef().scope().equals(session.ref().scope()),"RECOVERED_ORIGINAL_INTENT_REQUIRED");
        require(original.result() instanceof CommandReceipt.ContextWorkAccepted accepted&&accepted.originTurn().equals(request.originTurn())&&accepted.kind()==request.kind()
                &&accepted.expectedContextRevision()==request.expectedContextRevision()&&accepted.expectedHistoryHead()==request.expectedHistoryHead(),"RECOVERED_OPERATION_TARGET_REQUIRED");
        Entries afterCommit=probe.actualEntries();require(afterCommit.delta(baseline).providers()==1,"EXACTLY_ONE_ORIGINAL_REAL_DISPATCH");
        var repeat=accepted(await(session.prepareContext(request,key)));require(repeat.receipt().equals(original),"ACK_RECOVERY_REPLACED_ORIGINAL_RECEIPT");
        var observed=await(session.contextWork(original.commandRef()));require(observed.preparation().equals(original),"ACK_RECOVERY_OPERATION_MISMATCH");
        require(probe.actualEntries().delta(afterCommit).providers()==0,"ACK_RECOVERY_REDISPATCHED");Files.write(evidence.resolve("ack-recovered-receipt.json"),CommandReceiptCodec.encode(original).bytes(),StandardOpenOption.CREATE_NEW);save(evidence,"ack-recovered-work",observed);return original;
    }

    /** Facts may be refined by late reports; neither replay nor adoption is allowed to erase known evidence. */
    public static void originalFactsRetained(ContextWorkResponse before,ContextWorkResponse after) {
        require(before.preparation().equals(after.preparation())&&before.request().equals(after.request())&&before.deadline().equals(after.deadline()),"ORIGINAL_CONTEXT_FACTS_CHANGED");
        require(after.workRevision()>=before.workRevision()&&after.adoptions().containsAll(before.adoptions()),"CONTEXT_OBSERVATION_REGRESSED");
        for(var previous:before.modelAttempts()) {
            var current=after.modelAttempts().stream().filter(a->a.attemptId().equals(previous.attemptId())).findFirst().orElseThrow(()->new IllegalStateException("ORIGINAL_ATTEMPT_ERASED"));
            require(current.requestRef().equals(previous.requestRef())&&(previous.responseRef().isEmpty()||current.responseRef().equals(previous.responseRef())),"ORIGINAL_ATTEMPT_MATERIAL_CHANGED");
            ModelUsage old=previous.usage(),now=current.usage();
            require(now.inputTokens()>=old.inputTokens()&&now.outputTokens()>=old.outputTokens()&&now.cost().compareTo(old.cost())>=0,"KNOWN_USAGE_ERASED_OR_REFUNDED");
            require(!old.inputTokensReported()||now.inputTokensReported(),"INPUT_USAGE_COMPLETENESS_REGRESSED");require(!old.outputTokensReported()||now.outputTokensReported(),"OUTPUT_USAGE_COMPLETENESS_REGRESSED");require(!old.costReported()||now.costReported(),"COST_COMPLETENESS_REGRESSED");
        }
    }
    private static boolean sameUsage(ModelUsage left,ModelUsage right){return left.inputTokens()==right.inputTokens()&&left.outputTokens()==right.outputTokens()&&left.cost().compareTo(right.cost())==0&&left.inputTokensReported()==right.inputTokensReported()&&left.outputTokensReported()==right.outputTokensReported()&&left.costReported()==right.costReported();}
    private static ContextUse use(ContextWorkResponse ready){require(ready.execution()==ContextWorkResponse.Execution.SUCCEEDED&&ready.candidate().orElseThrow().state()==ContextWorkResponse.CandidateState.AVAILABLE,"AVAILABLE_CANDIDATE_REQUIRED");return new ContextUse(ready.preparation().commandRef(),ready.candidate().orElseThrow().materialRef(),ready.request().expectedContextRevision());}
    private static void stoppedSubmission(SessionHandle session,CommandReply<CommandReceipt.TurnAccepted> reply,ExpectedFailure expected,Path evidence,String name)throws Exception {
        if(expected.at()==FailureAt.ADMISSION){rejectedExactly(reply,expected.code());return;}
        require(expected.at()==FailureAt.TURN_TERMINAL,"EXACT_SUBMISSION_OUTCOME_REQUIRED");var accepted=accepted(reply);stoppedTurn(terminal(session,accepted.result().turnRef(),evidence,name),expected);
    }
    private static void stoppedTurn(OperationFixture.Done result,ExpectedFailure expected){var stop=result.state().turn().progress().termination().orElseThrow();require(stop.reason()==expected.turnReason().orElseThrow()&&stop.code().equals(Optional.of(expected.code())),"EXACT_TERMINAL_FAILURE_REQUIRED");}
    private static void rejectedExactly(CommandReply<?> reply,String code){require(reply instanceof CommandReply.Rejected<?> r&&r.error().code().equals(code),"EXACT_REJECTION_REQUIRED:"+code);}
    private static boolean workTerminal(ContextWorkResponse work){return work.execution()!=ContextWorkResponse.Execution.QUEUED&&work.execution()!=ContextWorkResponse.Execution.RUNNING;}
    private static ContextWorkResponse awaitWork(SessionHandle session,CommandRef command,Predicate<ContextWorkResponse> condition)throws Exception {long until=System.nanoTime()+Duration.ofSeconds(35).toNanos();ContextWorkResponse observed;do{observed=await(session.contextWork(command));if(condition.test(observed))return observed;Thread.sleep(15);}while(System.nanoTime()<until);throw new IllegalStateException("EXACT_CONTEXT_OBSERVATION_NOT_REACHED");}
    private static void save(Path evidence,String name,ContextWorkResponse work)throws Exception {Files.createDirectories(evidence);Files.write(evidence.resolve(name+".json"),ContextWorkCodec.encode(work).bytes(),StandardOpenOption.CREATE_NEW);}
    private static Map<String,Object> entries(Entries value){return Map.of("actualProviderEntries",value.providers(),"sourceReaderEntries",value.sourceReads(),"unauthorizedSourceReaderEntries",value.unauthorizedSourceReads(),"forbiddenDocumentRankerEntries",value.forbiddenRanks(),"toolEntries",value.tools());}
}
