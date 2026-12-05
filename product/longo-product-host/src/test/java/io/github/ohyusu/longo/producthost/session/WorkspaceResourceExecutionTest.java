package io.github.ohyusu.longo.producthost.session;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Control-protocol oracle; scripted worker observations are not Git or process-settlement qualification. */
class WorkspaceResourceExecutionTest {
    @TempDir Path temporary;

    @Test void uncertainWorkerKeepsFullRetainedUnionAndSameAttemptRecoveryDoesNotRedispatch() throws Exception {
        try(var fixture=fixture()) {
            var committed=fixture.admission((s,p)->{},p->{}).prepare(fixture.created().lookupRef(),fixture.created().result().sessionRef(),fixture.plan(),"");
            var worker=new ScriptedWorker();worker.settle=false;
            var execution=new WorkspaceResourceExecution(fixture.store(),(s,p)->{},worker);
            var pending=execution.advance(committed);
            assertEquals(WorkspaceResourceExecution.Outcome.RECONCILE,pending.outcome());assertEquals(1,worker.executions.get());
            var original=WorkspaceResourceAttempt.read(worker.path);
            for(Path source:fixture.required())assertThrows(IllegalStateException.class,()->WorkspaceRunLeases.acquireRunLease(source));
            worker.settle=true;
            var resumed=execution.advance(committed);
            assertEquals(WorkspaceResourceExecution.Outcome.SNAPSHOT_IMPORTED,resumed.outcome());assertEquals(1,worker.executions.get());
            assertEquals(original.binding().attemptId(),WorkspaceResourceAttempt.read(worker.path).binding().attemptId());
            for(Path source:fixture.required())try(var lease=WorkspaceRunLeases.acquireRunLease(source)){assertNotNull(lease);}
            assertEquals("SNAPSHOT_IMPORTED",WorkspaceResourceAttempt.requireImportedClosure(worker.path,fixture.plan()).facts().get("phase"));
            assertEquals(1,fixture.sessions().size());assertFalse(Files.exists(fixture.plan().targetRepositoryRoot()));
        }
    }

    @Test void settledImportAndNewTargetGroupUseDistinctAttemptsAndRequireOriginalClosure() throws Exception {
        try(var fixture=fixture()) {
            var committed=fixture.admission((s,p)->{},p->{}).prepare(fixture.created().lookupRef(),fixture.created().result().sessionRef(),fixture.plan(),"");
            var worker=new ScriptedWorker();var execution=new WorkspaceResourceExecution(fixture.store(),(s,p)->{},worker);
            var imported=execution.advance(committed);
            assertEquals(WorkspaceResourceExecution.Outcome.SNAPSHOT_IMPORTED,imported.outcome(),
                    ()->imported.diagnostic().map(failure->{
                        var trace=new java.io.StringWriter();
                        failure.printStackTrace(new java.io.PrintWriter(trace));
                        return trace.toString();
                    }).orElse("No diagnostic"));
            var first=WorkspaceResourceAttempt.read(worker.path);
            assertEquals(WorkspaceResourceExecution.Outcome.READY,execution.advance(committed).outcome());
            var second=WorkspaceResourceAttempt.read(worker.path);
            assertNotEquals(first.binding().attemptId(),second.binding().attemptId());assertEquals(first.binding().gateId(),second.binding().gateId());
            assertEquals(first.binding().gateFileIdentity(),second.binding().gateFileIdentity());assertEquals(2,worker.executions.get());
            var metadata=WorkspaceResourceDocuments.read(Files.readAllBytes(committed.originalPackage().resolve("metadata.json")),32768);
            assertEquals("READY",WorkspaceResourceDocuments.string(WorkspaceResourceDocuments.object(metadata,"resourceRelation"),"workspacePreparation"));
            assertEquals(2,WorkspaceResourceDocuments.number(metadata,"bindingRevision"));
            assertEquals(WorkspaceResourceExecution.Outcome.READY,execution.advance(committed).outcome());assertEquals(2,worker.executions.get());
        }
    }

    @Test void partialClaimBlocksEveryRequiredWorkspaceAndForeignGroupIsPreserved() throws Exception {
        try(var fixture=fixture()) {
            var committed=fixture.admission((s,p)->{},p->{}).prepare(fixture.created().lookupRef(),fixture.created().result().sessionRef(),fixture.plan(),"");
            var worker=new ScriptedWorker();worker.settle=false;
            new WorkspaceResourceExecution(fixture.store(),(s,p)->{},worker).advance(committed);
            var group=WorkspaceResourceGroup.read(worker.path.resolveSibling("group.json"));
            Path authority=ProductWorkspaceOccupancy.authorityDirectory();
            Path kept=fixture.plan().sourceRepositoryRoot();
            for(Path path:group.identity().requiredWorkspaces())if(!path.equals(kept))Files.delete(WorkspaceResourceGroup.claimPath(ProductWorkspaceOccupancy.lockPath(authority,path)));
            for(Path path:fixture.required())assertThrows(IllegalStateException.class,()->WorkspaceRunLeases.acquireRunLease(path));
            Path file=group.identity().groupPath();byte[] original=Files.readAllBytes(file);Files.writeString(file,"foreign");
            assertThrows(RuntimeException.class,()->WorkspaceRunLeases.acquireRunLease(kept));
            assertEquals("foreign",Files.readString(file));Files.write(file,original);
            worker.settle=true;
            assertEquals(WorkspaceResourceExecution.Outcome.SNAPSHOT_IMPORTED,new WorkspaceResourceExecution(fixture.store(),(s,p)->{},worker).advance(committed).outcome());
        }
    }

    @Test void oldAttemptCannotAcquireAReplacementGroupGrant() throws Exception {
        try(var fixture=fixture()) {
            var committed=fixture.admission((s,p)->{},p->{}).prepare(fixture.created().lookupRef(),fixture.created().result().sessionRef(),fixture.plan(),"");
            var worker=new ScriptedWorker();var execution=new WorkspaceResourceExecution(fixture.store(),(s,p)->{},worker);
            execution.advance(committed);UUID old=WorkspaceResourceAttempt.read(worker.path).binding().attemptId();
            worker.settle=false;execution.advance(committed);
            assertThrows(IllegalStateException.class,()->WorkspaceResourceAttempt.requireGrant(worker.path,old));
            assertEquals(WorkspaceResourceAttempt.Phase.ENTERED,WorkspaceResourceAttempt.read(worker.path).phase());
            worker.settle=true;assertEquals(WorkspaceResourceExecution.Outcome.READY,execution.advance(committed).outcome());
        }
    }

    @Test void canonicalPlanAndAttemptSurviveFiveIndependentJvms() throws Exception {
        Path root=temporary.toRealPath();String expected=null;
        for(int index=0;index<5;index++){
            var builder=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),"-cp",System.getProperty("java.class.path"),
                    ResourceProtocolRoundTripMain.class.getName(),index==0?"write":"read",root.toString()).redirectErrorStream(true);
            var result=FixtureProcesses.run(builder,java.time.Duration.ofSeconds(15),1<<20);
            String output=result.output();assertEquals(0,result.exitCode(),output);
            if(expected==null)expected=output;else assertEquals(expected,output);
        }
    }

    private WorkspaceResourceAdmissionTest.Fixture fixture()throws Exception{
        var factory=new WorkspaceResourceAdmissionTest();factory.temporary=temporary;return factory.fixture();
    }
    static final class ScriptedWorker implements WorkspaceResourceExecution.FixedWorker {
        final AtomicInteger executions=new AtomicInteger();Path path;boolean settle=true;
        public WorkspaceResourceExecution.RuntimeBinding binding(){return new WorkspaceResourceExecution.RuntimeBinding("c".repeat(64),"d".repeat(64),"protocol-test-only");}
        public void execute(Path attempt,UUID expected){
            try{
                path=attempt;executions.incrementAndGet();var grant=WorkspaceResourceAttempt.requireGrant(attempt,expected);
                var entered=grant.state().entered("scripted-protocol-domain");WorkspaceResourceAttempt.transition(attempt,grant.state(),entered);
                Map<String,Object> facts=new LinkedHashMap<>();
                facts.put("phase",entered.binding().action()==WorkspaceResourceAttempt.Action.SNAPSHOT_IMPORT?"SNAPSHOT_IMPORTED":"TARGET_MATERIALIZED");
                facts.put("baseCommit",grant.plan().sourceBaseCommit());facts.put("baseTree","e".repeat(40));facts.put("actualBytes",1L);
                if(entered.binding().action()==WorkspaceResourceAttempt.Action.SNAPSHOT_IMPORT){facts.put("objectCount",1L);facts.put("totalInflatedBytes",1L);facts.put("closureDigest","f".repeat(64));}
                else{WorkspaceResourceAttempt.requireImportedClosure(attempt,grant.plan());facts.put("indexTree","e".repeat(40));facts.put("policyDigest",binding().policyDigest());}
                WorkspaceResourceAttempt.transition(attempt,entered,entered.observed(new WorkspaceResourceAttempt.ObservedResult("SUCCESS",facts)));
            }catch(Exception failure){throw new IllegalStateException(failure);}
        }
        public void revokeAndSettle(Path attempt,UUID expected){
            if(!settle)return;
            try{var state=WorkspaceResourceAttempt.requireGrant(attempt,expected).state();if(state.phase()==WorkspaceResourceAttempt.Phase.SETTLED)return;
                if(state.phase()!=WorkspaceResourceAttempt.Phase.REVOKED){var revoked=state.revoked();WorkspaceResourceAttempt.transition(attempt,state,revoked);state=revoked;}
                WorkspaceResourceAttempt.transition(attempt,state,state.settled());
            }catch(Exception failure){throw new IllegalStateException(failure);}
        }
        public void verifyReady(Path originalAttempt,UUID expectedAttempt,WorkspaceResourcePlan plan,WorkspaceResourceAttempt.ObservedResult observed){assertEquals("TARGET_MATERIALIZED",observed.facts().get("phase"));}
    }
}
