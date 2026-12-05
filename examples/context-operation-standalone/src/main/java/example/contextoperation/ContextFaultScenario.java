package example.contextoperation;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import static example.contextoperation.OperationFixture.*;
import static example.contextoperation.ContextCounterexamples.*;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

/** Remaining deterministic oracles through the same public Session API and actual Host controls. */
public final class ContextFaultScenario {
    private ContextFaultScenario(){}
    public record Controls(Probe probe,Action revokeSource,Action releaseCas,Action awaitPartialParsed,
            Action awaitLatePhysicalObservation,Path proxyDirectory){}
    public static Map<String,Object> run(String mode,SessionAccess access,String summaryPolicy,String retrievalPolicy,
            Path control,Path evidence,Controls controls,CommandIntentInput.IntentActor actor)throws Exception {
        Files.createDirectories(evidence);var turns=new ArrayList<Map<String,Object>>();var parent=await(access.creationScope());
        var created=accepted(await(access.createSession(ParentScopeRef.of(parent.scope()),CreateSessionRequest.defaults(),CommandKey.of("context-fault-session"))));
        try(var session=access.session(created.result().sessionRef())) {
            var seed=ContextScenario.done(session,submit(session,"seed","seed","Read the fixed document exactly once; retain its facts.",Optional.empty()),evidence,"seed",turns);
            require(seed.texts().contains("SEED_RECORDED"),"FAULT_SEED_MISSING");
            if(mode.equals("budget")) {
                var config=await(session.configuration()).configuration();
                var change=new UpdateSessionRequest(config.revision(),OptionalLong.of(1),OptionalLong.empty(),OptionalLong.empty(),OptionalLong.empty(),Set.of());
                var update=accepted(await(session.updateSession(change,CommandKey.of("one-original-logical-slot"))));
                require(update.result().configuration().runLimits().maxProviderTurns()==1,"EXACT_SHARED_LOGICAL_SLOT_LIMIT");
                Files.write(evidence.resolve("one-slot-update.json"),CommandReceiptCodec.encode(update.receipt()).bytes(),StandardOpenOption.CREATE_NEW);
            }
            var origin=submit(session,"origin","origin","Preserve the document; await the original response.",Optional.empty());
            ContextScenario.waitFile(control.resolve("origin-entered.json"),Duration.ofSeconds(35));
            Action releaseOrigin=()->{Files.write(control.resolve("origin-release"),new byte[0],StandardOpenOption.CREATE_NEW);var done=ContextScenario.done(session,origin,evidence,"origin",turns);require(done.texts().contains("ORIGIN_COMPLETED"),"FAULT_ORIGIN_NORMAL_COMPLETION");};
            if(mode.equals("budget")) {
                sharedBudgetDeniesExtraDispatch(session,origin.result().turnRef(),summaryPolicy,ExpectedFailure.admission("TARGET_NOT_ACTIONABLE"),controls.probe(),evidence.resolve("budget"));releaseOrigin.run();
            } else if(mode.equals("cas")) {
                var first=authorizedRetrieval(session,origin.result().turnRef(),retrievalPolicy,"retention",1,CommandKey.of("cas-source-a"),controls.probe(),evidence.resolve("source-a"));
                var second=authorizedRetrieval(session,origin.result().turnRef(),retrievalPolicy,"retention",1,CommandKey.of("cas-source-b"),controls.probe(),evidence.resolve("source-b"));
                releaseOrigin.run();
                sameRevisionCompetition(session,first,second,ExpectedFailure.turn("context.revision-conflict",TurnView.Termination.Reason.FAILED),controls.probe(),evidence.resolve("cas"),controls.releaseCas());
            } else if(mode.startsWith("revoke-")) {
                var ready=authorizedRetrieval(session,origin.result().turnRef(),retrievalPolicy,"retention",1,CommandKey.of("late-source"),controls.probe(),evidence.resolve("source"));releaseOrigin.run();
                String label=mode.equals("revoke-tool")?"late-tool":"late-final";
                var use=new ContextUse(ready.preparation().commandRef(),ready.candidate().orElseThrow().materialRef(),ready.request().expectedContextRevision());
                var turn=accepted(await(session.submit(SubmitRequest.text("CONTEXT_CASE "+label+"\nUse the retained authorized source.").withContext(use),CommandKey.of(label))));
                ContextScenario.waitFile(control.resolve(label+"-entered.json"),Duration.ofSeconds(35));
                revokeBeforeOldResponseBoundary(session,turn.result().turnRef(),ready.preparation().commandRef(),controls.revokeSource(),()->Files.write(control.resolve(label+"-release"),new byte[0],StandardOpenOption.CREATE_NEW),ExpectedFailure.turn("context.policy-revoked",TurnView.Termination.Reason.FAILED),"FORBIDDEN_LATE_FINAL",controls.probe(),evidence.resolve("late-boundary"),label);
            } else {
                var cut=await(session.contextState());var request=new ContextPreparationRequest.Summary(origin.result().turnRef(),cut.contextRevision(),cut.committedHistoryHead(),summaryPolicy,mode.equals("deadline")?Optional.of(Instant.now().plusSeconds(3).truncatedTo(ChronoUnit.MICROS)):Optional.empty(),2048);
                CommandRef preparation;
                if(mode.equals("ack")) {
                    Path proxy=controls.proxyDirectory();
                    var receipt=recoverCommittedAckLoss(session,request,actor,CommandKey.of("summary-ack-original"),()->Files.write(proxy.resolve("arm-summary-ack-loss"),new byte[0],StandardOpenOption.CREATE_NEW),()->{
                        ContextScenario.waitFile(proxy.resolve("dropped.json"),Duration.ofSeconds(15));var dropped=JSON.readTree(read(proxy.resolve("dropped.json"),65536));require(dropped.get("afterRealAcceptedResponse").booleanValue()&&dropped.get("status").intValue()==202,"REAL_COMMITTED_ACK_DROP");ContextScenario.waitFile(control.resolve("summary-entered.json"),Duration.ofSeconds(15));
                    },controls.probe(),evidence.resolve("ack"));preparation=receipt.commandRef();releaseOrigin.run();Files.write(control.resolve("summary-release"),new byte[0],StandardOpenOption.CREATE_NEW);var ready=ContextScenario.completed(session,preparation,evidence);require(ready.execution()==ContextWorkResponse.Execution.SUCCEEDED&&ready.adoptions().isEmpty(),"ACK_ORIGINAL_SUMMARY_SETTLED_ONCE");
                } else {
                    require(mode.equals("cancel")||mode.equals("deadline"),"EXACT_FAULT_MODE");var receipt=accepted(await(session.prepareContext(request,CommandKey.of("summary-cancel-original"))));preparation=receipt.receipt().commandRef();
                    controls.awaitPartialParsed().run();
                    Action releaseLate=()->{Files.write(control.resolve("cancel-summary-release"),new byte[0],StandardOpenOption.CREATE_NEW);controls.awaitLatePhysicalObservation().run();};
                    if(mode.equals("cancel"))cancelAfterDispatchRetainsLateUsage(session,preparation,"CONTEXT_CANCELLED",releaseLate,ModelUsage.tokens(17,3),false,controls.probe(),evidence.resolve("cancel"));
                    else deadlineRetainsLateUsage(session,preparation,releaseLate,ModelUsage.tokens(17,3),controls.probe(),evidence.resolve("deadline"));
                    releaseOrigin.run();
                }
            }
            unchanged(session,seed);return Map.of("schema","example.context-operation-result/1","scope","FAULT_"+mode.toUpperCase(Locale.ROOT).replace('-','_'),"turns",turns,"completeFiveGroupAcceptance",false);
        }
    }
}
