package io.github.ohyusu.longo.producthost.session;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Original Local creation and Product resource ownership with real fixed worker and settler JVMs. */
class WorkspaceResourceWorkerIntegrationTest {
    @TempDir Path temporary;
    @org.junit.jupiter.api.BeforeEach void fixedRuntimeIsExplicit() {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getProperty("cfa.worker.jdk") != null
                && System.getProperty("cfa.worker.classpath") != null,
                "Real worker qualification requires an explicit frozen JDK17/runtime bundle");
    }

    @Test void originalLocalCreationReachesReadyThroughTwoIndependentWorkerSettlements() throws Exception {
        try(var fixture=fixture()) {
            var plan=actualPlan(fixture);var worker=worker(fixture,plan);var authorizationChecks=new AtomicInteger();
            var access=(WorkspaceResourceAdmission.CurrentResourceAccess)(session,p)->{
                assertEquals(fixture.created().result().sessionRef(),session);assertEquals(plan,p);authorizationChecks.incrementAndGet();
            };
            Path source=plan.sourceRepositoryRoot();
            String beforeStatus=git(source,"status","--porcelain=v1");String beforeHead=git(source,"rev-parse","HEAD");
            String beforeDirty=Files.readString(source.resolve("workspace/tracked.txt"));byte[] index=Files.readAllBytes(source.resolve(".git/index"));
            var committed=new WorkspaceResourceAdmission(fixture.store(),fixture.access(),access,worker)
                    .prepare(fixture.created().lookupRef(),fixture.created().result().sessionRef(),plan,"");
            var observer=new WorkerObserver(worker);
            var execution=new WorkspaceResourceExecution(fixture.store(),access,observer);
            assertOutcome(WorkspaceResourceExecution.Outcome.SNAPSHOT_IMPORTED,execution.advance(committed));
            var imported=WorkspaceResourceAttempt.read(observer.attempt);UUID firstAttempt=imported.binding().attemptId();
            assertEquals(WorkspaceResourceAttempt.Phase.SETTLED,imported.phase());
            assertEquals("SNAPSHOT_IMPORTED",imported.observedResult().orElseThrow().facts().get("phase"));
            assertOutcome(WorkspaceResourceExecution.Outcome.READY,execution.advance(committed));
            var materialized=WorkspaceResourceAttempt.read(observer.attempt);
            assertNotEquals(firstAttempt,materialized.binding().attemptId());assertEquals(imported.binding().gateId(),materialized.binding().gateId());
            assertNotEquals(imported.enteredDomainIdentity(),materialized.enteredDomainIdentity());
            assertEquals(2,observer.executes);assertEquals(2,observer.settles);assertEquals(1,observer.verifies);
            assertEquals("refs/heads/longo/task",git(plan.targetRepositoryRoot(),"symbolic-ref","HEAD").trim());
            assertEquals(plan.sourceBaseCommit(),git(plan.targetRepositoryRoot(),"rev-parse","HEAD").trim());
            assertEquals("clean\n",Files.readString(plan.executionWorkspace().resolve("tracked.txt")));
            assertFalse(Files.exists(plan.executionWorkspace().resolve("untracked.txt")));
            assertEquals("",git(plan.targetRepositoryRoot(),"status","--porcelain=v1"));git(plan.targetRepositoryRoot(),"fsck","--full","--strict");
            assertArrayEquals(index,Files.readAllBytes(source.resolve(".git/index")));
            assertEquals(beforeStatus,git(source,"status","--porcelain=v1"));assertEquals(beforeHead,git(source,"rev-parse","HEAD"));
            assertEquals(beforeDirty,Files.readString(source.resolve("workspace/tracked.txt")));
            var metadata=WorkspaceResourceDocuments.read(Files.readAllBytes(committed.originalPackage().resolve("metadata.json")),32768);
            assertEquals("READY",WorkspaceResourceDocuments.string(WorkspaceResourceDocuments.object(metadata,"resourceRelation"),"workspacePreparation"));
            assertOutcome(WorkspaceResourceExecution.Outcome.READY,execution.advance(committed));
            assertEquals(2,observer.executes);assertEquals(1,fixture.sessions().size());assertEquals(0,fixture.models().get());
            assertTrue(authorizationChecks.get()>=4);
            for(Path path:fixture.required())try(var ignored=WorkspaceRunLeases.acquireRunLease(path)){assertNotNull(ignored);}
        }
    }

    @Test void independentSettlerRevokesPreparedBeforeLateRealExecuteAndSameOperationRetries() throws Exception {
        try(var fixture=fixture()) {
            var plan=actualPlan(fixture);var worker=worker(fixture,plan);
            var committed=new WorkspaceResourceAdmission(fixture.store(),fixture.access(),(s,p)->{},worker)
                    .prepare(fixture.created().lookupRef(),fixture.created().result().sessionRef(),plan,"");
            var observer=new WorkerObserver(worker){
                @Override public void execute(Path path,UUID id){
                    attempt=path;executes++;
                    worker.revokeAndSettle(path,id);
                    try{var before=WorkspaceResourceAttempt.read(path);assertEquals(WorkspaceResourceAttempt.Phase.SETTLED,before.phase());
                        assertTrue(before.enteredDomainIdentity().isEmpty());worker.execute(path,id);
                        assertEquals(before,WorkspaceResourceAttempt.read(path));assertFalse(Files.exists(plan.targetRepositoryRoot()));
                    }catch(Exception failure){throw new IllegalStateException(failure);}
                }
            };
            assertOutcome(WorkspaceResourceExecution.Outcome.RETRY_SAME,new WorkspaceResourceExecution(fixture.store(),(s,p)->{},observer).advance(committed));
            UUID revoked=WorkspaceResourceAttempt.read(observer.attempt).binding().attemptId();
            var retry=new WorkerObserver(worker);var execution=new WorkspaceResourceExecution(fixture.store(),(s,p)->{},retry);
            assertOutcome(WorkspaceResourceExecution.Outcome.SNAPSHOT_IMPORTED,execution.advance(committed));
            assertNotEquals(revoked,WorkspaceResourceAttempt.read(retry.attempt).binding().attemptId());
            assertEquals(plan.resourceOperationId(),WorkspaceResourceAttempt.read(retry.attempt).binding().resourceOperationId());
            assertOutcome(WorkspaceResourceExecution.Outcome.READY,execution.advance(committed));
            assertEquals(1,fixture.sessions().size());assertEquals(0,fixture.models().get());
        }
    }

    @Test void liveOriginalGatePreventsRealWorkerAndSettlerAndRetainsWholeGroup() throws Exception {
        try(var fixture=fixture()) {
            var plan=actualPlan(fixture);var worker=worker(fixture,plan);
            var committed=new WorkspaceResourceAdmission(fixture.store(),fixture.access(),(s,p)->{},worker)
                    .prepare(fixture.created().lookupRef(),fixture.created().result().sessionRef(),plan,"");
            final Process[] holder=new Process[1];
            Path readyDirectory=Files.createTempDirectory(temporary,"gate-ready-");
            Path ready=readyDirectory.resolve("ready"),pending=readyDirectory.resolve("ready.pending");
            var observer=new WorkerObserver(worker){
                @Override public void execute(Path path,UUID id){
                    attempt=path;executes++;
                    try{
                        long start=System.nanoTime();
                        holder[0]=new ProcessBuilder(jdk().resolve("bin/java").toString(),"-cp",System.getProperty("java.class.path"),
                                GateHolder.class.getName(),path.resolveSibling("execution.lock").toString(),ready.toString())
                                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
                        while(true){
                            if(System.nanoTime()-start>=TimeUnit.SECONDS.toNanos(5))throw new java.util.concurrent.TimeoutException("gate holder did not become ready");
                            if(Files.exists(ready,LinkOption.NOFOLLOW_LINKS))break;
                            if(!holder[0].isAlive())throw new java.io.IOException("gate holder exited before readiness: "+holder[0].exitValue());
                            Thread.sleep(10);
                        }
                        assertTrue(holder[0].isAlive(),"gate holder exited after readiness");
                        assertEquals("LOCKED",Files.readString(ready,StandardCharsets.UTF_8));
                        worker.execute(path,id);
                        assertEquals(WorkspaceResourceAttempt.Phase.PREPARED,WorkspaceResourceAttempt.read(path).phase());
                    }catch(InterruptedException failure){Thread.currentThread().interrupt();throw new IllegalStateException(failure);
                    }catch(Exception failure){throw new IllegalStateException(failure);}
                }
            };
            var execution=new WorkspaceResourceExecution(fixture.store(),(s,p)->{},observer);
            Throwable holderFailure=null;
            try{
                assertOutcome(WorkspaceResourceExecution.Outcome.RECONCILE,execution.advance(committed));
                var group=WorkspaceResourceGroup.read(observer.attempt.resolveSibling("group.json"));
                assertEquals(WorkspaceResourceGroup.Phase.RETAINED,group.phase());
                assertEquals(WorkspaceResourceGroup.required(plan,WorkspaceResourceAttempt.Action.SNAPSHOT_IMPORT),group.identity().requiredWorkspaces());
                for(Path path:fixture.required())assertThrows(IllegalStateException.class,()->WorkspaceRunLeases.acquireRunLease(path));
                assertFalse(Files.exists(plan.targetRepositoryRoot()));
            }catch(Exception|Error failure){holderFailure=failure;throw failure;
            }finally{
                FixtureProcesses.cleanup(holder[0],java.time.Duration.ofSeconds(5),holderFailure,ready,pending,readyDirectory);
            }
            assertNotNull(holder[0]);assertEquals(0,holder[0].exitValue(),"gate holder did not exit after stdin release");
            // Process exit above is no settlement authority; only the next independent original settler decides.
            assertEquals(WorkspaceResourceAttempt.Phase.PREPARED,WorkspaceResourceAttempt.read(observer.attempt).phase());
            assertOutcome(WorkspaceResourceExecution.Outcome.RETRY_SAME,execution.advance(committed));
            assertEquals(1,observer.executes);assertEquals(WorkspaceResourceAttempt.Phase.SETTLED,WorkspaceResourceAttempt.read(observer.attempt).phase());
            assertTrue(WorkspaceResourceAttempt.read(observer.attempt).enteredDomainIdentity().isEmpty());
            for(Path path:fixture.required())try(var ignored=WorkspaceRunLeases.acquireRunLease(path)){assertNotNull(ignored);}
        }
    }

    public static final class GateHolder {
        public static void main(String[] args)throws Exception {
            try(var channel=java.nio.channels.FileChannel.open(Path.of(args[0]),StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);
                    var lock=channel.tryLock()){
                if(lock==null)throw new IllegalStateException("gate-busy");
                Path ready=Path.of(args[1]),pending=ready.resolveSibling("ready.pending");
                Files.writeString(pending,"LOCKED",StandardCharsets.UTF_8,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);
                Files.move(pending,ready,StandardCopyOption.ATOMIC_MOVE);
                System.in.read();
            }
        }
    }

    private WorkspaceResourceAdmissionTest.Fixture fixture()throws Exception{
        var factory=new WorkspaceResourceAdmissionTest();factory.temporary=temporary;return factory.fixture();
    }
    private WorkspaceResourcePlan actualPlan(WorkspaceResourceAdmissionTest.Fixture fixture)throws Exception{
        var original=fixture.plan();Path source=original.sourceRepositoryRoot();git(source,"init","-b","main");
        Files.writeString(source.resolve("workspace/tracked.txt"),"clean\n");Files.write(source.resolve("workspace/binary.bin"),new byte[]{0,1,2,13,10,-1});
        git(source,"add","--all");git(source,"-c","user.name=Resource Test","-c","user.email=resource@example.invalid","commit","-m","base");
        Files.writeString(source.resolve("workspace/tracked.txt"),"dirty\n");Files.writeString(source.resolve("workspace/untracked.txt"),"untracked\n");
        var budget=new WorkspaceResourcePlan.MaterializationBudget(32L<<20,64L<<20,10000,8L<<20,128L<<20,30,10000,15000,1000,new BigDecimal("0.05"),1);
        var snapshot=GitResourceWorkerLauncher.inspectSource(jdk(),classpath(),Path.of(System.getProperty("user.home")),source,source.resolve("workspace"),budget);
        return new WorkspaceResourcePlan(original.storeId(),original.layoutVersion(),original.ownerSessionId(),original.ownerKey(),original.resourceOperationId(),
                snapshot.repositoryRoot(),snapshot.gitCommonDirectory(),snapshot.workspaceRelative(),snapshot.baseBranch(),snapshot.baseCommit(),snapshot.dirty(),snapshot.capabilityDigest(),
                snapshot.checkoutPolicy(),original.targetRepositoryRoot(),original.targetGitDirectory(),original.executionWorkspace(),original.taskRef(),budget,original.createdAt());
    }
    private GitResourceWorkerLauncher worker(WorkspaceResourceAdmissionTest.Fixture fixture,WorkspaceResourcePlan plan)throws Exception{
        return new GitResourceWorkerLauncher(jdk(),classpath(),Path.of(System.getProperty("user.home")),fixture.data(),plan);
    }
    private static Path jdk(){return Path.of(System.getProperty("cfa.worker.jdk",System.getProperty("java.home")));}
    private static List<Path> classpath(){return Arrays.stream(System.getProperty("cfa.worker.classpath",System.getProperty("java.class.path")).split(java.io.File.pathSeparator)).filter(s->!s.isEmpty()).map(Path::of).toList();}
    private static void assertOutcome(WorkspaceResourceExecution.Outcome expected,WorkspaceResourceExecution.Result actual){
        assertEquals(expected,actual.outcome(),()->actual.diagnostic().map(failure->{var out=new java.io.StringWriter();failure.printStackTrace(new java.io.PrintWriter(out));return out.toString();}).orElse("no diagnostic"));
    }
    private static String git(Path directory,String...arguments)throws Exception{
        var command=new ArrayList<String>(List.of("/usr/bin/git","-C",directory.toString()));command.addAll(List.of(arguments));
        var builder=new ProcessBuilder(command).redirectErrorStream(true);builder.environment().put("GIT_OPTIONAL_LOCKS","0");builder.environment().put("GIT_CONFIG_NOSYSTEM","1");builder.environment().put("GIT_CONFIG_GLOBAL","/dev/null");
        var result=FixtureProcesses.run(builder,java.time.Duration.ofSeconds(15),1<<20);
        assertEquals(0,result.exitCode(),result.output());return result.output();
    }
    private static class WorkerObserver implements WorkspaceResourceExecution.FixedWorker {
        final GitResourceWorkerLauncher worker;Path attempt;int executes,settles,verifies;
        WorkerObserver(GitResourceWorkerLauncher worker){this.worker=worker;}
        public WorkspaceResourceExecution.RuntimeBinding binding(){return worker.binding();}
        public void execute(Path path,UUID id){attempt=path;executes++;worker.execute(path,id);
            try{var state=WorkspaceResourceAttempt.read(path);assertEquals(WorkspaceResourceAttempt.Phase.ENTERED,state.phase());assertTrue(state.enteredDomainIdentity().orElseThrow().startsWith("jvm:"));assertTrue(state.observedResult().isPresent());if(!state.observedResult().orElseThrow().outcome().equals("SUCCESS"))throw new IllegalStateException(state.observedResult().orElseThrow().toString());}
            catch(Exception failure){throw new IllegalStateException(failure);}}
        public void revokeAndSettle(Path path,UUID id){settles++;worker.revokeAndSettle(path,id);}
        public void verifyReady(Path path,UUID id,WorkspaceResourcePlan plan,WorkspaceResourceAttempt.ObservedResult result){verifies++;worker.verifyReady(path,id,plan,result);}
    }
}
