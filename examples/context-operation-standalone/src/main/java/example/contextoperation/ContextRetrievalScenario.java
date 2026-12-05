package example.contextoperation;

import static example.contextoperation.OperationFixture.*;
import io.github.ohyusu.longo.api.session.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

/** Same public consumer package: real authorized retrieval, current read and original-cut checks. */
public final class ContextRetrievalScenario {
    private ContextRetrievalScenario(){}
    public static Map<String,Object> run(SessionAccess access,String summaryPolicyId,String retrievalPolicyId,
            Path control,Path evidence,ContextCounterexamples.Probe probe,ContextCounterexamples.Action denyRead,
            ContextCounterexamples.Action restoreRead,Optional<ContextCounterexamples.Action> revokeBeforeAdoption)throws Exception {
        Files.createDirectories(evidence);var turns=new ArrayList<Map<String,Object>>();
        var parent=await(access.creationScope());var created=accepted(await(access.createSession(ParentScopeRef.of(parent.scope()),CreateSessionRequest.defaults(),CommandKey.of("context-retrieval-session"))));
        try(var session=access.session(created.result().sessionRef())) {
            var seed=ContextScenario.done(session,submit(session,"seed","seed","Read the fixed document exactly once; retain its facts.",Optional.empty()),evidence,"seed",turns);
            require(seed.texts().contains("SEED_RECORDED")&&seed.outputs().stream().anyMatch(o->o.kind()==OutputRef.Kind.TOOL_RESULT),"RETRIEVAL_ORIGINAL_READ_REQUIRED");
            var origin=submit(session,"origin","origin","Preserve the document; await the original response.",Optional.empty());
            ContextScenario.waitFile(control.resolve("origin-entered.json"),Duration.ofSeconds(35));
            ContextCounterexamples.staleCutsRejected(session,origin.result().turnRef(),summaryPolicyId,"PRECONDITION_FAILED",probe,evidence.resolve("stale-cuts"));
            var candidate=ContextCounterexamples.authorizedRetrieval(session,origin.result().turnRef(),retrievalPolicyId,"What is the current authorized retention period?",1,CommandKey.of("retrieval-original"),probe,evidence.resolve("retrieval"));
            ContextCounterexamples.currentReadPermission(session,candidate,denyRead,restoreRead,probe,evidence.resolve("current-read"));
            ContextCounterexamples.Action releaseOrigin=()->{Files.write(control.resolve("origin-release"),new byte[0],StandardOpenOption.CREATE_NEW);var done=ContextScenario.done(session,origin,evidence,"origin",turns);require(done.texts().contains("ORIGIN_COMPLETED"),"RETRIEVAL_ORIGIN_NORMAL_COMPLETION");};
            if(revokeBeforeAdoption.isPresent()) {
                releaseOrigin.run();
                ContextCounterexamples.revokeBeforeAdoption(session,candidate,revokeBeforeAdoption.orElseThrow(),ContextCounterexamples.ExpectedFailure.admission("PRECONDITION_FAILED"),probe,evidence.resolve("revocation"));
            } else {
                ContextCounterexamples.adoptRetrieval(session,candidate,releaseOrigin,probe,evidence.resolve("adoption"));
                var adopted=await(session.contextWork(candidate.preparation().commandRef())).adoptions().get(0);
                var done=terminal(session,adopted.turn(),evidence,"retrieval-final-observed");var row=new LinkedHashMap<String,Object>(done.evidence());row.put("case","retrieval");turns.add(row);
            }
            unchanged(session,seed);
            return Map.of("schema","example.context-operation-result/1","scope",revokeBeforeAdoption.isPresent()?"RETRIEVAL_REVOKED_BEFORE_ADOPTION":"AUTHORIZED_RETRIEVAL_FUTURE_ADOPTION","turns",turns,"completeFiveGroupAcceptance",false,"currentReadDenied",true,"staleCutsRejectedBeforeDispatch",true,"pureRetrievalHasNoModelAttempt",true);
        }
    }
}
