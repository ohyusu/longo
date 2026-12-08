package io.github.ohyusu.longo.producthost.delivery;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidence;
import io.github.ohyusu.longo.appserver.store.GitDeliveryService;
import io.github.ohyusu.longo.appserver.store.TaskBriefStore;
import io.github.ohyusu.longo.code.evidence.CodeDeliveryRecoveryState;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.evidence.ProductDeliveryRecoveryStore;
import io.github.ohyusu.longo.producthost.evidence.ProductRunEvidenceStore;
import io.github.ohyusu.longo.producthost.session.ProductSessionStore;
import io.github.ohyusu.longo.producthost.session.WorkspaceRunLeases;
import io.github.ohyusu.longo.producthost.workspace.ProductExecutionEnvironment;
import io.github.ohyusu.longo.producthost.workspace.ProductManagedWorktreeService;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Routes every Git handoff to the exact checkout persisted for its Session.
 */
public final class ProductGitDeliveryRouter implements GitDeliveryService {
    private final Function<SessionId, ProductExecutionEnvironment> environments;
    private final ProductDeliveryEvidenceSource deliveryEvidence;
    private final Optional<TaskBriefStore> taskBriefStore;
    private final Optional<OrdinaryRecovery> recovery;
    private final Path localWorkspace;
    private final boolean originalSession;
    private final Map<Path, ProductGitDeliveryService> services = new ConcurrentHashMap<>();

    public ProductGitDeliveryRouter(Function<SessionId, ProductExecutionEnvironment> environments,
            ProductRunEvidenceStore evidenceStore, Optional<TaskBriefStore> taskBriefStore,
            Optional<ProductDeliveryRecoveryStore> recoveryStore,
            ProductSessionStore sessions, Path localWorkspace) {
        this.environments = Objects.requireNonNull(environments, "environments");
        Objects.requireNonNull(evidenceStore, "evidenceStore");
        this.deliveryEvidence = ProductDeliveryEvidenceSource.local(evidenceStore);
        this.taskBriefStore = Objects.requireNonNull(taskBriefStore, "taskBriefStore");
        Objects.requireNonNull(sessions, "sessions");
        this.recovery = Objects.requireNonNull(recoveryStore, "recoveryStore")
                .map(store -> new OrdinaryRecovery(sessions, evidenceStore, store));
        this.localWorkspace = Objects.requireNonNull(localWorkspace, "localWorkspace");
        this.originalSession = false;
    }

    /** Original Session assembly; no Local transcript or Local recovery store is consulted. */
    public ProductGitDeliveryRouter(Function<SessionId,ProductExecutionEnvironment> environments,
            ProductDeliveryEvidenceSource deliveryEvidence,Path localWorkspace){
        this.environments=Objects.requireNonNull(environments);
        this.deliveryEvidence=Objects.requireNonNull(deliveryEvidence);
        this.localWorkspace=Objects.requireNonNull(localWorkspace);this.taskBriefStore=Optional.empty();this.recovery=Optional.empty();
        this.originalSession = true;
    }

    /** Trusted managed delivery assembly; structural plan data alone cannot create this execution authority. */
    public interface ManagedDelivery {
        ProductManagedWorktreeService.HandoffReadiness readiness(ProductExecutionEnvironment environment, String expectedParentOid);
        Facts observe(ProductExecutionEnvironment environment, AppProtocol.GitCommitReceipt receipt);
        default Facts reconcile(ProductExecutionEnvironment environment,AppProtocol.GitCommitReceipt receipt){return observe(environment,receipt);}
        Facts apply(ProductExecutionEnvironment environment, AppProtocol.GitDeliveryCommitParams params, AppProtocol.GitCommitReceipt receipt);
        AppProtocol.GitDeliveryCommitResult commitSource(ProductExecutionEnvironment environment, AppProtocol.GitDeliveryCommitParams params,
                java.util.function.Supplier<AppProtocol.GitDeliveryCommitResult> sourceCommit);
    }
    public record Facts(AppProtocol.GitTargetHandoff handoff, AppProtocol.GitTargetVerification verification) {
        public Facts { Objects.requireNonNull(handoff); Objects.requireNonNull(verification); }
        public boolean complete() { return handoff.status()==AppProtocol.GitTargetHandoffStatus.CONFIRMED
                && verification.status()==AppProtocol.GitTargetVerificationStatus.PASSED; }
    }
    private ManagedDelivery managedDelivery;

    public ProductGitDeliveryRouter withManagedDelivery(ManagedDelivery trustedDelivery) {
        if(managedDelivery!=null)throw new IllegalStateException("Managed delivery assembly is already installed");
        managedDelivery=Objects.requireNonNull(trustedDelivery);return this;
    }

    @Override public AppProtocol.GitDeliveryPreviewResult preview(AppProtocol.GitDeliveryPreviewParams params) {
        ProductExecutionEnvironment environment=environment(params.sessionId());
        var preview=service(environment).preview(params);
        if(environment.kind()==ProductExecutionEnvironment.Kind.LOCAL)return preview;
        if(!preview.receipt().isEmpty())return project(preview,observe(environment,preview.receipt().get(0)));
        if(preview.outcome()!=AppProtocol.GitDeliveryPreviewOutcome.READY)return preview;
        var ready=readiness(environment,preview.headOid());
        if(!ready.ready())return unavailable(params,ready.reasonCode(),ready.explanation());
        return new AppProtocol.GitDeliveryPreviewResult(preview.outcome(),preview.sessionId(),preview.runId(),
                ready.branch(),preview.headOid(),preview.treeOid(),preview.previewDigest(),preview.suggestedMessage(),
                preview.verificationKind(),preview.files(),preview.receipt(),preview.reasonCode(),preview.explanation(),
                AppProtocol.GitTargetHandoff.managedNotStarted(ready.branch()),AppProtocol.GitTargetVerification.notStarted(),false);
    }

    @Override public AppProtocol.GitDeliveryCommitResult commit(AppProtocol.GitDeliveryCommitParams params) {
        ProductExecutionEnvironment environment=environment(params.sessionId());
        if(environment.kind()==ProductExecutionEnvironment.Kind.LOCAL){
            try(var lease=WorkspaceRunLeases.acquireRunLease(environment.workspace())){
                var result=service(environment).commit(params);
                if(result.deliveryComplete())recovery.ifPresent(value -> result.receipt().forEach(value::retire));return result;
            }
        }
        var observed=originalReceipt(params, service(environment).reconcile(params));
        if (observed.outcome() == AppProtocol.GitDeliveryCommitOutcome.STALE) return observed;
        if(!observed.receipt().isEmpty()){
            var receipt=observed.receipt().get(0);Facts facts=observe(environment,receipt);
            if(facts.complete())return completeRecovery(environment,project(observed,facts));
            if(managedDelivery==null||facts.verification().status()!=AppProtocol.GitTargetVerificationStatus.NOT_STARTED)
                return project(observed,facts);
            return completeRecovery(environment,project(observed,apply(environment,params,receipt)));
        }
        var ready=readiness(environment,params.expectedHeadOid());
        if(!ready.ready())return failure(AppProtocol.GitDeliveryCommitOutcome.NOT_COMMITTED,params,params.expectedHeadOid(),ready.reasonCode(),ready.explanation());
        AppProtocol.GitDeliveryCommitResult source;
        source=originalReceipt(params, managedDelivery.commitSource(environment,params,()->service(environment).commit(params)));
        if(source.receipt().isEmpty())return source;
        return completeRecovery(environment,project(source,apply(environment,params,source.receipt().get(0))));
    }

    @Override public AppProtocol.GitDeliveryCommitResult reconcile(AppProtocol.GitDeliveryCommitParams params) {
        ProductExecutionEnvironment environment=environment(params.sessionId());
        var source=originalReceipt(params, service(environment).reconcile(params));
        if(source.receipt().isEmpty())return source;
        if(environment.kind()==ProductExecutionEnvironment.Kind.LOCAL)return completeRecovery(environment,source);
        Facts facts;
        try{facts=managedDelivery==null?observe(environment,source.receipt().get(0)):managedDelivery.reconcile(environment,source.receipt().get(0));}
        catch(RuntimeException unavailable){facts=observe(environment,source.receipt().get(0));}
        return completeRecovery(environment,project(source,facts));
    }

    private AppProtocol.GitDeliveryCommitResult originalReceipt(AppProtocol.GitDeliveryCommitParams params,
            AppProtocol.GitDeliveryCommitResult source) {
        if (!originalSession || source.receipt().isEmpty()) return source;
        // Generic Git delivery can report any prior commit of the run. An Original Session resumes its exact operation.
        var receipt = source.receipt().get(0);
        if (receipt.operationId().equals(params.operationId()) && receipt.parentOid().equals(params.expectedHeadOid())
                && receipt.treeOid().equals(params.expectedTreeOid()) && receipt.message().equals(params.message().strip()))
            return source;
        return failure(AppProtocol.GitDeliveryCommitOutcome.STALE, params, source.currentHeadOid(),
                "git.original-delivery-conflict", "The retained commit does not match this original delivery request");
    }

    private AppProtocol.GitDeliveryCommitResult completeRecovery(ProductExecutionEnvironment environment,AppProtocol.GitDeliveryCommitResult result){
        if(result.deliveryComplete())recovery.ifPresent(value -> result.receipt().forEach(receipt->value.retireIfIdle(environment,receipt)));return result;
    }
    private ProductManagedWorktreeService.HandoffReadiness readiness(ProductExecutionEnvironment environment,String parent){
        return managedDelivery==null?new ProductManagedWorktreeService.HandoffReadiness(false,"","git.managed-delivery-unavailable",
                "Managed delivery requires its original trusted resource authority and complete verifier specification")
                :managedDelivery.readiness(environment,parent);
    }
    private Facts observe(ProductExecutionEnvironment environment,AppProtocol.GitCommitReceipt receipt){
        if(managedDelivery==null)return pending("git.managed-delivery-unavailable","The original target delivery has not been confirmed");
        try{return managedDelivery.observe(environment,receipt);}catch(RuntimeException unavailable){
            return pending("git.target-observation-unavailable","Current target delivery facts could not be read");}
    }
    private Facts apply(ProductExecutionEnvironment environment,AppProtocol.GitDeliveryCommitParams params,AppProtocol.GitCommitReceipt receipt){
        try{return managedDelivery.apply(environment,params,receipt);}catch(RuntimeException unavailable){
            // Never revoke the immutable source receipt after a later boundary failed.
            return observe(environment,receipt);
        }
    }
    private static Facts pending(String reason,String explanation){return new Facts(new AppProtocol.GitTargetHandoff(
            AppProtocol.GitDeliveryTargetKind.MANAGED,AppProtocol.GitTargetHandoffStatus.UNKNOWN,"","","",reason,explanation),
            AppProtocol.GitTargetVerification.unavailable(reason,explanation));}
    private static AppProtocol.GitDeliveryPreviewResult project(AppProtocol.GitDeliveryPreviewResult source,Facts facts){
        return new AppProtocol.GitDeliveryPreviewResult(source.outcome(),source.sessionId(),source.runId(),source.branch(),source.headOid(),
                source.treeOid(),source.previewDigest(),source.suggestedMessage(),source.verificationKind(),source.files(),source.receipt(),
                source.reasonCode(),source.explanation(),facts.handoff(),facts.verification(),facts.complete());
    }
    private static AppProtocol.GitDeliveryCommitResult project(AppProtocol.GitDeliveryCommitResult source,Facts facts){
        return new AppProtocol.GitDeliveryCommitResult(source.outcome(),source.operationId(),source.sessionId(),source.runId(),source.currentHeadOid(),
                source.receipt(),source.reasonCode(),source.explanation(),facts.handoff(),facts.verification(),facts.complete());
    }
    private boolean delivered(String session,String run){return preview(new AppProtocol.GitDeliveryPreviewParams(session,run)).deliveryComplete();}

    @Override public AppProtocol.GitPushPreviewResult previewPush(AppProtocol.GitPushPreviewParams params) {
        if(!delivered(params.sessionId(),params.runId()))return new AppProtocol.GitPushPreviewResult(AppProtocol.GitPushPreviewOutcome.UNAVAILABLE,
                params.sessionId(),params.runId(),"","","","","","","",List.of(),"git.delivery-incomplete","Complete target delivery and verification before Push");
        return localService().previewPush(params);
    }
    @Override public AppProtocol.GitPushResult push(AppProtocol.GitPushParams params) {
        try(var lease=WorkspaceRunLeases.acquireRunLease(localWorkspace)){
            if(!delivered(params.sessionId(),params.runId()))return new AppProtocol.GitPushResult(AppProtocol.GitPushOutcome.NOT_PUSHED,
                    params.operationId(),params.sessionId(),params.runId(),"",List.of(),"git.delivery-incomplete","Complete target delivery and verification before Push");
            return localService().push(params);
        }
    }
    @Override public AppProtocol.GitPushResult reconcilePush(AppProtocol.GitPushParams params){environment(params.sessionId());return localService().reconcilePush(params);}
    @Override public AppProtocol.GitPullRequestPreviewResult previewPullRequest(AppProtocol.GitPullRequestPreviewParams params) {
        if(!delivered(params.sessionId(),params.runId()))return new AppProtocol.GitPullRequestPreviewResult(AppProtocol.GitPullRequestPreviewOutcome.UNAVAILABLE,
                params.sessionId(),params.runId(),"","","","","",0,"","","",List.of(),"git.delivery-incomplete","Complete target delivery and verification before creating a pull request");
        return localService().previewPullRequest(params);
    }
    @Override public AppProtocol.GitPullRequestResult createPullRequest(AppProtocol.GitPullRequestParams params) {
        try(var lease=WorkspaceRunLeases.acquireRunLease(localWorkspace)){
            if(!delivered(params.sessionId(),params.runId()))return new AppProtocol.GitPullRequestResult(AppProtocol.GitPullRequestOutcome.NOT_CREATED,
                    params.operationId(),params.sessionId(),params.runId(),List.of(),"git.delivery-incomplete","Complete target delivery and verification before creating a pull request");
            return localService().createPullRequest(params);
        }
    }
    @Override public AppProtocol.GitPullRequestResult reconcilePullRequest(AppProtocol.GitPullRequestParams params){environment(params.sessionId());return localService().reconcilePullRequest(params);}
    public Set<ProductGitDeliveryService.DeliveryRun> committedRuns(Set<ProductGitDeliveryService.DeliveryRun> candidates){
        LinkedHashSet<ProductGitDeliveryService.DeliveryRun> completed=new LinkedHashSet<>();
        for(var candidate:Set.copyOf(candidates))if(delivered(candidate.sessionId().value(),candidate.runId().value()))completed.add(candidate);
        return Set.copyOf(completed);
    }

    private record OrdinaryRecovery(ProductSessionStore sessions, ProductRunEvidenceStore evidenceStore,
            ProductDeliveryRecoveryStore store) {
        private void retireIfIdle(ProductExecutionEnvironment environment, AppProtocol.GitCommitReceipt receipt) {
            try {
                Optional<WorkspaceRunLeases.RunLease> available = WorkspaceRunLeases.tryAcquireRunLease(environment.workspace());
                if (available.isPresent()) {
                    try (WorkspaceRunLeases.RunLease lease = available.orElseThrow()) {
                        retire(receipt);
                    }
                }
            } catch (RuntimeException ignored) {
                // The Git receipt remains valid when checkpoint cleanup cannot acquire the workspace.
            }
        }

        /** Retires only the current delivered Run while its exact workspace lease is held. */
        private void retire(AppProtocol.GitCommitReceipt receipt) {
            try {
                SessionId sessionId = SessionId.of(receipt.sessionId());
                long headVersion = sessions.head(sessionId).toCompletableFuture().join().version();
                CodeSessionRunEvidence latest = evidenceStore.latestBySession(Map.of(sessionId, headVersion)).get(sessionId);
                if (latest == null || latest.sessionVersion() != headVersion
                        || !latest.runId().value().equals(receipt.runId())) {
                    return;
                }
                Optional<CodeDeliveryRecoveryState> pending = store.read(sessionId);
                if (pending.isPresent()
                        && evidenceStore.matchesContinuableDelivery(sessionId, headVersion, pending.orElseThrow())) {
                    store.clearIfMatches(sessionId, pending.orElseThrow());
                }
            } catch (RuntimeException ignored) {
                // Cleanup cannot revoke a proven Git delivery; a later explicit reconciliation can retry it.
            }
        }
    }

    private ProductExecutionEnvironment environment(String sessionId) {
        return environment(SessionId.of(sessionId));
    }

    private ProductExecutionEnvironment environment(SessionId sessionId) {
        return environments.apply(sessionId);
    }

    private ProductGitDeliveryService service(ProductExecutionEnvironment environment) {
        Path workspace = environment.workspace();
        return services.computeIfAbsent(workspace, path -> new ProductGitDeliveryService(path, deliveryEvidence,
                taskBriefStore, environment.kind() == ProductExecutionEnvironment.Kind.LOCAL
                        ? AppProtocol.GitDeliveryTargetKind.LOCAL : AppProtocol.GitDeliveryTargetKind.MANAGED));
    }

    private ProductGitDeliveryService localService() {
        return service(ProductExecutionEnvironment.local(localWorkspace));
    }

    private static AppProtocol.GitDeliveryPreviewResult unavailable(AppProtocol.GitDeliveryPreviewParams params,String reason,String explanation){
        return new AppProtocol.GitDeliveryPreviewResult(AppProtocol.GitDeliveryPreviewOutcome.UNAVAILABLE,params.sessionId(),params.runId(),
                "","","","","","",List.of(),List.of(),reason,explanation,AppProtocol.GitTargetHandoff.managedNotStarted(""),
                AppProtocol.GitTargetVerification.notStarted(),false);
    }
    private static AppProtocol.GitDeliveryCommitResult failure(AppProtocol.GitDeliveryCommitOutcome outcome,AppProtocol.GitDeliveryCommitParams params,
            String head,String reason,String explanation){
        return new AppProtocol.GitDeliveryCommitResult(outcome,params.operationId(),params.sessionId(),params.runId(),head,List.of(),reason,explanation,
                AppProtocol.GitTargetHandoff.managedNotStarted(""),AppProtocol.GitTargetVerification.notStarted(),false);
    }
}
