package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidence;
import io.github.ohyusu.longo.code.evidence.*;
import io.github.ohyusu.longo.code.execution.*;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.delivery.*;
import io.github.ohyusu.longo.producthost.evidence.ProductRunEvidenceStore;
import io.github.ohyusu.longo.producthost.workspace.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Public Router consumer: real Local authority, isolated Git worker/settler and actual target javac verifier. */
class ProductManagedDeliveryCombinedTest {
    @TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.NEVER) Path temporary;
    @org.junit.jupiter.api.BeforeEach void runtimeIsExplicit() {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getProperty("cfa.worker.jdk") != null && System.getProperty("cfa.worker.classpath") != null,
                "Combined delivery qualification requires an explicit frozen worker runtime");
    }
    @Test void publicConsumerConfirmsFastForwardAndActualTargetVerifierPassed() throws Exception { scenario("passed"); }
    @Test void publicConsumerKeepsFastForwardFactWhenActualTargetVerifierFails() throws Exception { scenario("failed"); }
    @Test void unknownOriginalVerifierRetainsWAndPublicRecoveryDoesNotRedispatch() throws Exception { scenario("unknown"); }

    @Test void sameSizeAndMtimeTargetTamperCannotReuseHistoricalPassedAsCurrentComplete() throws Exception { scenario("tampered"); }

    @Test void sameSizeAndMtimeTargetTamperCannotRemainCurrentCleanAfterFailedVerification() throws Exception { scenario("failed-tampered"); }

    @Test void publicConsumerPreservesRestrictedTargetBeforeCheckout() throws Exception { scenario("restricted"); }

    @Test void sourceReceiptDoesNotAuthorizePermissionsChangedAfterReview() throws Exception { scenario("reviewed-drift"); }

    private void scenario(String mode) throws Exception {
        var factory = new WorkspaceResourceAdmissionTest(); factory.temporary = temporary;
        try (var original = factory.fixture()) {
            var seed = original.plan(); Path source = seed.sourceRepositoryRoot();
            git(source, "init", "-b", "main"); git(source,"config","user.name","Combined Delivery"); git(source,"config","user.email","delivery@example.invalid");
            String before = "class A { int value=1; }\n", after = "class A { int value=2; }\n";
            Path sourceFile = source.resolve("workspace/A.java");
            Path sourceScript = source.resolve("workspace/check.sh");
            Files.writeString(sourceFile, before);
            Files.createFile(sourceScript, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwxrwxrwx")));
            Files.writeString(sourceScript, "#!/bin/sh\nexit 0\n");
            git(source,"add","--all"); git(source,"commit","-m","base");
            // Keep a real free-volume guard for this 32 MiB fixture without reserving 5% of the host disk.
            var budget = new WorkspaceResourcePlan.MaterializationBudget(32L<<20,64L<<20,10000,8L<<20,128L<<20,30,10000,20000,1L<<30,new BigDecimal("0.001"),1);
            var snapshot = GitResourceWorkerLauncher.inspectSource(jdk(),classpath(),userHome(),source,source.resolve("workspace"),budget);
            var plan = new WorkspaceResourcePlan(seed.storeId(),1,seed.ownerSessionId(),seed.ownerKey(),seed.resourceOperationId(),snapshot.repositoryRoot(),snapshot.gitCommonDirectory(),
                    snapshot.workspaceRelative(),snapshot.baseBranch(),snapshot.baseCommit(),snapshot.dirty(),snapshot.capabilityDigest(),snapshot.checkoutPolicy(),
                    seed.targetRepositoryRoot(),seed.targetGitDirectory(),seed.executionWorkspace(),seed.taskRef(),budget,seed.createdAt());
            var worker = new GitResourceWorkerLauncher(jdk(),classpath(),userHome(),original.data(),plan);
            var committed = new WorkspaceResourceAdmission(original.store(),original.access(),(s,p)->{},worker)
                    .prepare(original.created().lookupRef(),original.created().result().sessionRef(),plan,"");
            var preparation = new WorkspaceResourceExecution(original.store(),(s,p)->{},worker);
            var imported = preparation.advance(committed);
            assertEquals(WorkspaceResourceExecution.Outcome.SNAPSHOT_IMPORTED,imported.outcome(),
                    () -> "Snapshot import failed at " + temporary + ": " + imported);
            assertEquals(WorkspaceResourceExecution.Outcome.READY,preparation.advance(committed).outcome());
            assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(plan.targetRepositoryRoot()));
            var regularPermissions = Files.getPosixFilePermissions(sourceFile);
            var executablePermissions = Files.getPosixFilePermissions(sourceScript);
            assertEquals(regularPermissions, Files.getPosixFilePermissions(plan.executionWorkspace().resolve("A.java")));
            assertEquals(executablePermissions, Files.getPosixFilePermissions(plan.executionWorkspace().resolve("check.sh")));
            git(plan.targetRepositoryRoot(),"config","user.name","Combined Delivery"); git(plan.targetRepositoryRoot(),"config","user.email","delivery@example.invalid");
            Files.writeString(plan.executionWorkspace().resolve("A.java"), after);
            Path privateFile = plan.executionWorkspace().resolve("private.txt");
            boolean reviewedDrift = mode.equals("reviewed-drift");
            if (reviewedDrift) {
                Files.createFile(privateFile, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                Files.writeString(privateFile, "reviewed private content");
            }

            Path bin = Files.createDirectory(temporary.resolve("bin")), output = Files.createDirectory(temporary.resolve("classes"));
            Path count = temporary.resolve("command-entries"), fail = temporary.resolve("fail-target"), evidenceFault = temporary.resolve("evidence-fault-path");
            Path compiler = bin.resolve("javac"); String actual = Path.of(System.getProperty("java.home"),"bin","javac").toString();
            Files.writeString(compiler,"#!/bin/sh\nprintf 'entry\\n' >> '"+count+"'\nif test -f '"+fail+"'; then exit 1; fi\n'"+actual+"' \"$@\"\nresult=$?\nif test -f '"+evidenceFault+"'; then mkdir -- \"$(cat '"+evidenceFault+"')\"; fi\nexit \"$result\"\n");
            assertTrue(compiler.toFile().setExecutable(true,true));
            SessionId session = plan.ownerSessionId(); RunId run = RunId.of("combined-run"); TrustedVerifierSpec spec; String expected;
            try (CodeWorkspace workspace = CodeWorkspace.builder(plan.executionWorkspace()).artifactDirectory(temporary.resolve("reviewed-artifacts")).maximumCommandDuration(Duration.ofSeconds(20)).build()) {
                var verified = CommandTool.create(workspace).handler().execute(new ToolInvocation(run,TurnId.of("reviewed-turn"),ToolCallId.of("reviewed-compile"),"run_command",
                        ToolInput.json(CodeJson.write(Map.of("argv",List.of(compiler.toString(),"-d",output.toString(),"A.java"),"timeoutSeconds",10))),Map.of()),
                        new ToolExecutionContext(Instant.now().plusSeconds(25),()->false)).toCompletableFuture().get(30,TimeUnit.SECONDS);
                assertEquals(ToolResult.Outcome.SUCCEEDED,verified.outcome(),verified.toString());
                String command = CodeJson.object(verified.structuredJson().orElseThrow()).get("commandDigest").stringValue();
                spec = workspace.evidence().trustedVerifierSpec(command).orElseThrow(); expected = workspace.productSnapshot().currentTree().digest();
            }
            var evidence = new ProductRunEvidenceStore(temporary.resolve("evidence"),source.resolve("workspace"));
            evidence.writeTrustedVerifierSpec(session,run,spec);
            var verification = Map.<String,Object>of("required",true,"relation","CURRENT","kind","TEST","commandDigest",spec.originalCommandDigest(),
                    "workspaceDigest",expected,"currentWorkspaceDigest",expected,"scopeComplete",true,"evidenceComplete",true,"admitted",true);
            var changes = new ArrayList<CodeWorkspaceDiffEntry>();
            changes.add(new CodeWorkspaceDiffEntry("A.java",CodeDigests.sha256(before),CodeDigests.sha256(after),-1,-1,"","",0,false,
                    CodeWorkspaceDiffEntry.DIFF_UNAVAILABLE,"Fixture retains exact content digests"));
            if (reviewedDrift) changes.add(new CodeWorkspaceDiffEntry("private.txt","absent",CodeDigests.sha256("reviewed private content"),-1,-1,
                    "","",0,false,CodeWorkspaceDiffEntry.DIFF_UNAVAILABLE,"Fixture retains exact content digests"));
            evidence.write(new CodeSessionRunEvidence(session,1,run,Instant.now(),CodeSessionRunEvidence.TerminalType.COMPLETED,
                    Map.of("status","COMPLETED","runtimeTermination","COMPLETED","verification",verification,"artifacts",List.of(),"changeCount",changes.size(),"changeEvidenceTruncated",false), changes));
            var targetVerifier = new ProductTargetVerifier(evidence,(target,artifacts,trusted)->{
                assertEquals(source.resolve("workspace"),target);
                if(mode.equals("unknown")) Files.writeString(evidenceFault,artifacts.getParent().resolve("verification-evidence.json").toString());
                return CodeWorkspace.builder(target).artifactDirectory(artifacts).maximumCommandDuration(Duration.ofSeconds(20)).build();
            });
            var accessChecks = new AtomicInteger();
            var managed = new ProductManagedDeliveryService(original.store(),original.access(),id->{assertEquals(session,id);accessChecks.incrementAndGet();},
                    new ProductManagedDeliveryService.WorkerConfiguration(jdk(),classpath(),userHome()),evidence,targetVerifier);
            var environment = ProductExecutionEnvironment.worktree(plan.executionWorkspace(),session);
            var router = new ProductGitDeliveryRouter(id->{assertEquals(session,id);return environment;},
                    ProductDeliveryEvidenceSource.local(evidence),source.resolve("workspace"))
                    .withManagedDelivery(managed);
            var preview = router.preview(new AppProtocol.GitDeliveryPreviewParams(session.value(),run.value()));
            assertEquals(AppProtocol.GitDeliveryPreviewOutcome.READY,preview.outcome(),preview.toString());
            assertEquals(plan.sourceBaseCommit(),git(source,"rev-parse","HEAD"));
            var params = new AppProtocol.GitDeliveryCommitParams(UUID.randomUUID().toString(),session.value(),run.value(),preview.headOid(),preview.treeOid(),preview.previewDigest(),"Apply verified A change");
            if(mode.startsWith("failed")) Files.writeString(fail,"target verifier returns nonzero\n");
            if (reviewedDrift) {
                var sourceService = new ProductGitDeliveryService(plan.executionWorkspace(), evidence, Optional.empty(), AppProtocol.GitDeliveryTargetKind.MANAGED);
                var committedSource = managed.commitSource(environment, params, () -> sourceService.commit(params));
                assertEquals(1, committedSource.receipt().size(), committedSource.toString());
                Files.setPosixFilePermissions(privateFile, PosixFilePermissions.fromString("rw-r--r--"));
                var targetBefore = fingerprint(source);
                var rejected = router.commit(params);
                assertEquals(committedSource.receipt(), rejected.receipt());
                assertEquals(AppProtocol.GitTargetHandoffStatus.NOT_STARTED, rejected.targetHandoff().status(), rejected.toString());
                assertEquals("git.reviewed-workspace-mismatch", rejected.targetHandoff().reasonCode());
                assertEquals(AppProtocol.GitTargetVerificationStatus.NOT_STARTED, rejected.targetVerification().status());
                assertFalse(rejected.deliveryComplete());
                assertFalse(Files.exists(source.resolve("workspace/private.txt")));
                assertEquals(targetBefore, fingerprint(source), "Object database, index, refs and worktree must match");
                try (var controls = Files.walk(original.data())) {
                    var rejection = controls.filter(path -> path.getFileName().toString().equals("reviewed-workspace-mismatch.json")).findFirst().orElseThrow();
                    var attempt = WorkspaceResourceAttempt.read(rejection.resolveSibling("attempt.json"));
                    assertEquals(WorkspaceResourceAttempt.Phase.SETTLED, attempt.phase());
                    assertTrue(attempt.enteredDomainIdentity().isEmpty());
                    assertEquals(WorkspaceResourceGroup.Phase.SETTLED_TERMINAL, WorkspaceResourceGroup.read(rejection.resolveSibling("group.json")).phase());
                }
                Files.setPosixFilePermissions(privateFile, PosixFilePermissions.fromString("rw-------"));
                assertEquals(rejected.targetHandoff(), router.reconcile(params).targetHandoff());
                assertEquals(rejected.targetHandoff(), router.commit(params).targetHandoff(), "Restoring modes cannot redispatch a settled decision");
                assertEquals(targetBefore, fingerprint(source));
                assertEquals(1, Files.readAllLines(count).size());
                return;
            }
            if (mode.equals("restricted")) {
                var privateMode = PosixFilePermissions.fromString("rw-------");
                if (regularPermissions.equals(privateMode)) privateMode = PosixFilePermissions.fromString("r--------");
                Files.setPosixFilePermissions(sourceFile, privateMode);
                byte[] index = Files.readAllBytes(source.resolve(".git/index"));
                var rejected = router.commit(params);
                assertFalse(rejected.receipt().isEmpty(), rejected.toString());
                assertEquals(AppProtocol.GitTargetHandoffStatus.NOT_STARTED, rejected.targetHandoff().status(), rejected.toString());
                assertEquals("git.target-file-permissions-mismatch", rejected.targetHandoff().reasonCode());
                assertEquals(AppProtocol.GitTargetVerificationStatus.NOT_STARTED, rejected.targetVerification().status());
                assertFalse(rejected.deliveryComplete());
                assertEquals(plan.sourceBaseCommit(), git(source, "rev-parse", "HEAD"));
                assertEquals(before, Files.readString(sourceFile));
                assertEquals(privateMode, Files.getPosixFilePermissions(sourceFile));
                assertArrayEquals(index, Files.readAllBytes(source.resolve(".git/index")));
                var beforeQuery = fingerprint(source);
                var recovered = router.reconcile(params);
                assertEquals(rejected.receipt(), recovered.receipt());
                assertEquals(rejected.targetHandoff(), recovered.targetHandoff());
                assertEquals(beforeQuery, fingerprint(source), "Read-only recovery must preserve the target");
                assertEquals(1, Files.readAllLines(count).size(), "Only the reviewed verifier ran");
                return;
            }
            var result = router.commit(params);
            assertFalse(result.receipt().isEmpty(),result.toString()); var receipt = result.receipt().get(0);
            assertEquals(AppProtocol.GitTargetHandoffStatus.CONFIRMED,result.targetHandoff().status(),result.toString());
            assertEquals(receipt.commitOid(),git(source,"rev-parse","HEAD")); assertEquals(receipt.treeOid(),git(source,"rev-parse","HEAD^{tree}"));
            assertEquals(after,Files.readString(source.resolve("workspace/A.java"))); assertEquals("",git(source,"status","--porcelain"));
            assertEquals(regularPermissions, Files.getPosixFilePermissions(sourceFile));
            assertEquals(executablePermissions, Files.getPosixFilePermissions(sourceScript));
            git(source,"fsck","--full","--strict"); assertEquals(2,Files.readAllLines(count).size(),"Exactly one reviewed and one target verifier command");
            boolean shouldPass = mode.equals("passed") || mode.equals("tampered");
            var expectedStatus = shouldPass ? AppProtocol.GitTargetVerificationStatus.PASSED
                    : mode.startsWith("failed") ? AppProtocol.GitTargetVerificationStatus.FAILED : AppProtocol.GitTargetVerificationStatus.UNKNOWN;
            assertEquals(expectedStatus,result.targetVerification().status(),result.toString()); assertEquals(shouldPass,result.deliveryComplete());
            Path operation = WorkspaceResourceGroup.operationDirectory(original.data(),plan.ownerKey(),plan.resourceOperationId(),
                    Optional.of(WorkspaceResourceDeliveryAuthority.read(Files.readAllBytes(evidence.deliveryOperationDirectory(session,run,params.operationId()).resolve("delivery-authority.json")))));
            var attempt = WorkspaceResourceAttempt.read(operation.resolve("attempt.json"));
            assertEquals(WorkspaceResourceAttempt.Action.DELIVERY_IMPORT_AND_FF,attempt.binding().action()); assertEquals(WorkspaceResourceAttempt.Phase.SETTLED,attempt.phase());
            assertTrue(attempt.enteredDomainIdentity().orElseThrow().startsWith("jvm:")); assertEquals("CONFIRMED",attempt.observedResult().orElseThrow().facts().get("phase"));
            byte[] attemptBytes = Files.readAllBytes(operation.resolve("attempt.json"));
            if(mode.equals("unknown")) {
                assertEquals(WorkspaceResourceGroup.Phase.RETAINED,WorkspaceResourceGroup.read(operation.resolve("group.json")).phase());
                for(Path path:attempt.binding().deliveryAuthority().orElseThrow().requiredWorkspaces()) assertThrows(IllegalStateException.class,()->WorkspaceRunLeases.acquireRunLease(path));
                var again = router.commit(params);
                assertEquals(AppProtocol.GitTargetVerificationStatus.UNKNOWN,again.targetVerification().status(),again.toString()); assertFalse(again.deliveryComplete());
            } else {
                assertEquals(WorkspaceResourceGroup.Phase.SETTLED_TERMINAL,WorkspaceResourceGroup.read(operation.resolve("group.json")).phase());
                for(Path path:attempt.binding().deliveryAuthority().orElseThrow().requiredWorkspaces()) try(var lease=WorkspaceRunLeases.acquireRunLease(path)){assertNotNull(lease);}
                // Subsequent changes to the reviewed index are independent of the immutable original commit receipt.
                Files.writeString(plan.executionWorkspace().resolve("A.java"),"class A { int value=9; }\n"); git(plan.targetRepositoryRoot(),"add","--all");
            }
            var recovered = router.reconcile(params);
            assertEquals(result.receipt(),recovered.receipt(),recovered.toString()); assertEquals(expectedStatus,recovered.targetVerification().status(),recovered.toString());
            assertEquals(shouldPass,recovered.deliveryComplete()); assertEquals(2,Files.readAllLines(count).size(),"Recovery must not redispatch target command");
            assertArrayEquals(attemptBytes,Files.readAllBytes(operation.resolve("attempt.json")),"Recovery must not replace or redispatch the original Git attempt");
            String publicResult = CodeJson.write(recovered);
            assertFalse(publicResult.contains(compiler.toString())); assertFalse(publicResult.contains("structuredResult")); assertTrue(accessChecks.get()>0);
            if(mode.equals("tampered") || mode.equals("failed-tampered")) {
                Path file=source.resolve("workspace/A.java");
                Files.setLastModifiedTime(file,java.nio.file.attribute.FileTime.from(Instant.now().minusSeconds(10)));
                git(source,"update-index","--refresh");
                var mtime=Files.getLastModifiedTime(file);long size=Files.size(file);
                Files.writeString(file,"class A { int value=3; }\n");Files.setLastModifiedTime(file,mtime);
                assertEquals(size,Files.size(file));assertEquals(mtime,Files.getLastModifiedTime(file));
                assertEquals(receipt.commitOid(),git(source,"rev-parse","HEAD"));assertEquals(receipt.treeOid(),git(source,"rev-parse","HEAD^{tree}"));
                var beforeQuery=fingerprint(source);
                var tampered=router.reconcile(params);
                var tamperedPreview=router.preview(new AppProtocol.GitDeliveryPreviewParams(session.value(),run.value()));
                assertEquals(beforeQuery,fingerprint(source),"Current content queries must not write target bytes or metadata");
                Files.writeString(temporary.resolve("same-size-mtime-public-result.json"),CodeJson.write(tampered));
                assertFalse(tampered.deliveryComplete(),"Changed target content reused historical PASSED as current complete: "+tampered);
                assertFalse(tamperedPreview.deliveryComplete(),tamperedPreview.toString());
                assertEquals(AppProtocol.GitTargetHandoffStatus.UNKNOWN,tamperedPreview.targetHandoff().status(),tamperedPreview.toString());
                assertEquals(expectedStatus,tamperedPreview.targetVerification().status());
                assertEquals(result.receipt(),tamperedPreview.receipt());
                assertEquals(expectedStatus,tampered.targetVerification().status(),"Historical verifier fact must remain known");
                assertEquals(AppProtocol.GitTargetHandoffStatus.UNKNOWN,tampered.targetHandoff().status());
                assertEquals(2,Files.readAllLines(count).size(),"Content observation must not replay verification");
            }
        }
    }
    private static Map<String,String> fingerprint(Path root)throws Exception {
        var result=new TreeMap<String,String>();
        try(var paths=Files.walk(root)) {
            for(Path path:paths.toList()) {
                String contents=Files.isSymbolicLink(path)?"link:"+Files.readSymbolicLink(path):Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)?CodeDigests.sha256(Files.readAllBytes(path)):"directory";
                result.put(root.relativize(path).toString(),contents+":"+Files.getPosixFilePermissions(path,LinkOption.NOFOLLOW_LINKS));
            }
        }
        return result;
    }
    private static Path jdk(){return Path.of(System.getProperty("cfa.worker.jdk"));}
    private static Path userHome(){return Path.of(System.getProperty("user.home"));}
    private static List<Path> classpath(){return Arrays.stream(System.getProperty("cfa.worker.classpath").split(java.io.File.pathSeparator)).map(Path::of).toList();}
    private static String git(Path directory,String...arguments)throws Exception{
        var command=new ArrayList<String>(List.of("/usr/bin/git","-C",directory.toString()));command.addAll(List.of(arguments));
        var builder=new ProcessBuilder(command).redirectErrorStream(true);GitProcessBoundary.isolate(builder);
        var result=FixtureProcesses.run(builder,Duration.ofSeconds(15),1<<20);
        assertEquals(0,result.exitCode(),result.output());return result.output().strip();
    }
}
