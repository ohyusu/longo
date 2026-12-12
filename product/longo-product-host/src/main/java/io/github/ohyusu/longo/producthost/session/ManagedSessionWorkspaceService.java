package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.appserver.protocol.AppSessionProtocol;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.wire.SessionObservationCodec;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import io.github.ohyusu.longo.code.execution.*;
import io.github.ohyusu.longo.code.workspace.*;
import io.github.ohyusu.longo.producthost.delivery.*;
import io.github.ohyusu.longo.producthost.evidence.ProductRunEvidenceStore;
import io.github.ohyusu.longo.producthost.workspace.ProductExecutionEnvironment;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import tools.jackson.databind.JsonNode;

/** Original Session workspace review and existing Git delivery composition. No Local Session or Runtime terminal is created. */
final class ManagedSessionWorkspaceService {
    enum Action { REVIEW, DELIVER, OBSERVE_DELIVERY }
    @FunctionalInterface interface CurrentAccess { void require(SessionRef original,Action action); }
    private static final int MAX_BYTES=4*1024*1024;
    private final ProductResourceStore store;
    private final SessionAccess access;
    private final WorkspaceExecutionResources resources;
    private final WorkspaceResourceCreation creation;
    private final CurrentAccess currentAccess;
    private final ProductRunEvidenceStore evidence;
    private final ProductManagedDeliveryService.WorkerConfiguration worker;
    private final ProductTargetVerifier.TargetWorkspaceFactory targetFactory;
    private final Path sourceWorkspace;

    ManagedSessionWorkspaceService(ProductResourceStore store,SessionAccess access,String executionDomain,Path sourceWorkspace,
            CurrentAccess currentAccess,ProductManagedDeliveryService.WorkerConfiguration worker,
            ProductRunEvidenceStore evidence,ProductTargetVerifier.TargetWorkspaceFactory targetFactory){
        this.store=Objects.requireNonNull(store);this.access=Objects.requireNonNull(access);this.creation=new WorkspaceResourceCreation(access);
        this.currentAccess=Objects.requireNonNull(currentAccess);this.worker=Objects.requireNonNull(worker);
        this.evidence=Objects.requireNonNull(evidence);this.targetFactory=Objects.requireNonNull(targetFactory);this.sourceWorkspace=Objects.requireNonNull(sourceWorkspace);
        resources=new WorkspaceExecutionResources(store,access,executionDomain,(session,action)->currentAccess.require(session,Action.REVIEW));
    }

    CompletionStage<AppSessionProtocol.SessionWorkspaceReviewResult> review(SessionRef session){return attempt(()->{
        currentAccess.require(session,Action.REVIEW);
        var binding=resources.resolveOriginal(session,WorkspaceExecutionResources.Access.READ).toCompletableFuture().join();
        var committed=original(session);var plan=committed.plan();
        Captured capture=resources.withPreparedObservation(binding,WorkspaceExecutionResources.Access.READ,paths->{
            var tree=WorkspaceEvidence.captureTree(paths,resources.artifactRoot(binding),FaultInjector.NONE);
            if(!tree.complete())throw new IllegalStateException("workspace.review-tree-unavailable");
            var git=new ProductGitDeliveryService(paths.root(),(owner,key)->Optional.empty(),Optional.empty(),AppProtocol.GitDeliveryTargetKind.MANAGED);
            var files=git.reviewFiles(plan.sourceBaseCommit());
            var changed=files.stream().map(f->f.evidence().path()).toList();
            var candidates=new ArrayList<VerificationCandidate>();
            for(Path path:eligibleCommands(binding,paths,tree.digest(),changed)){
                var original=ManagedWorkspaceCommandEvidence.read(path,resources,binding);
                if(qualified(original,paths,tree.digest(),changed).isPresent())
                    candidates.add(new VerificationCandidate(path,WorkspaceResourceDocuments.digest(readBytes(path)),
                            original.prepared().digest(),original.prepared().source().turnRef(),original.operation().runId()));
            }
            var after=WorkspaceEvidence.captureTree(paths,resources.artifactRoot(binding),FaultInjector.NONE);
            if(!after.complete()||!after.digest().equals(tree.digest()))throw new IllegalStateException("workspace.review-tree-changed");
            // Keep only bounded identities across authority reads, never every retained command material.
            return new Captured(tree.digest(),files,List.copyOf(candidates));
        }).toCompletableFuture().join();
        var selected=selectVerification(capture.candidates());
        return resources.withPreparedObservation(binding,WorkspaceExecutionResources.Access.READ,paths->{
            var tree=WorkspaceEvidence.captureTree(paths,resources.artifactRoot(binding),FaultInjector.NONE);
            if(!tree.complete()||!tree.digest().equals(capture.treeDigest()))throw new IllegalStateException("workspace.review-tree-changed");
            Optional<ManagedWorkspaceCommandEvidence.Original> effective=Optional.empty();String kind="";
            if(selected.isPresent()){
                var candidate=selected.orElseThrow().candidate();
                if(!WorkspaceResourceDocuments.digest(readBytes(candidate.material())).equals(candidate.materialDigest()))
                    throw new IllegalStateException("workspace.review-command-material-changed");
                var command=ManagedWorkspaceCommandEvidence.read(candidate.material(),resources,binding);
                if(!command.prepared().digest().equals(candidate.preparedRef())
                        ||!command.prepared().source().turnRef().equals(candidate.turnRef())
                        ||!command.operation().runId().equals(candidate.runId()))
                    throw new IllegalStateException("workspace.review-command-material-changed");
                var changed = capture.files().stream().map(f->f.evidence().path()).toList();
                if (!eligibleCommands(binding, paths, tree.digest(), changed).contains(candidate.material()))
                    throw new IllegalStateException("workspace.review-verification-changed");
                kind=qualified(command,paths,tree.digest(),changed)
                        .orElseThrow(()->new IllegalStateException("workspace.review-verification-changed"));
                effective=Optional.of(command);
            }
            var publicVerification=verification(effective,kind);
            var fields=new LinkedHashMap<String,Object>();fields.put("schema","cfa.session-workspace-review/1");
            fields.put("scope",session.scope());fields.put("sessionId",session.sessionId());fields.put("storeId",plan.storeId().toString());
            fields.put("resourceOperationId",plan.resourceOperationId().toString());fields.put("planDigest",committed.digest());
            fields.put("baseCommit",plan.sourceBaseCommit());fields.put("workspaceDigest",capture.treeDigest());
            fields.put("files",capture.files().stream().map(ManagedSessionWorkspaceService::fileFields).toList());fields.put("verification",publicVerification);
            effective.ifPresent(command->{fields.put("commandOccurrenceDigest",command.operation().occurrenceDigest());
                fields.put("commandMaterialDigest",selected.orElseThrow().candidate().materialDigest());
                fields.put("turnProof",Base64.getEncoder().encodeToString(selected.orElseThrow().turnProof()));});
            byte[] bytes=WorkspaceResourceDocuments.encode(fields,MAX_BYTES);String ref="sha256:"+WorkspaceResourceDocuments.digest(bytes);
            // Save this coherent historical review under W; later delivery still requires its own fresh complete-W check.
            currentAccess.require(session,Action.REVIEW);
            evidence.retainManagedReview(ProductSessionIdentity.alias(session),ref,bytes);
            effective.ifPresent(command->evidence.writeTrustedVerifierSpec(ProductSessionIdentity.alias(session),key(ref),command.spec()));
            return new AppSessionProtocol.SessionWorkspaceReviewResult(session.scope(),session.sessionId(),ref,plan.sourceBaseCommit(),capture.treeDigest(),
                    capture.files().stream().map(f->new AppSessionProtocol.SessionWorkspaceReviewFile(f.evidence().path(),f.evidence().baselineDigest(),
                            f.evidence().currentDigest(),f.additions(),f.deletions(),f.patch())).toList(),wireVerification(publicVerification));
        }).toCompletableFuture().join();
    });}

    private Optional<SelectedVerification> selectVerification(List<VerificationCandidate> candidates){
        for(var candidate:candidates){
            // Authority I/O remains outside W. A read failure or a mismatched identity is never an ineligible candidate.
            var response=turn(candidate.turnRef());var view=response.turn();
            if(!view.turnRef().equals(candidate.turnRef())
                    ||view.binding().executionRef().isEmpty()||!view.binding().executionRef().orElseThrow().id().equals(candidate.runId()))
                throw new IllegalStateException("workspace.review-original-turn-mismatch");
            if(view.progress().state()==TurnView.Progress.State.TERMINAL
                    &&view.progress().termination().filter(t->t.reason()==TurnView.Termination.Reason.COMPLETED).isPresent())
                return Optional.of(new SelectedVerification(candidate,SessionObservationCodec.encode(response).bytes()));
        }
        return Optional.empty();
    }

    CompletionStage<AppSessionProtocol.SessionDeliveryPreviewResult> preview(AppSessionProtocol.SessionDeliveryPreviewParams params){return attempt(()->{
        SessionRef session=SessionRef.of(params.scope(),params.sessionId());currentAccess.require(session,Action.REVIEW);
        var context=context(session,params.reviewRef(),Action.REVIEW);var binding=context.binding();
        var result=resources.withPreparedObservation(binding,WorkspaceExecutionResources.Access.READ,paths->{
            requireCurrentTree(session,params.reviewRef(),binding,context.original(),paths,resources.artifactRoot(binding));
            return context.router().preview(new AppProtocol.GitDeliveryPreviewParams(context.owner().value(),key(params.reviewRef()).value()));
        }).toCompletableFuture().join();
        return project(session,params.reviewRef(),result);
    });}
    CompletionStage<AppSessionProtocol.SessionDeliveryCommitResult> commit(AppSessionProtocol.SessionDeliveryCommitParams params,boolean observe){return attempt(()->{
        SessionRef session=SessionRef.of(params.scope(),params.sessionId());Action action=observe?Action.OBSERVE_DELIVERY:Action.DELIVER;
        currentAccess.require(session,action);var context=context(session,params.reviewRef(),action);
        var request=new AppProtocol.GitDeliveryCommitParams(params.operationId(),context.owner().value(),key(params.reviewRef()).value(),
                params.expectedHeadOid(),params.expectedTreeOid(),params.previewDigest(),params.message());
        return project(session,params.reviewRef(),observe?context.router().reconcile(request):context.router().commit(request));
    });}

    private Context context(SessionRef session,String reviewRef,Action action){
        var committed=original(session);var plan=committed.plan();var owner=ProductSessionIdentity.alias(session);
        var binding=resources.resolveRetained(session).toCompletableFuture().join();
        if(!binding.planDigest().equals("sha256:"+committed.digest()))throw new IllegalStateException("workspace.original-plan-changed");
        var document=reviewDocument(session,reviewRef,committed);
        ProductDeliveryEvidenceSource source=(requestedOwner,evidenceKey)->{
            if(!requestedOwner.equals(owner)||!evidenceKey.equals(key(reviewRef)))throw new IllegalStateException("workspace.review-identity-mismatch");
            currentAccess.require(session,action);
            return Optional.of(deliveryEvidence(reviewDocument(session,reviewRef,committed)));
        };
        var verifier=new ProductTargetVerifier(evidence,targetFactory,source);
        var delivery=new ProductManagedDeliveryService(store,access,requestedOwner->{
            if(!requestedOwner.equals(owner))throw new IllegalStateException("workspace.delivery-session-mismatch");currentAccess.require(session,action);
        },worker,evidence,verifier,source).beforeSourceCommit(()->{
            currentAccess.require(session,Action.DELIVER);
            try{requireCurrentTree(session,reviewRef,binding,committed,WorkspacePaths.open(plan.executionWorkspace()),
                    resources.artifactRoot(binding));}
            catch(IOException failure){throw new IllegalStateException("workspace.review-tree-unavailable",failure);}
        });
        // This request's read-only preview authenticates before W; write and recovery services keep fresh stage reads.
        if(action==Action.REVIEW)delivery.preparePreview(ProductExecutionEnvironment.worktree(plan.executionWorkspace(),owner));
        var router=new ProductGitDeliveryRouter(requestedOwner->{
            if(!requestedOwner.equals(owner))throw new IllegalStateException("workspace.delivery-session-mismatch");currentAccess.require(session,action);
            var current=action==Action.REVIEW?localOriginal(session,committed):original(session);
            if(!current.plan().equals(plan))throw new IllegalStateException("workspace.original-plan-changed");
            return ProductExecutionEnvironment.worktree(plan.executionWorkspace(),owner);
        },source,sourceWorkspace).withManagedDelivery(delivery);
        // Preview inspects Git and the workspace, so it holds the same whole W as commit admission.
        if(action!=Action.OBSERVE_DELIVERY){
            resources.withPreparedObservation(binding,WorkspaceExecutionResources.Access.READ,paths->{
                var tree=WorkspaceEvidence.captureTree(paths,resources.artifactRoot(binding),FaultInjector.NONE);
                if(!tree.complete()||!tree.digest().equals(text(document,"workspaceDigest")))throw new IllegalStateException("workspace.review-tree-changed");
                return null;
            }).toCompletableFuture().join();
        }
        return new Context(owner,router,committed,binding);
    }

    private void requireCurrentTree(SessionRef session,String ref,WorkspaceExecutionResources.Binding binding,
            WorkspaceResourcePreparation.CommittedResourcePlan original,WorkspacePaths paths,Path artifacts){
        resources.requireLocalReady(binding,WorkspaceExecutionResources.Access.READ);
        var document=reviewDocument(session,ref,localOriginal(session,original));var tree=WorkspaceEvidence.captureTree(paths,artifacts,FaultInjector.NONE);
        if(!tree.complete()||!tree.digest().equals(text(document,"workspaceDigest")))throw new IllegalStateException("workspace.review-tree-changed");
        var verification=WorkspaceResourceDocuments.object(document,"verification");
        if(text(verification,"status").equals("VERIFIED")){
            String occurrence=text(document,"commandOccurrenceDigest");
            if(!occurrence.matches("sha256:[a-f0-9]{64}"))throw new IllegalStateException("workspace.review-command-identity-invalid");
            Path path=artifacts.resolve(occurrence.substring(7)).resolve("artifacts/original-command-material.json");
            if(!WorkspaceResourceDocuments.digest(readBytes(path)).equals(text(document,"commandMaterialDigest")))
                throw new IllegalStateException("workspace.review-command-material-changed");
            try{
                var command=ManagedWorkspaceCommandEvidence.read(path,resources,binding);
                var changed=new ArrayList<String>();for(var file:document.get("files"))changed.add(text(file,"path"));
                if(!eligibleCommands(binding,paths,tree.digest(),changed).contains(path)
                        || !qualified(command,paths,tree.digest(),changed).filter(text(verification,"kind")::equals).isPresent()
                        ||!command.spec().originalCommandDigest().equals(text(verification,"commandDigest")))
                    throw new IllegalStateException("workspace.review-verification-changed");
            }catch(IOException failure){throw new IllegalStateException("workspace.review-command-unavailable",failure);}
        }
    }

    private WorkspaceResourcePreparation.CommittedResourcePlan localOriginal(SessionRef session,WorkspaceResourcePreparation.CommittedResourcePlan expected){
        if(!expected.creation().session().equals(session))throw new IllegalStateException("workspace.original-session-mismatch");
        var current=store.readCommittedResourcePlan(ProductSessionIdentity.alias(session),expected.creation());
        if(!current.plan().equals(expected.plan())||!current.digest().equals(expected.digest())
                ||!current.originalPackage().equals(expected.originalPackage()))throw new IllegalStateException("workspace.original-plan-changed");
        return current;
    }

    private JsonNode reviewDocument(SessionRef session,String ref,WorkspaceResourcePreparation.CommittedResourcePlan original){
        byte[] bytes=evidence.managedReview(ProductSessionIdentity.alias(session),ref).orElseThrow(()->new IllegalStateException("workspace.original-review-unavailable"));
        var n=WorkspaceResourceDocuments.read(bytes,MAX_BYTES);var plan=original.plan();
        if(!text(n,"schema").equals("cfa.session-workspace-review/1")||!text(n,"scope").equals(session.scope())||!text(n,"sessionId").equals(session.sessionId())
                ||!text(n,"storeId").equals(plan.storeId().toString())||!text(n,"resourceOperationId").equals(plan.resourceOperationId().toString())
                ||!text(n,"planDigest").equals(original.digest())||!text(n,"baseCommit").equals(plan.sourceBaseCommit()))
            throw new IllegalStateException("workspace.original-review-mismatch");
        return n;
    }
    private static ProductDeliveryEvidenceSource.Evidence deliveryEvidence(JsonNode document){
        var files=new ArrayList<CodeWorkspaceDiffEntry>();for(var f:document.get("files"))files.add(new CodeWorkspaceDiffEntry(text(f,"path"),
                text(f,"baselineDigest"),text(f,"currentDigest"),-1,-1,"","",0,false,CodeWorkspaceDiffEntry.DIFF_UNAVAILABLE,"Patch retained in original Session review"));
        var v=WorkspaceResourceDocuments.object(document,"verification");boolean verified=text(v,"status").equals("VERIFIED");
        return new ProductDeliveryEvidenceSource.Evidence(files,verified&&!files.isEmpty()?Optional.empty():Optional.of("A settled qualified verification covering this current Session review is required"),
                text(v,"kind"),text(v,"commandDigest"),text(document,"workspaceDigest"));
    }
    private List<Path> eligibleCommands(WorkspaceExecutionResources.Binding binding, WorkspacePaths paths,
            String tree, List<String> changed) throws IOException {
        record Success(int order, List<String> scopes) {}
        var successes = new LinkedHashMap<Path, Success>();
        var orders = new HashSet<Integer>();
        var failures = new HashMap<String, Integer>();
        var gitScopes = new HashMap<String, Set<String>>();
        for (Path file : ManagedWorkspaceCommandEvidence.candidates(resources.artifactRoot(binding))) {
            var command = ManagedWorkspaceCommandEvidence.read(file, resources, binding);
            if (!command.prepared().expectedWorkspaceDigest().equals("sha256:" + tree)) continue;
            int order = ManagedWorkspaceCommandEvidence.ordinal(file);
            if (order > 0 && !orders.add(order)) throw new IllegalStateException("workspace.command-order-conflict");
            var op = command.operation();
            var observation = CommandTool.observePrepared(paths, op.artifactDirectory(),
                    op.occurrenceDigest().substring(7), op.preparedRef(), command.spec().originalCommandDigest());
            var candidate = classify(command.spec(), paths);
            if (!candidate.candidate()) continue;
            // Older material could claim paths from a different checkout. Only narrow
            // retained coverage here, never attribute new paths to a past success.
            if (gitScopes.size() >= 8) gitScopes.clear();
            var gitScope = candidate.kind().equals("GIT_DIFF_CHECK")
                    ? gitScopes.computeIfAbsent(command.spec().cwd(), cwd -> currentGitScope(paths, cwd))
                    : null;
            if (observation.writerSettled() && observation.result()
                    .filter(r -> r.outcome() == ToolResult.Outcome.SUCCEEDED).isPresent()) {
                qualified(command, paths, tree, changed, observation, candidate)
                        .filter(q -> gitScope == null || gitScope.containsAll(q.scopes()))
                        .ifPresent(q -> successes.put(file, new Success(order, q.scopes())));
            } else {
                var scopes = gitScope == null ? candidate.scopePaths() : gitScope;
                for (String scope : scopes.isEmpty() ? List.of(".") : scopes)
                    failures.merge(scope, order, Math::max);
            }
        }
        // Candidate directory order is unrelated to execution order. Use the retained command
        // scope, including a project-wide success later contradicted by a failing subproject.
        return successes.entrySet().stream().filter(success -> failures.entrySet().stream().noneMatch(failure ->
                failure.getValue() >= success.getValue().order() && success.getValue().scopes().stream()
                        .anyMatch(scope -> overlaps(scope, failure.getKey())))).map(Map.Entry::getKey).toList();
    }

    private static Set<String> currentGitScope(WorkspacePaths paths, String cwd) {
        try {
            return Set.copyOf(WorkspaceEvidence.checkedGitPaths(paths.root(), paths.existingDirectory(cwd)));
        } catch (IOException | IllegalArgumentException unavailable) {
            return Set.of();
        }
    }

    private static boolean overlaps(String left, String right) {
        return left.equals(".") || right.equals(".") || left.equals(right)
                || left.startsWith(right + "/") || right.startsWith(left + "/");
    }

    private static ProjectBaseline.VerificationCandidate classify(TrustedVerifierSpec spec, WorkspacePaths paths) {
        return ProjectBaseline.classifyVerification("mixed", paths.root(),
                paths.root().resolve(spec.cwd()).normalize(), spec.argv(), spec.mode());
    }

    private record Qualification(String kind, List<String> scopes) {}

    private Optional<String> qualified(ManagedWorkspaceCommandEvidence.Original original,
            WorkspacePaths paths, String tree, List<String> changed) throws IOException {
        var op = original.operation();
        var observed = CommandTool.observePrepared(paths, op.artifactDirectory(), op.occurrenceDigest().substring(7),
                op.preparedRef(), original.spec().originalCommandDigest());
        return qualified(original, paths, tree, changed, observed, classify(original.spec(), paths)).map(Qualification::kind);
    }

    private Optional<Qualification> qualified(ManagedWorkspaceCommandEvidence.Original original, WorkspacePaths paths,
            String tree, List<String> changed, CommandSettlement.PreparedObservation observed,
            ProjectBaseline.VerificationCandidate candidate) {
        if (!original.spec().originalWorkspace().equals(paths.root().toString()))
            throw new IllegalStateException("workspace.verifier-path-mismatch");
        if (!candidate.qualified() || !observed.writerSettled() || observed.result().isEmpty()
                || observed.result().orElseThrow().outcome() != ToolResult.Outcome.SUCCEEDED) return Optional.empty();
        var result = observed.result().orElseThrow();
        if (result.structuredJson().isEmpty()) return Optional.empty();
        var n = WorkspaceResourceDocuments.read(
                result.structuredJson().orElseThrow().getBytes(java.nio.charset.StandardCharsets.UTF_8), MAX_BYTES);
        var verification = WorkspaceResourceDocuments.object(n, "verification");
        var settlement = WorkspaceResourceDocuments.object(n, "settlement");
        if (!WorkspaceResourceDocuments.bool(verification, "accepted")
                || !tree.equals(text(settlement, "workspaceBeforeDigest"))
                || !tree.equals(text(settlement, "workspaceAfterDigest"))
                || !WorkspaceResourceDocuments.bool(settlement, "complete")
                || !original.spec().originalCommandDigest().equals(text(n, "commandDigest"))) return Optional.empty();
        var scopes = verification.get("scopePaths");
        if (scopes == null || !scopes.isArray()) return Optional.empty();
        var pathsInScope = new ArrayList<String>();
        for (var scope : scopes) {
            if (!scope.isString()) return Optional.empty();
            pathsInScope.add(scope.stringValue());
        }
        String kind = text(verification, "kind");
        // Git captures exact checked paths at execution. Other scopes come directly from the frozen invocation.
        if (!candidate.kind().equals(kind) || !kind.equals("GIT_DIFF_CHECK") && !candidate.scopePaths().equals(pathsInScope)
                || !io.github.ohyusu.longo.code.CodeDeliveryEvidence.validationCoversChanges(
                        kind, pathsInScope, Set.copyOf(changed))) return Optional.empty();
        return Optional.of(new Qualification(kind, pathsInScope));
    }
    private TurnResponse turn(TurnRef ref){try(var handle=access.session(ref.sessionRef())){if(!handle.ref().equals(ref.sessionRef()))throw new IllegalStateException("workspace.original-session-mismatch");return handle.turn(ref).toCompletableFuture().join();}}
    private WorkspaceResourcePreparation.CommittedResourcePlan original(SessionRef ref){var value=creation.recover(store,ProductSessionIdentity.alias(ref)).toCompletableFuture().join();if(!value.creation().session().equals(ref))throw new IllegalStateException("workspace.original-session-mismatch");return value;}
    private static Map<String,Object> verification(Optional<ManagedWorkspaceCommandEvidence.Original> original,String kind){
        if(original.isEmpty())return Map.of("status","UNAVAILABLE","kind","","commandDigest","","turnId","","executionId","","preparedCallRef","","reasonCode","workspace.qualified-verification-unavailable");
        var value=original.orElseThrow();return Map.of("status","VERIFIED","kind",kind,"commandDigest",value.spec().originalCommandDigest(),
                "turnId",value.prepared().source().turnRef().turnId(),"executionId",value.operation().runId(),"preparedCallRef",value.prepared().digest(),"reasonCode","");
    }
    private static Map<String,Object> fileFields(ProductGitDeliveryService.ReviewFile f){var e=f.evidence();return Map.of("path",e.path(),"baselineDigest",e.baselineDigest(),"currentDigest",e.currentDigest(),"additions",f.additions(),"deletions",f.deletions(),"patch",f.patch());}
    private static AppSessionProtocol.SessionDeliveryPreviewResult project(SessionRef session,String ref,AppProtocol.GitDeliveryPreviewResult result){
        return new AppSessionProtocol.SessionDeliveryPreviewResult(session.scope(),session.sessionId(),ref,result.outcome(),result.branch(),result.headOid(),
                result.treeOid(),result.previewDigest(),result.suggestedMessage(),result.verificationKind(),result.files(),receipts(session,ref,result.receipt()),
                result.reasonCode(),result.explanation(),result.targetHandoff(),result.targetVerification(),result.deliveryComplete());
    }
    private static AppSessionProtocol.SessionDeliveryCommitResult project(SessionRef session,String ref,AppProtocol.GitDeliveryCommitResult result){
        return new AppSessionProtocol.SessionDeliveryCommitResult(session.scope(),session.sessionId(),ref,result.outcome(),result.operationId(),result.currentHeadOid(),
                receipts(session,ref,result.receipt()),result.reasonCode(),result.explanation(),result.targetHandoff(),result.targetVerification(),result.deliveryComplete());
    }
    private static List<AppSessionProtocol.SessionDeliveryReceipt> receipts(SessionRef session,String ref,List<AppProtocol.GitCommitReceipt> receipts){
        return receipts.stream().map(r->new AppSessionProtocol.SessionDeliveryReceipt(session.scope(),session.sessionId(),ref,r.operationId(),r.commitOid(),
                r.parentOid(),r.treeOid(),r.branch(),r.message(),r.committedAt())).toList();
    }
    private static AppSessionProtocol.SessionWorkspaceVerification wireVerification(Map<String,Object> values){
        return new AppSessionProtocol.SessionWorkspaceVerification(AppSessionProtocol.SessionWorkspaceVerificationStatus.valueOf((String)values.get("status")),
                (String)values.get("kind"),(String)values.get("commandDigest"),(String)values.get("turnId"),(String)values.get("executionId"),
                (String)values.get("preparedCallRef"),(String)values.get("reasonCode"));
    }
    private static byte[] readBytes(Path path){try{return ProductStoreLifecycle.read(path,MAX_BYTES);}catch(IOException failure){throw new IllegalStateException("workspace.original-command-material-unavailable",failure);}}
    private static RunId key(String reviewRef){return RunId.of(reviewRef.substring(7));}
    private static String text(JsonNode n,String key){return WorkspaceResourceDocuments.string(n,key);}
    private static <T> CompletionStage<T> attempt(Supplier<T> task){try{return CompletableFuture.completedFuture(task.get());}catch(RuntimeException failure){return CompletableFuture.failedFuture(failure);}}
    private record Captured(String treeDigest,List<ProductGitDeliveryService.ReviewFile> files,List<VerificationCandidate> candidates){}
    private record VerificationCandidate(Path material,String materialDigest,String preparedRef,TurnRef turnRef,String runId){}
    private record SelectedVerification(VerificationCandidate candidate,byte[] turnProof){}
    private record Context(io.github.ohyusu.longo.harness.session.SessionId owner,ProductGitDeliveryRouter router,
            WorkspaceResourcePreparation.CommittedResourcePlan original,WorkspaceExecutionResources.Binding binding){}
}
