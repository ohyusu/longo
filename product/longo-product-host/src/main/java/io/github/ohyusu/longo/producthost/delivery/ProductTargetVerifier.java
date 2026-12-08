package io.github.ohyusu.longo.producthost.delivery;

import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.execution.CommandTool;
import io.github.ohyusu.longo.code.execution.FaultInjector;
import io.github.ohyusu.longo.code.execution.TrustedVerifierSpec;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.code.workspace.WorkspaceEvidence;
import io.github.ohyusu.longo.code.workspace.WorkspacePaths;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.evidence.ProductRunEvidenceStore;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import io.github.ohyusu.longo.producthost.statefile.RetainedStateJson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;

/** Original target verification attempt; recovery observes its durable state and never dispatches again. */
public final class ProductTargetVerifier {
    @FunctionalInterface public interface TargetWorkspaceFactory {
        CodeWorkspace open(Path targetWorkspace, Path originalAttemptArtifacts, TrustedVerifierSpec trustedSpec) throws IOException;
        default void validate(Path targetWorkspace,Path originalAttemptArtifacts,TrustedVerifierSpec trustedSpec)throws IOException{}
        /** Settles only already registered original domains; never opens a Workspace or starts a probe. */
        default void cleanupOriginal(Path targetWorkspace,Path originalAttemptArtifacts,TrustedVerifierSpec trustedSpec)throws IOException{}
    }
    private static final JsonMapper JSON=RetainedStateJson.mapper();
    private static final int MAX_RECORD_BYTES=32*1024;
    private static final int MAX_EVIDENCE_BYTES=4*1024*1024;
    private final ProductRunEvidenceStore store;
    private final TargetWorkspaceFactory factory;
    private final ProductDeliveryEvidenceSource evidenceSource;
    public ProductTargetVerifier(ProductRunEvidenceStore store,TargetWorkspaceFactory factory){this(store,factory,ProductDeliveryEvidenceSource.local(store));}
    public ProductTargetVerifier(ProductRunEvidenceStore store,TargetWorkspaceFactory factory,ProductDeliveryEvidenceSource evidenceSource){
        this.store=Objects.requireNonNull(store);this.factory=Objects.requireNonNull(factory);this.evidenceSource=Objects.requireNonNull(evidenceSource);
    }

    /** All trusted specification and execution-policy checks happen before destination mutation. */
    public Prepared prepare(AppProtocol.GitDeliveryCommitParams params, Path reviewedWorkspace, Path targetWorkspace) {
        SessionId session=SessionId.of(params.sessionId());RunId run=RunId.of(params.runId());
        var evidence=evidenceSource.exact(session,run).orElseThrow(()->new IllegalStateException("git.target-verifier-evidence-missing"));
        if(evidence.unavailableReason().isPresent())
            throw new IllegalStateException("git.target-verifier-evidence-invalid");
        TrustedVerifierSpec spec=store.trustedVerifierSpec(session,run).orElseThrow(()->new IllegalStateException("git.target-verifier-spec-missing"));
        String expected=evidence.workspaceDigest();
        if(!spec.originalCommandDigest().equals(evidence.commandDigest())||!spec.originalWorkspace().equals(reviewedWorkspace.toString())
                ||!expected.matches("[a-f0-9]{64}"))
            throw new IllegalStateException("git.target-verifier-spec-mismatch");
        Path directory=store.deliveryOperationDirectory(session,run,params.operationId());
        try {
            Path intent=directory.resolve("verification-intent.json");
            var proposed=new Binding(params.operationId(),params.sessionId(),params.runId(),params.expectedTreeOid(),
                    expected,spec.digest(),spec.originalCommandDigest(),targetWorkspace.toRealPath().toString(),UUID.randomUUID().toString());
            Binding binding=OwnerPrivateStateFiles.withLock(directory.resolve("verification.lock"),"Original target verifier",()->{
                if(Files.exists(intent,LinkOption.NOFOLLOW_LINKS)){
                    OwnerPrivateStateFiles.requirePrivateRegularFile(intent,"Original verifier intent");
                    Binding original=readBinding(intent);
                    if(!new Binding(original.operationId,original.sessionId,original.runId,original.treeOid,original.expectedWorkspaceDigest,
                            original.verifierSpecRef,original.originalCommandDigest,original.targetWorkspace,proposed.attemptId).equals(proposed))
                        throw new IllegalStateException("git.target-verifier-intent-conflict");
                    return original;
                }
                byte[] bytes=JSON.writeValueAsBytes(proposed);
                OwnerPrivateStateFiles.atomicCreate(intent,"Original verifier intent",out->out.write(bytes));
                return proposed;
            });
            factory.validate(targetWorkspace,directory.resolve("artifacts"),spec);
            return new Prepared(directory,binding,spec,factory);
        } catch(IOException failure){throw new IllegalStateException("git.target-verifier-unavailable",failure);}
    }

    public AppProtocol.GitTargetVerification reconcile(AppProtocol.GitCommitReceipt receipt, Path targetWorkspace) {
        Path directory=store.deliveryOperationDirectory(SessionId.of(receipt.sessionId()),RunId.of(receipt.runId()),receipt.operationId());
        try {
            Path state=directory.resolve("verification-result.json");
            if(!Files.exists(state,LinkOption.NOFOLLOW_LINKS))return AppProtocol.GitTargetVerification.notStarted();
            OwnerPrivateStateFiles.requirePrivateRegularFile(state,"Original verifier result");
            if(Files.size(state)>32768)throw new IOException("Verifier state exceeds bound");
            Binding binding=readBinding(directory.resolve("verification-intent.json"));
            if(!binding.operationId.equals(receipt.operationId())||!binding.sessionId.equals(receipt.sessionId())
                    ||!binding.runId.equals(receipt.runId())||!binding.treeOid.equals(receipt.treeOid())
                    ||!targetWorkspace.isAbsolute()||!targetWorkspace.normalize().equals(targetWorkspace)
                    ||!binding.targetWorkspace.equals(targetWorkspace.toString()))throw new IOException("Original verifier binding differs");
            var spec=store.trustedVerifierSpec(SessionId.of(receipt.sessionId()),RunId.of(receipt.runId()))
                    .orElseThrow(()->new IOException("Original trusted verifier missing"));
            var evidence=evidenceSource.exact(SessionId.of(receipt.sessionId()),RunId.of(receipt.runId())).orElseThrow();
            if(!spec.digest().equals(binding.verifierSpecRef)||!spec.originalCommandDigest().equals(binding.originalCommandDigest)
                    ||evidence.unavailableReason().isPresent()||!binding.expectedWorkspaceDigest.equals(evidence.workspaceDigest()))
                throw new IOException("Original trusted verifier differs");
            var value=readResult(directory,binding);
            return value.status()==AppProtocol.GitTargetVerificationStatus.RUNNING ? unknown(value,"git.target-verification-outcome-unknown",
                    "The original target verification has no confirmed terminal result") : value;
        }catch(IOException|RuntimeException invalid){throw new IllegalStateException("git.target-verifier-state-unavailable",invalid);}
    }

    /** Requires the original complete delivery W. Cleanup never changes an UNKNOWN result into success. */
    public void cleanupOriginal(AppProtocol.GitCommitReceipt receipt,Path targetWorkspace) {
        var result=reconcile(receipt,targetWorkspace);
        if(result.status()!=AppProtocol.GitTargetVerificationStatus.UNKNOWN)return;
        Path directory=store.deliveryOperationDirectory(SessionId.of(receipt.sessionId()),RunId.of(receipt.runId()),receipt.operationId());
        try {
            Binding binding=readBinding(directory.resolve("verification-intent.json"));
            var spec=store.trustedVerifierSpec(SessionId.of(receipt.sessionId()),RunId.of(receipt.runId())).orElseThrow();
            factory.cleanupOriginal(Path.of(binding.targetWorkspace),directory.resolve("artifacts"),spec);
        }catch(IOException failure){throw new IllegalStateException("git.original-target-cleanup-unconfirmed",failure);}
    }

    private record Binding(String operationId,String sessionId,String runId,String treeOid,String expectedWorkspaceDigest,
            String verifierSpecRef,String originalCommandDigest,String targetWorkspace,String attemptId) {}

    public static final class Prepared implements AutoCloseable {
        private final Path directory;private final Binding binding;private final TrustedVerifierSpec spec;private final TargetWorkspaceFactory factory;
        private CodeWorkspace workspace;private boolean closed;
        private Prepared(Path directory,Binding binding,TrustedVerifierSpec spec,TargetWorkspaceFactory factory){this.directory=directory;this.binding=binding;this.spec=spec;this.factory=factory;}
        /** The original verifier binding supplies both inputs. The caller holds both workspaces for first dispatch. */
        public boolean reviewedWorkspaceMatches() {
            if (closed) throw new IllegalStateException("Original target verifier is closed");
            try {
                Path original = Path.of(spec.originalWorkspace());
                var reviewed = WorkspacePaths.open(original);
                if (!original.equals(reviewed.root())) return false;
                var current = WorkspaceEvidence.captureTree(reviewed, null, FaultInjector.NONE);
                return current.complete() && binding.expectedWorkspaceDigest.equals(current.digest());
            } catch (IOException | IllegalArgumentException failure) {
                return false;
            }
        }
        /** Called under the original retained full W before Git can mutate the destination. */
        public void prepareMechanism() {
            if(closed)throw new IllegalStateException("Original target verifier is closed");
            try {
                OwnerPrivateStateFiles.withLock(directory.resolve("verification.lock"),"Original target verifier",()->{
                    if(Files.exists(directory.resolve("verification-result.json"),LinkOption.NOFOLLOW_LINKS)) {
                        var original=readResult(directory,binding);
                        if(original.status()==AppProtocol.GitTargetVerificationStatus.RUNNING||original.status()==AppProtocol.GitTargetVerificationStatus.UNKNOWN)
                            factory.cleanupOriginal(Path.of(binding.targetWorkspace),directory.resolve("artifacts"),spec);
                        return null;
                    }
                    if(workspace!=null)return null;
                    try {
                        workspace=factory.open(Path.of(binding.targetWorkspace),directory.resolve("artifacts"),spec);
                        CommandTool.requireCompatibleRunner(workspace,spec);
                    }catch(IOException|RuntimeException failure){
                        if(workspace!=null){workspace.close();workspace=null;}
                        try{factory.cleanupOriginal(Path.of(binding.targetWorkspace),directory.resolve("artifacts"),spec);}
                        catch(IOException|RuntimeException cleanup){failure.addSuppressed(cleanup);}
                        throw failure;
                    }
                    return null;
                });
            }catch(IOException failure){throw new IllegalStateException("git.target-verifier-mechanism-unavailable",failure);}
        }
        public AppProtocol.GitTargetVerification executeOnce(AppProtocol.GitCommitReceipt receipt) {
            if(!receipt.operationId().equals(binding.operationId)||!receipt.treeOid().equals(binding.treeOid)
                    ||!receipt.sessionId().equals(binding.sessionId)||!receipt.runId().equals(binding.runId))throw new IllegalStateException("Original verifier receipt changed");
            try {
                return OwnerPrivateStateFiles.withLock(directory.resolve("verification.lock"),"Original target verifier",()->{
                    Path resultPath=directory.resolve("verification-result.json");
                    if(Files.exists(resultPath,LinkOption.NOFOLLOW_LINKS)){
                        OwnerPrivateStateFiles.requirePrivateRegularFile(resultPath,"Original verifier result");
                        var original=readResult(directory,binding);
                        return original.status()==AppProtocol.GitTargetVerificationStatus.RUNNING
                                ? unknown(original,"git.target-verification-outcome-unknown","The original verifier attempt must be reconciled") : original;
                    }
                    if(closed||workspace==null)throw new IllegalStateException("Original target mechanism must be prepared before Git delivery");
                    String attemptId=binding.attemptId;
                    var running=new AppProtocol.GitTargetVerification(AppProtocol.GitTargetVerificationStatus.RUNNING,attemptId,binding.verifierSpecRef,
                            binding.originalCommandDigest,binding.treeOid,binding.expectedWorkspaceDigest,"","","","");
                    OwnerPrivateStateFiles.atomicCreate(resultPath,"Original target verification",out->out.write(JSON.writeValueAsBytes(running)));
                    AppProtocol.GitTargetVerification result;
                    try {
                        CommandTool.requireCompatibleRunner(workspace,spec);
                        var before=workspace.productSnapshot().currentTree();
                        if(!before.complete()||!before.digest().equals(binding.expectedWorkspaceDigest)) {
                            String evidence=writeEvidence(directory,binding,"NOT_DISPATCHED",before.digest(),before.complete(),"");
                            result=failed(running,before.digest(),evidence,"git.target-workspace-drift","The target workspace differs from the reviewed verification input");
                        } else {
                            ToolInvocation invocation=new ToolInvocation(RunId.of(binding.runId),TurnId.of("delivery-"+attemptId),
                                    ToolCallId.of("target-verification-"+attemptId),"run_command",ToolInput.json("{}"),Map.of());
                            ToolResult observed=CommandTool.replayTrusted(workspace,spec,invocation,
                                    new ToolExecutionContext(Instant.now().plus(spec.effectiveTimeout()).plusSeconds(30),()->false));
                            var after=workspace.productSnapshot().currentTree();
                            boolean accepted=accepted(observed.structuredJson().orElse(""));
                            String evidence=writeEvidence(directory,binding,observed.outcome().name(),after.digest(),after.complete(),observed.structuredJson().orElse(""));
                            if(observed.outcome()==ToolResult.Outcome.UNKNOWN)
                                result=new AppProtocol.GitTargetVerification(AppProtocol.GitTargetVerificationStatus.UNKNOWN,
                                        attemptId,binding.verifierSpecRef,binding.originalCommandDigest,binding.treeOid,
                                        binding.expectedWorkspaceDigest,after.digest(),evidence,
                                        "git.target-verification-outcome-unknown","The target verification could not prove execution settlement");
                            else if(observed.outcome()==ToolResult.Outcome.SUCCEEDED&&accepted&&after.complete()&&after.digest().equals(binding.expectedWorkspaceDigest))
                                result=new AppProtocol.GitTargetVerification(AppProtocol.GitTargetVerificationStatus.PASSED,attemptId,binding.verifierSpecRef,
                                        binding.originalCommandDigest,binding.treeOid,binding.expectedWorkspaceDigest,after.digest(),evidence,"","");
                            else result=new AppProtocol.GitTargetVerification(AppProtocol.GitTargetVerificationStatus.FAILED,attemptId,binding.verifierSpecRef,
                                    binding.originalCommandDigest,binding.treeOid,binding.expectedWorkspaceDigest,after.digest(),evidence,
                                    "git.target-verification-failed","The target verification failed or changed the reviewed workspace");
                        }
                    } catch(RuntimeException unknown) { result=unknown(running,"git.target-verification-outcome-unknown","The original target verification requires inspection"); }
                    finish(directory,binding,running,result);return result;
                });
            }catch(IOException failure){throw new IllegalStateException("git.target-verifier-state-unavailable",failure);}
        }
        @Override public void close(){closed=true;if(workspace!=null){workspace.close();workspace=null;}}
    }
    private record Evidence(Binding binding,String outcome,String workspaceDigest,boolean complete,String structuredResult) {}

    private static <T> T readExact(Path path,int limit,Class<T> type,String label)throws IOException {
        OwnerPrivateStateFiles.requirePrivateRegularFile(path,label);
        byte[] bytes;
        try(var input=Files.newInputStream(path,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)){
            bytes=input.readNBytes(limit+1);
        }
        if(bytes.length>limit)throw new IOException(label+" exceeds bound");
        T value=JSON.readValue(bytes,type);
        if(value==null||!Arrays.equals(bytes,JSON.writeValueAsBytes(value)))
            throw new IOException("Invalid "+label);
        return value;
    }

    private static Binding readBinding(Path path)throws IOException {
        Binding value=readExact(path,MAX_RECORD_BYTES,Binding.class,"Original verifier intent");
        if(value.attemptId==null||!UUID.fromString(value.attemptId).toString().equals(value.attemptId))
            throw new IOException("Invalid original verifier binding");
        return value;
    }

    private static AppProtocol.GitTargetVerification readResult(Path directory,Binding binding)throws IOException {
        var value=readExact(directory.resolve("verification-result.json"),MAX_RECORD_BYTES,
                AppProtocol.GitTargetVerification.class,"Original verifier result");
        requireResult(directory,binding,value);
        return value;
    }

    private static void requireResult(Path directory,Binding binding,AppProtocol.GitTargetVerification value)throws IOException {
        if(!value.attemptId().equals(binding.attemptId)||!value.verifierSpecRef().equals(binding.verifierSpecRef)
                ||!value.originalCommandDigest().equals(binding.originalCommandDigest)||!value.targetTreeOid().equals(binding.treeOid)
                ||!value.expectedWorkspaceDigest().equals(binding.expectedWorkspaceDigest))
            throw new IOException("Original verifier state binding differs");
        if(value.status()==AppProtocol.GitTargetVerificationStatus.RUNNING){
            if(!value.observedWorkspaceDigest().isEmpty()||!value.evidenceRef().isEmpty())
                throw new IOException("Running verifier cannot have completed evidence");
            return;
        }
        if(value.status()==AppProtocol.GitTargetVerificationStatus.UNKNOWN&&value.evidenceRef().isEmpty()){
            if(!value.observedWorkspaceDigest().isEmpty())throw new IOException("Unbound verifier observation");
            return;
        }
        if(value.status()!=AppProtocol.GitTargetVerificationStatus.PASSED
                &&value.status()!=AppProtocol.GitTargetVerificationStatus.FAILED
                &&value.status()!=AppProtocol.GitTargetVerificationStatus.UNKNOWN)
            throw new IOException("Invalid persisted verifier status");
        Path path=directory.resolve("verification-evidence.json");
        Evidence evidence=readExact(path,MAX_EVIDENCE_BYTES,Evidence.class,"Original verifier evidence");
        byte[] bytes=JSON.writeValueAsBytes(evidence);
        if(!CodeDigests.sha256(bytes).equals(value.evidenceRef())||!binding.equals(evidence.binding)
                ||!value.observedWorkspaceDigest().equals(evidence.workspaceDigest)
                ||evidence.outcome==null||evidence.structuredResult==null)
            throw new IOException("Original verifier evidence differs");
        boolean matchingTree=evidence.complete&&binding.expectedWorkspaceDigest.equals(evidence.workspaceDigest);
        boolean passed="SUCCEEDED".equals(evidence.outcome)&&accepted(evidence.structuredResult)&&matchingTree;
        boolean failed=switch(evidence.outcome){
            case "NOT_DISPATCHED" -> evidence.structuredResult.isEmpty()&&!matchingTree;
            case "KNOWN_FAILURE" -> true;
            case "SUCCEEDED" -> !passed;
            default -> false;
        };
        if(!(switch(value.status()){
            case PASSED -> passed;
            case FAILED -> failed;
            case UNKNOWN -> "UNKNOWN".equals(evidence.outcome);
            default -> false;
        }))throw new IOException("Verifier outcome does not match its original evidence");
    }

    private static boolean accepted(String structured){
        if(structured.isEmpty())return false;
        var fact=CodeJson.object(structured).path("verification").path("accepted");
        return fact.isBoolean()&&fact.booleanValue();
    }

    private static String writeEvidence(Path directory,Binding binding,String outcome,String workspaceDigest,boolean complete,String structured)throws IOException {
        byte[] bytes=JSON.writeValueAsBytes(new Evidence(binding,outcome,workspaceDigest,complete,structured));
        if(bytes.length>MAX_EVIDENCE_BYTES)throw new IOException("Verifier evidence exceeds bound");
        OwnerPrivateStateFiles.atomicCreate(directory.resolve("verification-evidence.json"),"Original target verification evidence",out->out.write(bytes));
        return CodeDigests.sha256(bytes);
    }

    private static void finish(Path directory,Binding binding,AppProtocol.GitTargetVerification expected,
            AppProtocol.GitTargetVerification next)throws IOException{
        if(expected.status()!=AppProtocol.GitTargetVerificationStatus.RUNNING
                ||!readResult(directory,binding).equals(expected)
                ||next.status()==AppProtocol.GitTargetVerificationStatus.RUNNING)
            throw new IOException("Original verifier transition differs");
        requireResult(directory,binding,next);
        byte[] bytes=JSON.writeValueAsBytes(next);
        OwnerPrivateStateFiles.atomicReplace(directory.resolve("verification-result.json"),"Original target verification",out->out.write(bytes));
    }

    private static AppProtocol.GitTargetVerification unknown(AppProtocol.GitTargetVerification v,String reason,String explanation){
        return new AppProtocol.GitTargetVerification(AppProtocol.GitTargetVerificationStatus.UNKNOWN,v.attemptId(),v.verifierSpecRef(),v.originalCommandDigest(),
                v.targetTreeOid(),v.expectedWorkspaceDigest(),v.observedWorkspaceDigest(),v.evidenceRef(),reason,explanation);
    }
    private static AppProtocol.GitTargetVerification failed(AppProtocol.GitTargetVerification v,String observed,String evidence,String reason,String explanation){
        return new AppProtocol.GitTargetVerification(AppProtocol.GitTargetVerificationStatus.FAILED,v.attemptId(),v.verifierSpecRef(),v.originalCommandDigest(),
                v.targetTreeOid(),v.expectedWorkspaceDigest(),observed,evidence,reason,explanation);
    }
}
