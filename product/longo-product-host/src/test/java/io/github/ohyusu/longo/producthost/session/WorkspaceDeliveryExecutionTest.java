package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import java.nio.file.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Real original Local grant, worker and settler; verifier callbacks assert W boundaries and exact invocation counts. */
class WorkspaceDeliveryExecutionTest {
    @TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.NEVER) Path temporary;
    @org.junit.jupiter.api.BeforeEach void fixedRuntimeIsExplicit() {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getProperty("cfa.worker.jdk") != null
                && System.getProperty("cfa.worker.classpath") != null,
                "Delivery ownership qualification requires an explicit frozen JDK17/runtime bundle");
    }
    @Test void confirmedFastForwardThenVerifierFailedPreservesCommitAndReleasesOriginalGroup() throws Exception {
        try (var f = fixture()) {
            var count = new AtomicInteger(); var execution = new WorkspaceDeliveryExecution(f.owner.store(), f.worker, () -> {});
            var result = execution.advance(f.committed, f.authority, f.receipt, receipt -> {
                count.incrementAndGet(); assertRetained(f); return verification(receipt, AppProtocol.GitTargetVerificationStatus.FAILED);
            });
            assertTrue(result.settled(), diagnostic(result)); assertFalse(result.retained(), diagnostic(result));
            assertEquals("CONFIRMED", result.handoff().orElseThrow().facts().get("phase"));
            assertEquals(AppProtocol.GitTargetVerificationStatus.FAILED, result.verification().orElseThrow().status());
            assertEquals(f.receipt.commitOid(), git(f.plan.sourceRepositoryRoot(), "rev-parse", "HEAD").strip());
            assertAvailable(f); int executes = f.worker.executes;
            var replay = execution.advance(f.committed, f.authority, f.receipt, r -> { throw new AssertionError("Terminal verifier redispatched"); });
            assertFalse(replay.retained(), diagnostic(replay)); assertTrue(replay.verification().isEmpty()); assertEquals(executes, f.worker.executes); assertEquals(1, count.get());
            assertEquals(result.handoff(), execution.observe(f.committed, f.authority));
            var original = WorkspaceResourceAttempt.read(f.worker.path); var b = original.binding();
            var corrupted = new WorkspaceResourceAttempt.Binding(UUID.randomUUID(),b.ownerSessionId(),b.ownerKey(),b.resourceOperationId(),
                    b.planDigest(),b.groupId(),b.groupDigest(),b.attemptId(),b.action(),b.gateId(),b.gateFileIdentity(),b.workerBuildDigest(),b.policyDigest(),b.platformBinding(),b.deliveryAuthority());
            Files.write(f.worker.path, WorkspaceResourceAttempt.encode(new WorkspaceResourceAttempt.State(corrupted, original.phase(), original.enteredDomainIdentity(), original.observedResult())));
            assertThrows(IllegalStateException.class, () -> execution.observe(f.committed, f.authority));
            assertEquals(executes, f.worker.executes);
        }
    }
    @Test void unknownVerifierKeepsOriginalGroupAndRecoveryDoesNotRedispatchGit() throws Exception {
        try (var f = fixture()) {
            var execution = new WorkspaceDeliveryExecution(f.owner.store(), f.worker, () -> {});
            var first = execution.advance(f.committed, f.authority, f.receipt, r -> verification(r, AppProtocol.GitTargetVerificationStatus.UNKNOWN));
            assertTrue(first.retained(), diagnostic(first)); assertTrue(first.settled()); assertRetained(f); int executes = f.worker.executes;
            var second = execution.advance(f.committed, f.authority, f.receipt, r -> verification(r, AppProtocol.GitTargetVerificationStatus.UNKNOWN));
            assertTrue(second.retained(), diagnostic(second)); assertEquals(executes, f.worker.executes); assertRetained(f);
            var cleanups=new AtomicInteger();execution.cleanupOriginal(f.committed,f.authority,()->{assertRetained(f);cleanups.incrementAndGet();});
            assertEquals(1,cleanups.get());assertEquals(executes,f.worker.executes);assertRetained(f);
        }
    }
    @Test void verifierExceptionCannotBecomeNotStartedAfterConfirmedHandoff() throws Exception {
        try (var f = fixture()) {
            var result = new WorkspaceDeliveryExecution(f.owner.store(), f.worker, () -> {}).advance(f.committed, f.authority, f.receipt,
                    r -> { throw new IllegalStateException("result-publish-unknown"); });
            assertTrue(result.settled()); assertTrue(result.retained()); assertTrue(result.verification().isEmpty());
            assertEquals("CONFIRMED", result.handoff().orElseThrow().facts().get("phase")); assertRetained(f);
        }
    }
    @Test void existingPreparedIsRevokedWithoutSecondDispatchOrVerifier() throws Exception {
        try (var f = fixture()) {
            f.worker.skipExecute = true; f.worker.skipSettle = true;
            var execution = new WorkspaceDeliveryExecution(f.owner.store(), f.worker, () -> {});
            var first = execution.advance(f.committed, f.authority, f.receipt, r -> { throw new AssertionError("Unsettled verifier"); });
            assertFalse(first.settled()); assertTrue(first.retained()); assertRetained(f);
            assertEquals(WorkspaceResourceAttempt.Phase.PREPARED, WorkspaceResourceAttempt.read(f.worker.path).phase());
            f.worker.skipExecute = false; f.worker.skipSettle = false;
            var second = execution.advance(f.committed, f.authority, f.receipt, r -> { throw new AssertionError("Revoked verifier"); });
            assertTrue(second.settled(), diagnostic(second)); assertFalse(second.retained(), diagnostic(second)); assertEquals(1, f.worker.executes);
            assertTrue(second.handoff().isEmpty()); assertAvailable(f);
            assertEquals(f.receipt.parentOid(), git(f.plan.sourceRepositoryRoot(), "rev-parse", "HEAD").strip());
        }
    }
    @Test void unconfirmedSettlementDoesNotInvokeVerifierDespiteSuccessObservation() throws Exception {
        try (var f = fixture()) {
            f.worker.skipSettle = true;
            var result = new WorkspaceDeliveryExecution(f.owner.store(), f.worker, () -> {}).advance(f.committed, f.authority, f.receipt,
                    r -> { throw new AssertionError("Verifier ran before original settlement"); });
            assertFalse(result.settled()); assertTrue(result.retained()); assertTrue(result.handoff().isEmpty()); assertRetained(f);
            var attempt = WorkspaceResourceAttempt.read(f.worker.path); assertEquals(WorkspaceResourceAttempt.Phase.ENTERED, attempt.phase());
            assertEquals("CONFIRMED", attempt.observedResult().orElseThrow().facts().get("phase"));
        }
    }

    private Fixture fixture() throws Exception {
        var factory = new WorkspaceResourceAdmissionTest(); factory.temporary = temporary;
        var owner = factory.fixture(); var original = owner.plan(); Path source = original.sourceRepositoryRoot();
        git(source, "init", "-b", "main"); Files.writeString(source.resolve("workspace/tracked.txt"), "base\n");
        git(source, "add", "--all"); commit(source, "base");
        var budget = new WorkspaceResourcePlan.MaterializationBudget(32L << 20,64L << 20,10000,8L << 20,128L << 20,30,10000,15000,1000,new BigDecimal("0.05"),1);
        var snapshot = GitResourceWorkerLauncher.inspectSource(jdk(), classpath(), Path.of(System.getProperty("user.home")), source, source.resolve("workspace"), budget);
        var plan = new WorkspaceResourcePlan(original.storeId(),1,original.ownerSessionId(),original.ownerKey(),original.resourceOperationId(),
                snapshot.repositoryRoot(),snapshot.gitCommonDirectory(),snapshot.workspaceRelative(),snapshot.baseBranch(),snapshot.baseCommit(),snapshot.dirty(),snapshot.capabilityDigest(),
                snapshot.checkoutPolicy(),original.targetRepositoryRoot(),original.targetGitDirectory(),original.executionWorkspace(),original.taskRef(),budget,original.createdAt());
        var real = new GitResourceWorkerLauncher(jdk(), classpath(), Path.of(System.getProperty("user.home")), owner.data(), plan);
        var committed = new WorkspaceResourceAdmission(owner.store(),owner.access(),(s,p)->{},real).prepare(owner.created().lookupRef(),owner.created().result().sessionRef(),plan,"");
        var creation = new WorkspaceResourceExecution(owner.store(),(s,p)->{},real);
        assertEquals(WorkspaceResourceExecution.Outcome.SNAPSHOT_IMPORTED, creation.advance(committed).outcome());
        assertEquals(WorkspaceResourceExecution.Outcome.READY, creation.advance(committed).outcome());
        Files.writeString(plan.executionWorkspace().resolve("tracked.txt"), "reviewed\n"); git(plan.targetRepositoryRoot(), "add", "--all"); commit(plan.targetRepositoryRoot(), "reviewed");
        String oid = git(plan.targetRepositoryRoot(), "rev-parse", "HEAD").strip();
        var closure = real.inspectClosure(plan.targetRepositoryRoot(),plan.executionWorkspace(),oid);
        var receipt = new AppProtocol.GitCommitReceipt(UUID.randomUUID().toString(),plan.ownerSessionId().value(),"run-delivery",oid,plan.sourceBaseCommit(),closure.baseTree(),"compileflow/task","reviewed",Instant.now().toString());
        var authority = new WorkspaceResourceDeliveryAuthority(receipt.operationId(),"1".repeat(64),WorkspaceResourceDeliveryAuthority.commitReceiptDigest(receipt),plan.ownerSessionId(),receipt.runId(),committed.digest(),
                plan.targetRepositoryRoot(),plan.targetGitDirectory(),plan.executionWorkspace(),oid,closure.baseTree(),closure.closureDigest(),source,plan.sourceGitCommonDirectory(),source.resolve("workspace"),plan.sourceBaseBranch().orElseThrow(),plan.sourceBaseCommit());
        return new Fixture(owner,plan,committed,authority,receipt,new Worker(real));
    }
    private record Fixture(WorkspaceResourceAdmissionTest.Fixture owner,WorkspaceResourcePlan plan,WorkspaceResourcePreparation.CommittedResourcePlan committed,
            WorkspaceResourceDeliveryAuthority authority,AppProtocol.GitCommitReceipt receipt,Worker worker) implements AutoCloseable {
        public void close() { owner.close(); }
    }
    private static final class Worker implements WorkspaceResourceExecution.FixedWorker {
        final GitResourceWorkerLauncher real; int executes; boolean skipExecute, skipSettle; Path path;
        Worker(GitResourceWorkerLauncher real) { this.real=real; }
        public WorkspaceResourceExecution.RuntimeBinding binding(){return real.binding();}
        public void execute(Path p,UUID id){path=p;executes++;if(!skipExecute)real.execute(p,id);}
        public void revokeAndSettle(Path p,UUID id){if(!skipSettle)real.revokeAndSettle(p,id);}
        public void verifyReady(Path p,UUID id,WorkspaceResourcePlan plan,WorkspaceResourceAttempt.ObservedResult observed){throw new AssertionError("CREATE verifier used for DELIVERY");}
    }
    private static AppProtocol.GitTargetVerification verification(AppProtocol.GitCommitReceipt receipt,AppProtocol.GitTargetVerificationStatus status){
        return new AppProtocol.GitTargetVerification(status,"original-verifier-attempt","1".repeat(64),"2".repeat(64),receipt.treeOid(),"3".repeat(64),
                status==AppProtocol.GitTargetVerificationStatus.FAILED?"3".repeat(64):"",status==AppProtocol.GitTargetVerificationStatus.FAILED?"4".repeat(64):"",
                "verification.fixture","Original verifier fixture result");
    }
    private static void assertRetained(Fixture f){for(Path path:f.authority.requiredWorkspaces())assertThrows(IllegalStateException.class,()->WorkspaceRunLeases.acquireRunLease(path));}
    private static void assertAvailable(Fixture f){for(Path path:f.authority.requiredWorkspaces())try(var ignored=WorkspaceRunLeases.acquireRunLease(path)){assertNotNull(ignored);}}
    private static String diagnostic(WorkspaceDeliveryExecution.Result result){return result.diagnostic().map(t->{var s=new java.io.StringWriter();t.printStackTrace(new java.io.PrintWriter(s));return s.toString();}).orElse("no diagnostic");}
    private static Path jdk(){return Path.of(System.getProperty("cfa.worker.jdk"));}
    private static List<Path> classpath(){return Arrays.stream(System.getProperty("cfa.worker.classpath").split(java.io.File.pathSeparator)).map(Path::of).toList();}
    private static void commit(Path root,String message)throws Exception{git(root,"-c","user.name=Delivery Test","-c","user.email=delivery@example.invalid","commit","-m",message);}
    private static String git(Path directory,String...arguments)throws Exception{
        var command=new ArrayList<String>(List.of("/usr/bin/git","-C",directory.toString()));command.addAll(List.of(arguments));
        var builder=new ProcessBuilder(command).redirectErrorStream(true);builder.environment().put("GIT_OPTIONAL_LOCKS","0");builder.environment().put("GIT_CONFIG_NOSYSTEM","1");builder.environment().put("GIT_CONFIG_GLOBAL","/dev/null");
        var result=FixtureProcesses.run(builder,java.time.Duration.ofSeconds(15),1<<20);
        assertEquals(0,result.exitCode(),result.output());return result.output();
    }
}
