package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.session.SessionAccess;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.delivery.ProductGitDeliveryRouter;
import io.github.ohyusu.longo.producthost.delivery.ProductTargetVerifier;
import io.github.ohyusu.longo.producthost.delivery.ProductDeliveryEvidenceSource;
import io.github.ohyusu.longo.producthost.evidence.ProductRunEvidenceStore;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import io.github.ohyusu.longo.producthost.workspace.ProductExecutionEnvironment;
import io.github.ohyusu.longo.producthost.workspace.ProductManagedWorktreeService.HandoffReadiness;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Trusted composition of original S1 provenance, current delivery access, retained W, fixed Git worker and target verifier. */
public final class ProductManagedDeliveryService implements ProductGitDeliveryRouter.ManagedDelivery {
    public record WorkerConfiguration(Path jdkHome,List<Path> classpath,Path userHome) {
        public WorkerConfiguration { Objects.requireNonNull(jdkHome);classpath=List.copyOf(classpath);Objects.requireNonNull(userHome); }
    }
    private final ProductResourceStore store;
    private final WorkspaceResourceCreation originalCreation;
    private final Consumer<SessionId> requireDeliveryAccess;
    private final WorkerConfiguration workerConfiguration;
    private final ProductRunEvidenceStore evidence;
    private final ProductTargetVerifier verifier;
    private final ProductDeliveryEvidenceSource deliveryEvidence;
    private Runnable beforeSourceCommit=()->{};
    private WorkspaceResourcePreparation.CommittedResourcePlan previewOriginal;
    public ProductManagedDeliveryService(ProductResourceStore store,SessionAccess trustedSessionAccess,
            Consumer<SessionId> requireCurrentDeliveryAccess,WorkerConfiguration workerConfiguration,
            ProductRunEvidenceStore evidence,ProductTargetVerifier verifier) {
        this(store,trustedSessionAccess,requireCurrentDeliveryAccess,workerConfiguration,evidence,verifier,ProductDeliveryEvidenceSource.local(evidence));
    }
    ProductManagedDeliveryService beforeSourceCommit(Runnable validation){this.beforeSourceCommit=Objects.requireNonNull(validation);return this;}
    /** Only a newly assembled preview request may freeze this instance's own authenticated read observation. */
    ProductManagedDeliveryService preparePreview(ProductExecutionEnvironment environment){
        if(previewOriginal!=null)throw new IllegalStateException("git.preview-already-prepared");
        previewOriginal=original(environment);
        return this;
    }
    public ProductManagedDeliveryService(ProductResourceStore store,SessionAccess trustedSessionAccess,
            Consumer<SessionId> requireCurrentDeliveryAccess,WorkerConfiguration workerConfiguration,
            ProductRunEvidenceStore evidence,ProductTargetVerifier verifier,ProductDeliveryEvidenceSource deliveryEvidence) {
        this.store=Objects.requireNonNull(store);this.originalCreation=new WorkspaceResourceCreation(Objects.requireNonNull(trustedSessionAccess));
        this.requireDeliveryAccess=Objects.requireNonNull(requireCurrentDeliveryAccess);this.workerConfiguration=Objects.requireNonNull(workerConfiguration);
        this.evidence=Objects.requireNonNull(evidence);this.verifier=Objects.requireNonNull(verifier);
        this.deliveryEvidence=Objects.requireNonNull(deliveryEvidence);
    }
    @Override public HandoffReadiness readiness(ProductExecutionEnvironment environment,String expectedParentOid){
        try {
            var committed=observedOriginal(environment);var plan=committed.plan();
            if(!plan.sourceBaseCommit().equals(expectedParentOid)||plan.sourceDirty()||plan.sourceBaseBranch().isEmpty())
                return blocked("git.managed-base-mismatch","Managed delivery requires the original clean source branch and exact base");
            var current=GitResourceWorkerLauncher.inspectDestination(workerConfiguration.jdkHome,workerConfiguration.classpath,workerConfiguration.userHome,
                    plan.sourceRepositoryRoot(),destination(plan),plan.materializationBudget());
            if(current.dirty()||!current.baseCommit().equals(plan.sourceBaseCommit())||!current.baseBranch().equals(plan.sourceBaseBranch()))
                return blocked("git.managed-target-changed","The destination branch, HEAD or workspace changed from the original base");
            return new HandoffReadiness(true,plan.sourceBaseBranch().orElseThrow(),"","");
        }catch(RuntimeException|IOException unavailable){return blocked("git.managed-delivery-unavailable","Original managed delivery authority is unavailable");}
    }
    @Override public AppProtocol.GitDeliveryCommitResult commitSource(ProductExecutionEnvironment environment,
            AppProtocol.GitDeliveryCommitParams params,java.util.function.Supplier<AppProtocol.GitDeliveryCommitResult> sourceCommit){
        SessionId delivery=SessionId.of(params.sessionId());requireDeliveryAccess.accept(delivery);
        var committed=original(environment);
        try(var lease=store.acquireReviewedDeliveryCommit(committed)){
            var plan=committed.plan();lease.requireHeld(List.of(plan.targetRepositoryRoot(),plan.targetGitDirectory(),plan.executionWorkspace()));
            requireDeliveryAccess.accept(delivery);
            store.withResourceControl(committed,()->null);
            beforeSourceCommit.run();
            requireDeliveryAccess.accept(delivery);
            var current = GitResourceWorkerLauncher.inspectDestination(workerConfiguration.jdkHome,
                    workerConfiguration.classpath, workerConfiguration.userHome,
                    plan.sourceRepositoryRoot(), destination(plan), plan.materializationBudget());
            if (current.dirty() || !current.baseCommit().equals(plan.sourceBaseCommit())
                    || !current.baseBranch().equals(plan.sourceBaseBranch())) {
                throw new IllegalStateException("git.managed-target-changed");
            }
            requireDeliveryAccess.accept(delivery);
            return sourceCommit.get();
        }catch(IOException failure){throw new IllegalStateException("git.reviewed-workspace-authority-unavailable",failure);}
    }

    @Override public ProductGitDeliveryRouter.Facts observe(ProductExecutionEnvironment environment,AppProtocol.GitCommitReceipt receipt){
        var committed=observedOriginal(environment);var plan=committed.plan();
        AppProtocol.GitTargetVerification verification=observeVerification(receipt,destination(plan));
        Optional<WorkspaceResourceDeliveryAuthority> authority=readAuthority(receipt);
        if(authority.isEmpty())return new ProductGitDeliveryRouter.Facts(
                verification.status()==AppProtocol.GitTargetVerificationStatus.NOT_STARTED
                    ? AppProtocol.GitTargetHandoff.managedNotStarted(plan.sourceBaseBranch().orElseThrow())
                    : new AppProtocol.GitTargetHandoff(AppProtocol.GitDeliveryTargetKind.MANAGED,AppProtocol.GitTargetHandoffStatus.UNKNOWN,
                        plan.sourceBaseBranch().orElseThrow(),"","","git.target-authority-unavailable","The original target delivery authority is unavailable"),verification);
        var exact=authority.orElseThrow();requireReceipt(exact,receipt);exact.validateAgainst(plan);
        try {
            var execution=new WorkspaceDeliveryExecution(store,worker(plan),()->requireDeliveryAccess.accept(SessionId.of(receipt.sessionId())));
            return project(plan,receipt,execution.observe(committed,exact),verification);
        }catch(IOException failure){throw new IllegalStateException("git.managed-observation-unavailable",failure);}
    }
    @Override public ProductGitDeliveryRouter.Facts reconcile(ProductExecutionEnvironment environment,AppProtocol.GitCommitReceipt receipt){
        var committed=original(environment);var originalAuthority=readAuthority(receipt);
        if(originalAuthority.isPresent()) {
            var authority=originalAuthority.orElseThrow();requireReceipt(authority,receipt);authority.validateAgainst(committed.plan());
            var verification=observeVerification(receipt,destination(committed.plan()));
            if(verification.status()==AppProtocol.GitTargetVerificationStatus.UNKNOWN){
                try {
                    new WorkspaceDeliveryExecution(store,worker(committed.plan()),()->requireDeliveryAccess.accept(SessionId.of(receipt.sessionId())))
                            .cleanupOriginal(committed,authority,()->verifier.cleanupOriginal(receipt,destination(committed.plan())));
                }catch(IOException|RuntimeException unconfirmed){ /* Original UNKNOWN and its retained W remain authoritative. */ }
            }
        }
        return observe(environment,receipt);
    }
    @Override public ProductGitDeliveryRouter.Facts apply(ProductExecutionEnvironment environment,AppProtocol.GitDeliveryCommitParams params,AppProtocol.GitCommitReceipt receipt){
        SessionId delivery=SessionId.of(params.sessionId());requireDeliveryAccess.accept(delivery);
        var committed=original(environment);var plan=committed.plan();
        try(var prepared=verifier.prepare(params,environment.workspace(),destination(plan))){
            GitResourceWorkerLauncher worker=worker(plan);
            WorkspaceResourceDeliveryAuthority authority;
            var prior=readAuthority(receipt);
            if(prior.isPresent()){authority=prior.orElseThrow();requireReceipt(authority,receipt);authority.validateAgainst(plan);}
            else {
                var closure=worker.inspectClosure(plan.targetRepositoryRoot(),plan.executionWorkspace(),receipt.commitOid());
                if(!closure.baseTree().equals(receipt.treeOid()))throw new IllegalStateException("git.reviewed-tree-mismatch");
                var intent=new LinkedHashMap<String,Object>();intent.put("operationId",params.operationId());intent.put("sessionId",params.sessionId());
                intent.put("runId",params.runId());intent.put("parentOid",receipt.parentOid());intent.put("treeOid",receipt.treeOid());
                intent.put("message",receipt.message());intent.put("target",destination(plan).toString());
                intent.put("verifierSpecRef",evidence.trustedVerifierSpec(delivery,RunId.of(params.runId())).orElseThrow().digest());
                authority=new WorkspaceResourceDeliveryAuthority(params.operationId(),CodeDigests.sha256(CodeJson.write(intent)),receiptDigest(receipt),delivery,
                        params.runId(),committed.digest(),plan.targetRepositoryRoot(),plan.targetGitDirectory(),plan.executionWorkspace(),receipt.commitOid(),receipt.treeOid(),
                        closure.closureDigest(),plan.sourceRepositoryRoot(),plan.sourceGitCommonDirectory(),destination(plan),plan.sourceBaseBranch().orElseThrow(),plan.sourceBaseCommit());
                persistAuthority(receipt,authority);
            }
            var execution=new WorkspaceDeliveryExecution(store,worker,()->requireDeliveryAccess.accept(delivery));
            var result=execution.advance(committed,authority,receipt,prepared);
            var verification=result.verification().orElseGet(()->observeVerification(receipt,destination(plan)));
            return project(plan,receipt,result.handoff(),verification);
        }catch(IOException failure){throw new IllegalStateException("git.managed-delivery-unavailable",failure);}
    }
    private ProductGitDeliveryRouter.Facts project(WorkspaceResourcePlan plan,AppProtocol.GitCommitReceipt receipt,
            Optional<WorkspaceResourceAttempt.ObservedResult> observed,AppProtocol.GitTargetVerification verification){
        String branch=plan.sourceBaseBranch().orElseThrow();
        Map<String,Object> facts=observed.map(WorkspaceResourceAttempt.ObservedResult::facts).orElse(Map.of());
        boolean originalFf="CONFIRMED".equals(facts.get("phase"))||Boolean.TRUE.equals(facts.get("refUpdated"));
        if(originalFf){
            try {
                var current=GitResourceWorkerLauncher.inspectSource(workerConfiguration.jdkHome,workerConfiguration.classpath,workerConfiguration.userHome,
                        plan.sourceRepositoryRoot(),destination(plan),plan.materializationBudget());
                if(!current.dirty()&&current.baseCommit().equals(receipt.commitOid())&&current.baseTree().equals(receipt.treeOid())
                        &&current.baseBranch().equals(plan.sourceBaseBranch())&&matchesReviewedWorkspace(plan,receipt,verification))return new ProductGitDeliveryRouter.Facts(new AppProtocol.GitTargetHandoff(
                                AppProtocol.GitDeliveryTargetKind.MANAGED,AppProtocol.GitTargetHandoffStatus.CONFIRMED,branch,current.baseCommit(),current.baseTree(),"",""),verification);
            }catch(IOException|RuntimeException unavailable){ /* Current target evidence remains unknown; keep original verification below. */ }
        }
        if ("PERMISSIONS_PROBE_CLEANUP_UNCONFIRMED".equals(facts.get("phase"))) {
            return new ProductGitDeliveryRouter.Facts(new AppProtocol.GitTargetHandoff(
                    AppProtocol.GitDeliveryTargetKind.MANAGED, AppProtocol.GitTargetHandoffStatus.UNKNOWN, branch, "", "",
                    "git.target-permission-check-incomplete", "Cleanup of the target permission check could not be confirmed"), verification);
        }
        boolean attempted=verification.status()!=AppProtocol.GitTargetVerificationStatus.NOT_STARTED;
        var status=originalFf||attempted||Boolean.TRUE.equals(facts.get("checkoutStarted"))||observed.isEmpty()
                ?AppProtocol.GitTargetHandoffStatus.UNKNOWN:Boolean.TRUE.equals(facts.get("objectsImported"))
                    ?AppProtocol.GitTargetHandoffStatus.OBJECTS_IMPORTED:AppProtocol.GitTargetHandoffStatus.NOT_STARTED;
        if ("session.git-reviewed-workspace-mismatch".equals(facts.get("reason"))) {
            return new ProductGitDeliveryRouter.Facts(new AppProtocol.GitTargetHandoff(
                    AppProtocol.GitDeliveryTargetKind.MANAGED, status, branch, "", "",
                    "git.reviewed-workspace-mismatch", "The reviewed workspace could not be matched to the original verification evidence"), verification);
        }
        if ("session.git-delivery-file-permissions-mismatch".equals(facts.get("reason"))) {
            return new ProductGitDeliveryRouter.Facts(new AppProtocol.GitTargetHandoff(
                    AppProtocol.GitDeliveryTargetKind.MANAGED, status, branch, "", "",
                    "git.target-file-permissions-mismatch", "The target checkout could not preserve the required file permissions"), verification);
        }
        return new ProductGitDeliveryRouter.Facts(new AppProtocol.GitTargetHandoff(AppProtocol.GitDeliveryTargetKind.MANAGED,status,branch,"","",
                "git.target-delivery-unconfirmed","The original target handoff is incomplete or its current workspace changed"),verification);
    }
    private boolean matchesReviewedWorkspace(WorkspaceResourcePlan plan,AppProtocol.GitCommitReceipt receipt,
            AppProtocol.GitTargetVerification verification) {
        try {
            String expected=verification.expectedWorkspaceDigest();
            if(expected.isEmpty()){
                var original=deliveryEvidence.exact(SessionId.of(receipt.sessionId()),RunId.of(receipt.runId()));
                if(original.isEmpty()||original.orElseThrow().unavailableReason().isPresent())return false;
                expected=original.orElseThrow().workspaceDigest();
            }
            // Git status can accept unchanged stat metadata. CONFIRMED also proves actual bytes against the original review.
            var paths=io.github.ohyusu.longo.code.workspace.WorkspacePaths.open(destination(plan));
            var current=io.github.ohyusu.longo.code.workspace.WorkspaceEvidence.captureTree(paths,null,
                    io.github.ohyusu.longo.code.execution.FaultInjector.NONE);
            return current.complete()&&current.digest().equals(expected)
                    &&(verification.status()!=AppProtocol.GitTargetVerificationStatus.PASSED
                        ||current.digest().equals(verification.observedWorkspaceDigest()));
        }catch(IOException|RuntimeException unavailable){return false;}
    }

    private AppProtocol.GitTargetVerification observeVerification(AppProtocol.GitCommitReceipt receipt,Path target){
        try{return verifier.reconcile(receipt,target);}catch(RuntimeException unavailable){return AppProtocol.GitTargetVerification.unavailable(
                "git.target-verification-unavailable","The original target verification evidence could not be read");}
    }
    private WorkspaceResourcePreparation.CommittedResourcePlan original(ProductExecutionEnvironment environment){
        if(previewOriginal!=null)throw new IllegalStateException("git.preview-cannot-dispatch-or-reconcile");
        if(environment.kind()!=ProductExecutionEnvironment.Kind.WORKTREE)throw new IllegalArgumentException("Managed environment required");
        SessionId owner=SessionId.of(environment.ownerSessionId());
        requireDeliveryAccess.accept(owner);
        try {
            var committed=originalCreation.recover(store,owner).toCompletableFuture().get(30,TimeUnit.SECONDS);
            return requireLocal(environment,committed);
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("git.original-authority-interrupted",interrupted);}
        catch(java.util.concurrent.ExecutionException|java.util.concurrent.TimeoutException|IOException unavailable){throw new IllegalStateException("git.original-authority-unconfirmed",unavailable);}
    }
    private WorkspaceResourcePreparation.CommittedResourcePlan observedOriginal(ProductExecutionEnvironment environment){
        if(previewOriginal==null)return original(environment);
        if(environment.kind()!=ProductExecutionEnvironment.Kind.WORKTREE
                ||!previewOriginal.plan().ownerSessionId().value().equals(environment.ownerSessionId())
                ||!previewOriginal.plan().executionWorkspace().equals(environment.workspace()))
            throw new IllegalStateException("git.preview-original-environment-changed");
        var owner=previewOriginal.plan().ownerSessionId();requireDeliveryAccess.accept(owner);
        var current=store.readCommittedResourcePlan(owner,previewOriginal.creation());
        if(!current.plan().equals(previewOriginal.plan())||!current.digest().equals(previewOriginal.digest())
                ||!current.originalPackage().equals(previewOriginal.originalPackage()))
            throw new IllegalStateException("git.preview-original-plan-changed");
        try{return requireLocal(environment,current);}
        catch(IOException unavailable){throw new IllegalStateException("git.original-authority-unconfirmed",unavailable);}
    }
    private WorkspaceResourcePreparation.CommittedResourcePlan requireLocal(ProductExecutionEnvironment environment,
            WorkspaceResourcePreparation.CommittedResourcePlan committed)throws IOException{
        if(!committed.plan().executionWorkspace().equals(environment.workspace()))throw new IllegalStateException("Managed workspace binding changed");
        store.withResourceControl(committed,()->{
            var metadata=WorkspaceResourceDocuments.read(ProductStoreLifecycle.read(committed.originalPackage().resolve("metadata.json"),
                    WorkspaceResourcePlan.MAX_DOCUMENT_BYTES),WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
            if(!WorkspaceResourceDocuments.string(WorkspaceResourceDocuments.object(metadata,"resourceRelation"),"workspacePreparation").equals("READY"))
                throw new IllegalStateException("session.workspace-not-ready");
            requireDeliveryAccess.accept(committed.plan().ownerSessionId());return null;
        });
        return committed;
    }
    private GitResourceWorkerLauncher worker(WorkspaceResourcePlan plan)throws IOException{return new GitResourceWorkerLauncher(workerConfiguration.jdkHome,
            workerConfiguration.classpath,workerConfiguration.userHome,store.resourceDataDirectory(),plan);}
    private Optional<WorkspaceResourceDeliveryAuthority> readAuthority(AppProtocol.GitCommitReceipt receipt){
        Path path=authorityPath(receipt);
        try {
            if(!Files.exists(path,LinkOption.NOFOLLOW_LINKS))return Optional.empty();
            OwnerPrivateStateFiles.requirePrivateRegularFile(path,"Original delivery authority");
            if(Files.size(path)>WorkspaceResourceDeliveryAuthority.MAX_DOCUMENT_BYTES)throw new IOException("Delivery authority exceeds bound");
            return Optional.of(WorkspaceResourceDeliveryAuthority.read(Files.readAllBytes(path)));
        }catch(IOException failure){throw new IllegalStateException("git.original-delivery-authority-unavailable",failure);}
    }
    private void persistAuthority(AppProtocol.GitCommitReceipt receipt,WorkspaceResourceDeliveryAuthority authority)throws IOException{
        Path path=authorityPath(receipt);byte[] bytes=authority.canonicalBytes();
        OwnerPrivateStateFiles.withLock(path.getParent().resolve("delivery-intent.lock"),"Original delivery authority",()->{
            if(Files.exists(path,LinkOption.NOFOLLOW_LINKS)){
                OwnerPrivateStateFiles.requirePrivateRegularFile(path,"Original delivery authority");
                if(!Arrays.equals(bytes,Files.readAllBytes(path)))throw new IllegalStateException("Original delivery authority changed");
            }else OwnerPrivateStateFiles.atomicReplace(path,"Original delivery authority",out->out.write(bytes));return null;
        });
    }
    private Path authorityPath(AppProtocol.GitCommitReceipt receipt){return evidence.deliveryOperationDirectory(SessionId.of(receipt.sessionId()),
            RunId.of(receipt.runId()),receipt.operationId()).resolve("delivery-authority.json");}
    private static void requireReceipt(WorkspaceResourceDeliveryAuthority a,AppProtocol.GitCommitReceipt r){
        if(!a.originalDeliveryOperationId().equals(r.operationId())||!a.deliverySessionId().value().equals(r.sessionId())||!a.runId().equals(r.runId())
                ||!a.originalCommitReceiptDigest().equals(receiptDigest(r))||!a.reviewedCommitOid().equals(r.commitOid())||!a.reviewedTreeOid().equals(r.treeOid())
                ||!a.expectedOldOid().equals(r.parentOid()))throw new IllegalStateException("Original delivery receipt changed");
    }
    static String receiptDigest(AppProtocol.GitCommitReceipt receipt){return WorkspaceResourceDeliveryAuthority.commitReceiptDigest(receipt);}
    private static Path destination(WorkspaceResourcePlan plan){return plan.sourceRepositoryRoot().resolve(plan.sourceWorkspaceRelative()).normalize();}
    private static HandoffReadiness blocked(String code,String explanation){return new HandoffReadiness(false,"",code,explanation);}
}
