package io.github.ohyusu.longo.producthost.delivery;

import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidence;
import io.github.ohyusu.longo.code.evidence.*;
import io.github.ohyusu.longo.code.execution.*;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.evidence.ProductRunEvidenceStore;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Actual source command, independent Git repositories, target FF and exact original verifier replay. */
class ProductTargetVerifierTest {
    @TempDir Path temporary;
    @Test void successfulTargetVerificationAndOriginalOperationRecovery()throws Exception{scenario(temporary,"passed");}
    @Test void targetFailureRetainsItsOriginalAttemptAndGitCommit()throws Exception{scenario(temporary,"failed");}
    @Test void changedTargetPolicyIsRejectedBeforeFastForward()throws Exception{scenario(temporary,"policy");}
    @Test void targetWorkspaceDriftHasRealRetainedFailureEvidence()throws Exception{scenario(temporary,"drift");}
    @Test void missingAndRedirectedReviewedRootsStopBeforeOpeningTarget() throws Exception { scenario(temporary,"reviewed-root"); }
    public static void main(String[] args)throws Exception {
        Path root=Path.of(args[0]);Files.createDirectories(root);
        for(String mode:List.of("passed","failed","policy","drift"))scenario(Files.createDirectory(root.resolve(mode)),mode);
        System.out.println("PASS 4 target verifier scenarios: actual FF, PASSED/FAILED, duplicate prevention, original RUNNING recovery, evidence/spec tamper rejection, policy preflight, drift evidence");
    }
    private static void scenario(Path root,String mode)throws Exception{
        root=root.toRealPath();
        Path source=Files.createDirectory(root.resolve("source"));git(source,"init","-b","main");git(source,"config","user.name","Longo Test");git(source,"config","user.email","test@example.invalid");
        Files.writeString(source.resolve("A.java"),"class A { int value=1; }\n");git(source,"add","A.java");git(source,"commit","-m","base");
        String parent=git(source,"rev-parse","HEAD");Path target=root.resolve("target");git(root,"clone","--no-hardlinks",source.toString(),target.toString());
        Files.writeString(source.resolve("A.java"),"class A { int value=2; }\n");
        Path output=Files.createDirectory(root.resolve("classes"));Path bin=Files.createDirectory(root.resolve("bin"));Path count=root.resolve("count");Path fail=root.resolve("fail");
        Path compiler=bin.resolve("javac");String actual=Path.of(System.getProperty("java.home"),"bin","javac").toString();
        Files.writeString(compiler,"#!/bin/sh\nprintf 'entry\\n' >> '"+count+"'\nif test -f '"+fail+"'; then exit 1; fi\nexec '"+actual+"' \"$@\"\n");compiler.toFile().setExecutable(true,true);
        TrustedVerifierSpec spec;String expected;
        try(CodeWorkspace workspace=CodeWorkspace.builder(source).artifactDirectory(root.resolve("source-artifacts")).maximumCommandDuration(Duration.ofSeconds(20)).build()){
            var tool=CommandTool.create(workspace);
            var result=tool.handler().execute(new ToolInvocation(RunId.of("run"),TurnId.of("turn"),ToolCallId.of("compile"),"run_command",
                    ToolInput.json(CodeJson.write(Map.of("argv",List.of(compiler.toString(),"-d",output.toString(),"A.java"),"timeoutSeconds",10))),Map.of()),
                    new ToolExecutionContext(Instant.now().plusSeconds(25),()->false)).toCompletableFuture().get();
            check(result.outcome()==ToolResult.Outcome.SUCCEEDED,"source verifier failed");
            String digest=CodeJson.object(result.structuredJson().orElseThrow()).get("commandDigest").stringValue();
            spec=workspace.evidence().trustedVerifierSpec(digest).orElseThrow();expected=workspace.productSnapshot().currentTree().digest();
        }
        check(TrustedVerifierSpec.read(spec.canonicalBytes()).equals(spec),"spec canonical roundtrip");
        SessionId session=SessionId.of("session");RunId run=RunId.of("run");ProductRunEvidenceStore store=new ProductRunEvidenceStore(root.resolve("state"),source);
        store.writeTrustedVerifierSpec(session,run,spec);
        var verification=Map.<String,Object>of("admitted",true,"commandDigest",spec.originalCommandDigest(),"workspaceDigest",expected,
                "kind","JAVA_COMPILE","relation","CURRENT","scopeComplete",true,"evidenceComplete",true);
        var changed=new CodeWorkspaceDiffEntry("A.java",CodeDigests.sha256("class A { int value=1; }\n"),CodeDigests.sha256("class A { int value=2; }\n"),
                -1,-1,"","",0,false,CodeWorkspaceDiffEntry.DIFF_UNAVAILABLE,"test review");
        store.write(new CodeSessionRunEvidence(session,1,run,Instant.now(),CodeSessionRunEvidence.TerminalType.COMPLETED,
                Map.of("status","COMPLETED","runtimeTermination","COMPLETED","verification",verification,"artifacts",List.of(),"changeCount",1,"changeEvidenceTruncated",false),List.of(changed)));
        git(source,"add","A.java");git(source,"commit","-m","reviewed");String commit=git(source,"rev-parse","HEAD");String tree=git(source,"rev-parse","HEAD^{tree}");
        String operation=UUID.randomUUID().toString();var params=new AppProtocol.GitDeliveryCommitParams(operation,session.value(),run.value(),parent,tree,"a".repeat(64),"reviewed");
        var receipt=new AppProtocol.GitCommitReceipt(operation,session.value(),run.value(),commit,parent,tree,"main","reviewed",Instant.now().toString());
        var opens=new java.util.concurrent.atomic.AtomicInteger();var cleanups=new java.util.concurrent.atomic.AtomicInteger();
        ProductTargetVerifier verifier=new ProductTargetVerifier(store,new ProductTargetVerifier.TargetWorkspaceFactory(){
            public CodeWorkspace open(Path workspace,Path artifacts,TrustedVerifierSpec trusted)throws java.io.IOException{
                opens.incrementAndGet();return CodeWorkspace.builder(workspace).artifactDirectory(artifacts).maximumCommandDuration(Duration.ofSeconds(20)).build();}
            public void cleanupOriginal(Path workspace,Path artifacts,TrustedVerifierSpec trusted){cleanups.incrementAndGet();}
        });
        if(mode.equals("policy")){
            ProductTargetVerifier narrowed=new ProductTargetVerifier(store,(workspace,artifacts,trusted)->CodeWorkspace.builder(workspace).artifactDirectory(artifacts).maximumCommandDuration(Duration.ofSeconds(1)).build());
            try(var prepared=narrowed.prepare(params,source,target)){rejects(prepared::prepareMechanism,"narrowed timeout admitted");}
            check(git(target,"rev-parse","HEAD").equals(parent),"policy refusal changed target");
            try(CodeWorkspace workspace=CodeWorkspace.builder(target).artifactDirectory(root.resolve("policy-artifacts")).build()){
                var shell=shellSpec(spec);
                rejects(()->CommandTool.requireCompatibleRunner(workspace,shell),"disabled shell admitted");
            }
            return;
        }
        try(var prepared=verifier.prepare(params,source,target)){
            check(opens.get()==0,"prepare opened a workspace before W");
            if (mode.equals("reviewed-root")) {
                check(prepared.reviewedWorkspaceMatches(), "Canonical reviewed input must match");
                Path moved = Files.move(source, root.resolve("relocated-review"));
                check(!prepared.reviewedWorkspaceMatches(), "Missing reviewed root was accepted");
                Files.createSymbolicLink(source, moved);
                check(!prepared.reviewedWorkspaceMatches(), "An alias to identical reviewed bytes was accepted");
                Files.delete(source);
                Files.move(moved, source);
                check(prepared.reviewedWorkspaceMatches(), "Restored canonical input must match");
                check(opens.get() == 0 && git(target,"rev-parse","HEAD").equals(parent), "Input verification touched the target");
                return;
            }
            rejects(()->prepared.executeOnce(receipt),"verification admitted without preflight");
            prepared.prepareMechanism();prepared.prepareMechanism();check(opens.get()==1,"mechanism opened twice");
            var foreign=new AppProtocol.GitCommitReceipt(operation,"foreign",run.value(),commit,parent,tree,"main","reviewed",Instant.now().toString());
            rejects(()->prepared.executeOnce(foreign),"foreign owner receipt accepted");
            git(target,"fetch",source.toString(),commit);git(target,"merge","--ff-only",commit);
            check(git(target,"rev-parse","HEAD").equals(commit),"actual target FF missing");
            Files.delete(count);
            if(mode.equals("failed"))Files.writeString(fail,"fail\n");
            if(mode.equals("drift"))Files.writeString(target.resolve("A.java"),"class A { int value=3; }\n");
            var result=prepared.executeOnce(receipt);
            check(result.status()==(mode.equals("passed")?AppProtocol.GitTargetVerificationStatus.PASSED:AppProtocol.GitTargetVerificationStatus.FAILED),"wrong target status: "+result);
            Path state=store.deliveryOperationDirectory(session,run,operation);byte[] evidence=Files.readAllBytes(state.resolve("verification-evidence.json"));
            check(CodeDigests.sha256(evidence).equals(result.evidenceRef()),"evidence does not resolve to bytes");
            check(verifier.reconcile(receipt,target).equals(result),"reconcile changed original result");
            check(prepared.executeOnce(receipt).equals(result),"duplicate execute changed original result");
            check((Files.exists(count)?Files.readAllLines(count).size():0)==(mode.equals("drift")?0:1),"verifier dispatched twice");
            check(git(target,"rev-parse","HEAD").equals(commit),"failed verification lost actual Git FF");
            byte[] original=Files.readAllBytes(state.resolve("verification-result.json"));
            var node=CodeJson.object(new String(original,StandardCharsets.UTF_8));
            ((tools.jackson.databind.node.ObjectNode)node).put("verifierSpecRef","b".repeat(64));
            replace(state.resolve("verification-result.json"),CodeJson.write(node).getBytes(StandardCharsets.UTF_8));
            rejects(()->verifier.reconcile(receipt,target),"same-tree wrong spec accepted");
            replace(state.resolve("verification-result.json"),original);
            replace(state.resolve("verification-evidence.json"),"tampered".getBytes(StandardCharsets.UTF_8));
            rejects(()->verifier.reconcile(receipt,target),"tampered evidence accepted");
            replace(state.resolve("verification-evidence.json"),evidence);
            var evidenceNode=(tools.jackson.databind.node.ObjectNode)CodeJson.object(new String(evidence,StandardCharsets.UTF_8));
            var resultNode=(tools.jackson.databind.node.ObjectNode)CodeJson.object(new String(original,StandardCharsets.UTF_8));
            for(String defect:List.of("foreign-binding","wrong-outcome","wrong-workspace","coerced-acceptance")){
                if(defect.equals("coerced-acceptance")&&!mode.equals("passed"))continue;
                var damaged=evidenceNode.deepCopy();
                switch(defect){
                    case "foreign-binding" -> ((tools.jackson.databind.node.ObjectNode)damaged.get("binding")).put("operationId","foreign");
                    case "wrong-outcome" -> damaged.put("outcome","UNKNOWN");
                    case "wrong-workspace" -> damaged.put("workspaceDigest","c".repeat(64));
                    case "coerced-acceptance" -> {
                        var structured=(tools.jackson.databind.node.ObjectNode)CodeJson.object(damaged.get("structuredResult").stringValue());
                        ((tools.jackson.databind.node.ObjectNode)structured.get("verification")).put("accepted","true");
                        damaged.put("structuredResult",CodeJson.write(structured));
                    }
                    default -> throw new AssertionError(defect);
                }
                byte[] altered=CodeJson.write(damaged).getBytes(StandardCharsets.UTF_8);
                var forged=resultNode.deepCopy();forged.put("evidenceRef",CodeDigests.sha256(altered));
                replace(state.resolve("verification-evidence.json"),altered);
                replace(state.resolve("verification-result.json"),CodeJson.write(forged).getBytes(StandardCharsets.UTF_8));
                rejects(()->verifier.reconcile(receipt,target),"digest-valid invalid evidence accepted: "+defect);
            }
            replace(state.resolve("verification-evidence.json"),evidence);
            replace(state.resolve("verification-result.json"),original);
            for(String malformed:List.of(new String(original,StandardCharsets.UTF_8)+" {}",
                    new String(original,StandardCharsets.UTF_8).replace(",\"explanation\":\"\"", ""))){
                if(malformed.equals(new String(original,StandardCharsets.UTF_8)))continue;
                replace(state.resolve("verification-result.json"),malformed.getBytes(StandardCharsets.UTF_8));
                rejects(()->verifier.reconcile(receipt,target),"malformed original result accepted");
            }
            replace(state.resolve("verification-result.json"),original);
            Path movedTarget=target.resolveSibling("target-moved");Files.move(target,movedTarget);
            check(verifier.reconcile(receipt,target).equals(result),"target absence erased historical verification");
            Files.move(movedTarget,target);
            var running=new AppProtocol.GitTargetVerification(AppProtocol.GitTargetVerificationStatus.RUNNING,result.attemptId(),result.verifierSpecRef(),result.originalCommandDigest(),tree,expected,"","","","");
            replace(state.resolve("verification-result.json"),CodeJson.write(running).getBytes(StandardCharsets.UTF_8));
            check(verifier.reconcile(receipt,target).status()==AppProtocol.GitTargetVerificationStatus.UNKNOWN,"RUNNING recovery claimed known completion");
            try(var recovered=verifier.prepare(params,source,target)){
                recovered.prepareMechanism();
                check(recovered.executeOnce(receipt).status()==AppProtocol.GitTargetVerificationStatus.UNKNOWN,"RUNNING execute changed original state");
            }
            verifier.cleanupOriginal(receipt,target);
            check(opens.get()==1,"RUNNING recovery reopened a mechanism");check(cleanups.get()==2,"original recovery did not clean only original domains");
            check((Files.exists(count)?Files.readAllLines(count).size():0)==(mode.equals("drift")?0:1),"reconcile redispatched original command");
        }
    }
    private static TrustedVerifierSpec shellSpec(TrustedVerifierSpec spec) throws java.io.IOException {
        return CommandTool.prepare(io.github.ohyusu.longo.code.workspace.WorkspacePaths.open(Path.of(spec.originalWorkspace())),
                ToolInput.json("{\"shell\":\"true\",\"timeoutSeconds\":1}"),
                new CommandTool.PreparationPolicy(true, "none", Duration.ofSeconds(1),
                        spec.environment(), spec.runnerFingerprint(), spec.runnerConfiguration()));
    }
    private static void replace(Path path,byte[] bytes)throws Exception{OwnerPrivateStateFiles.atomicReplace(path,"Test original state",out->out.write(bytes));}
    private static void rejects(Runnable work,String message){try{work.run();}catch(RuntimeException expected){return;}throw new AssertionError(message);}
    private static void check(boolean condition,String message){if(!condition)throw new AssertionError(message);}
    private static String git(Path cwd,String...args)throws Exception{var command=new ArrayList<String>(List.of("git","-C",cwd.toString()));command.addAll(List.of(args));var builder=new ProcessBuilder(command).redirectErrorStream(true);GitProcessBoundary.isolate(builder);var process=builder.start();String text=new String(process.getInputStream().readAllBytes(),StandardCharsets.UTF_8);if(process.waitFor()!=0)throw new AssertionError(text);return text.strip();}
}
