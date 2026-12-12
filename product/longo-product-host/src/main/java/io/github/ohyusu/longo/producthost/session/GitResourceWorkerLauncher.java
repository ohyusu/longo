package io.github.ohyusu.longo.producthost.session;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Fixed child-JVM launcher; stdout/exit are observations, only the original attempt can prove settlement. */
final class GitResourceWorkerLauncher implements WorkspaceResourceExecution.FixedWorker, WorkspaceResourceAdmission.SourceInspection {
    private static final int OUTPUT_LIMIT=1024*1024;
    private final Path jdkHome;
    private final List<Path> classpath;
    private final Path userHome;
    private final WorkspaceResourcePlan plan;
    private final WorkspaceResourcePlan.MaterializationBudget limits;
    private final WorkspaceResourceExecution.RuntimeBinding runtime;

    GitResourceWorkerLauncher(Path exactJdkHome,List<Path> exactClasspath,Path exactUserHome,Path dataDirectory,WorkspaceResourcePlan originalPlan)throws IOException{
        jdkHome=exactJdkHome.toRealPath();userHome=exactUserHome.toRealPath();plan=Objects.requireNonNull(originalPlan);limits=plan.materializationBudget();
        classpath=exactClasspath.stream().map(path->{try{return path.toRealPath();}catch(IOException failure){throw new IllegalArgumentException("Worker artifact unavailable",failure);}}).toList();
        if(classpath.isEmpty()||classpath.size()>128)throw new IllegalArgumentException("Worker classpath bound");
        if(plan.materializationBudget().maxWorkerHeapBytes()<(16L<<20))throw new IllegalArgumentException("Fixed worker requires at least 16 MiB heap");
        runtime=new WorkspaceResourceExecution.RuntimeBinding(GitResourceWorkerMain.workerBuildDigest(jdkHome,classpath),
                GitResourceObjects.policyDigest(plan.checkoutPolicySnapshot()),GitResourceWorkerMain.platformBinding(dataDirectory));
    }
    private GitResourceWorkerLauncher(Path exactJdkHome,List<Path> exactClasspath,Path exactUserHome,
            WorkspaceResourcePlan.MaterializationBudget inspectionLimits)throws IOException{
        jdkHome=exactJdkHome.toRealPath();userHome=exactUserHome.toRealPath();plan=null;limits=Objects.requireNonNull(inspectionLimits);
        classpath=exactClasspath.stream().map(path->{try{return path.toRealPath();}catch(IOException failure){throw new IllegalArgumentException("Worker artifact unavailable",failure);}}).toList();
        if(classpath.isEmpty()||classpath.size()>128||limits.maxWorkerHeapBytes()<(16L<<20))throw new IllegalArgumentException("Worker inspection bounds");
        runtime=new WorkspaceResourceExecution.RuntimeBinding(GitResourceWorkerMain.workerBuildDigest(jdkHome,classpath),"0".repeat(64),"read-only-inspection");
    }
    static GitResourceSourceInspector.Snapshot inspectSource(Path jdkHome,List<Path> classpath,Path userHome,
            Path sourceRoot,Path workspace,WorkspaceResourcePlan.MaterializationBudget limits)throws IOException{
        var reader=new GitResourceWorkerLauncher(jdkHome,classpath,userHome,limits);
        return snapshot(reader.invoke(List.of("READ_ONLY_INSPECT",sourceRoot.toString(),workspace.toString()),true));
    }
    static GitResourceSourceInspector.Snapshot inspectDestination(Path jdkHome, List<Path> classpath, Path userHome,
            Path sourceRoot, Path workspace, WorkspaceResourcePlan.MaterializationBudget limits) throws IOException {
        var reader = new GitResourceWorkerLauncher(jdkHome, classpath, userHome, limits);
        return snapshot(reader.invoke(List.of("READ_ONLY_INSPECT", "DESTINATION", sourceRoot.toString(), workspace.toString()), true));
    }
    GitResourceObjects.ClosureReceipt inspectClosure(Path repositoryRoot, Path executionWorkspace, String commitOid) {
        WorkspaceResourcePlan.absolute(repositoryRoot); WorkspaceResourcePlan.absolute(executionWorkspace);
        if (!commitOid.matches("[0-9a-f]{40}") || !executionWorkspace.startsWith(repositoryRoot))
            throw new IllegalArgumentException("Invalid original reviewed closure");
        var n = WorkspaceResourceDocuments.read(invoke(List.of("READ_ONLY_INSPECT", "CLOSURE",
                repositoryRoot.toString(), executionWorkspace.toString(), commitOid), true), OUTPUT_LIMIT);
        String base = WorkspaceResourceDocuments.string(n, "baseCommit");
        String tree = WorkspaceResourceDocuments.string(n, "baseTree");
        String digest = WorkspaceResourceDocuments.string(n, "closureDigest");
        long count = WorkspaceResourceDocuments.number(n, "objectCount");
        long inflated = WorkspaceResourceDocuments.number(n, "totalInflatedBytes");
        long actual = WorkspaceResourceDocuments.number(n, "actualBytes");
        if (!WorkspaceResourceDocuments.string(n, "phase").equals("CLOSURE_VERIFIED") || !base.equals(commitOid)
                || !tree.matches("[0-9a-f]{40}") || count < 1 || inflated < 0 || actual != 0)
            throw new IllegalStateException("session.reviewed-closure-unverified");
        WorkspaceResourcePlan.digest(digest);
        return new GitResourceObjects.ClosureReceipt(base, tree, count, inflated, digest, actual);
    }
    @Override public WorkspaceResourceExecution.RuntimeBinding binding(){return runtime;}
    @Override public void execute(Path attempt,UUID expected){invoke(List.of("EXECUTE",attempt.toString(),expected.toString()),false);}
    @Override public void revokeAndSettle(Path attempt,UUID expected){invoke(List.of("REVOKE_AND_SETTLE",attempt.toString(),expected.toString()),false);}
    @Override public void verifyReady(Path attempt,UUID expected,WorkspaceResourcePlan originalPlan,WorkspaceResourceAttempt.ObservedResult observed){
        if(!originalPlan.equals(plan))throw new IllegalArgumentException("Original resource plan changed");
        byte[] bytes=invoke(List.of("READ_ONLY_INSPECT","READY",attempt.toString(),expected.toString()),true);
        var result=WorkspaceResourceDocuments.read(bytes,OUTPUT_LIMIT);
        if(!WorkspaceResourceDocuments.string(result,"outcome").equals("VERIFIED"))throw new IllegalStateException("session.resource-ready-unverified");
    }
    @Override public void requireUnchanged(WorkspaceResourcePlan originalPlan){
        if(!originalPlan.equals(plan))throw new IllegalArgumentException("Original source plan changed");
        var current=inspectFixed();
        if(!current.repositoryRoot().equals(plan.sourceRepositoryRoot())||!current.gitCommonDirectory().equals(plan.sourceGitCommonDirectory())
                ||!current.workspaceRelative().equals(plan.sourceWorkspaceRelative())||!current.baseCommit().equals(plan.sourceBaseCommit())
                ||!current.checkoutPolicy().equals(plan.checkoutPolicySnapshot())||!current.capabilityDigest().equals(plan.sourceCapabilityDigest()))
            throw new IllegalStateException("session.source-capability-changed");
    }
    GitResourceSourceInspector.Snapshot inspectFixed(){
        return snapshot(invoke(List.of("READ_ONLY_INSPECT","FIXED",plan.sourceRepositoryRoot().toString(),
                plan.sourceRepositoryRoot().resolve(plan.sourceWorkspaceRelative()).normalize().toString(),plan.sourceBaseCommit()),true));
    }
    static GitResourceSourceInspector.Snapshot snapshot(byte[] bytes){
        var n=WorkspaceResourceDocuments.read(bytes,OUTPUT_LIMIT);var p=WorkspaceResourceDocuments.object(n,"checkoutPolicy");
        String branch=WorkspaceResourceDocuments.string(n,"baseBranch");
        return new GitResourceSourceInspector.Snapshot(Path.of(WorkspaceResourceDocuments.string(n,"repositoryRoot")),
                Path.of(WorkspaceResourceDocuments.string(n,"gitCommonDirectory")),WorkspaceResourceDocuments.string(n,"workspaceRelative"),
                branch.isEmpty()?Optional.empty():Optional.of(branch),WorkspaceResourceDocuments.string(n,"baseCommit"),WorkspaceResourceDocuments.string(n,"baseTree"),
                WorkspaceResourceDocuments.bool(n,"dirty"),WorkspaceResourceDocuments.string(n,"capabilityDigest"),
                new WorkspaceResourcePlan.CheckoutPolicy(WorkspaceResourceDocuments.bool(p,"fileMode"),WorkspaceResourceDocuments.bool(p,"symlinks"),
                        WorkspaceResourcePlan.AutoCrlf.valueOf(WorkspaceResourceDocuments.string(p,"autoCrlf")),WorkspaceResourcePlan.Eol.valueOf(WorkspaceResourceDocuments.string(p,"eol"))));
    }
    private byte[] invoke(List<String> fixedArguments,boolean requireZeroExit){
        Process process=null;
        try{
            if(!runtime.workerBuildDigest().equals(GitResourceWorkerMain.workerBuildDigest(jdkHome,classpath)))throw new IllegalStateException("session.worker-artifacts-changed");
            long heap=limits.maxWorkerHeapBytes()/1024*1024;
            var command=new ArrayList<String>(List.of(jdkHome.resolve("bin/java").toString(),"-Xmx"+heap,"-XX:+DisableAttachMechanism",
                    "-Duser.home="+userHome,"-cp",String.join(java.io.File.pathSeparator,classpath.stream().map(Path::toString).toList()),GitResourceWorkerMain.class.getName()));
            command.addAll(fixedArguments);
            var builder=new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
            builder.environment().clear();builder.environment().put("LANG","C");builder.environment().put("LC_ALL","C");
            process=builder.start();process.getOutputStream().close();
            long started=System.nanoTime();long deadline=Math.min(limits.attemptDeadlineMillis()+15000,300000);
            var output=new ByteArrayOutputStream();var input=process.getInputStream();byte[] buffer=new byte[8192];
            while(true){
                int available=input.available();
                if(available>0){int count=input.read(buffer,0,Math.min(buffer.length,available));if(count>0){if(output.size()+count>OUTPUT_LIMIT)throw new IOException("Worker output exceeds bound");output.write(buffer,0,count);}}
                if(process.waitFor(25,TimeUnit.MILLISECONDS))break;
                if((System.nanoTime()-started)/1000000>deadline)throw new IOException("Fixed worker deadline exceeded; settlement remains unconfirmed");
            }
            byte[] tail=input.readNBytes(OUTPUT_LIMIT-output.size()+1);output.writeBytes(tail);
            if(output.size()>OUTPUT_LIMIT)throw new IOException("Worker output exceeds bound");
            if(requireZeroExit&&process.exitValue()!=0)throw new IOException("Fixed read-only worker failed: "+new String(output.toByteArray(),StandardCharsets.UTF_8));
            return output.toByteArray();
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("session.worker-interrupted",interrupted);}
        catch(IOException failure){throw new IllegalStateException("session.worker-outcome-unconfirmed",failure);}
        finally{if(process!=null&&process.isAlive())process.destroyForcibly();}
    }
}
