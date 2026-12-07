package io.github.ohyusu.longo.producthost.delivery;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits;
import io.github.ohyusu.longo.appserver.store.GitDeliveryService;
import io.github.ohyusu.longo.appserver.store.TaskBriefStore;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidence;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import io.github.ohyusu.longo.code.evidence.CodeUnifiedPatch;
import io.github.ohyusu.longo.code.execution.GitProcessBoundary;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.evidence.ProductRunEvidenceStore;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Exact Product-owned Git commit handoff for one canonical local workspace.
 *
 * <p>The service never asks the Agent to run Git. It admits only retained
 * {@code COMPLETED} BUILD evidence with current complete verification, proves
 * that every candidate path started at the current HEAD and still matches its
 * Java digest, builds the commit through a temporary index, and compare-and-
 * sets the branch ref. Unrelated local or staged changes remain outside the
 * candidate tree; pre-task changes on a reviewed path are rejected so the
 * commit cannot contain content the user did not review.</p>
 *
 * <p>Commit objects carry non-display Git headers binding operation, Session
 * and run digests. A lost response can therefore be reconciled from reachable
 * repository truth without putting internal ids in the user's commit message.</p>
 */
public final class ProductGitDeliveryService implements GitDeliveryService {
    private static final Duration GIT_TIMEOUT = Duration.ofSeconds(15);
    private static final int MAX_COMMAND_OUTPUT = 2 * 1_024 * 1_024;
    private static final long MAX_HASH_BYTES = 256L * 1_024 * 1_024;
    private static final int MAX_RECONCILE_COMMITS = 256;
    private static final ConcurrentHashMap<Path, ReentrantLock> LOCKS = new ConcurrentHashMap<>();
    private final AppProtocol.GitDeliveryTargetKind targetKind;
    private final Path workspace;
    private final Path repository;
    private final String workspacePrefix;
    private final ProductDeliveryEvidenceSource evidenceSource;
    private final Optional<TaskBriefStore> taskBriefStore;
    private final ReentrantLock lock;
    private final ProductGitHubPullRequestService pullRequests;
    private String deliveryIndexHead = "";
    private Set<RunBinding> deliveryIndex = Set.of();

    /**
     * Exact retained task identity used by the Product inbox delivery projection.
     */
    public record DeliveryRun(SessionId sessionId, RunId runId) {
        public DeliveryRun {
            Objects.requireNonNull(sessionId, "sessionId");
            Objects.requireNonNull(runId, "runId");
        }
    }

    public ProductGitDeliveryService(Path workspace, ProductRunEvidenceStore evidenceStore,
            Optional<TaskBriefStore> taskBriefStore, AppProtocol.GitDeliveryTargetKind targetKind) {
        this(workspace,ProductDeliveryEvidenceSource.local(evidenceStore),taskBriefStore,targetKind);
    }

    public ProductGitDeliveryService(Path workspace, ProductDeliveryEvidenceSource evidenceSource,
            Optional<TaskBriefStore> taskBriefStore, AppProtocol.GitDeliveryTargetKind targetKind) {
        this.targetKind = Objects.requireNonNull(targetKind, "targetKind");
        this.workspace = realDirectory(Objects.requireNonNull(workspace, "workspace"));
        this.evidenceSource = Objects.requireNonNull(evidenceSource, "evidenceSource");
        this.taskBriefStore = Objects.requireNonNull(taskBriefStore, "taskBriefStore");
        GitResult root = rawGit(this.workspace, Map.of(), null, "rev-parse", "--show-toplevel");
        if (!root.success() || root.text().isBlank()) {
            throw new IllegalStateException("Git delivery requires one readable repository");
        }
        this.repository = realDirectory(Path.of(root.text().strip()));
        if (!this.workspace.startsWith(this.repository)) {
            throw new IllegalStateException("Workspace is outside its discovered Git repository");
        }
        GitProcessBoundary.requireNoExecutableFilters(this.repository);
        this.workspacePrefix = slash(this.repository.relativize(this.workspace));
        this.lock = LOCKS.computeIfAbsent(this.repository, ignored -> new ReentrantLock());
        this.pullRequests = new ProductGitHubPullRequestService(this.repository, this::previewPush, this::findRunReceipt,
                this.taskBriefStore);
    }

    /**
     * Returns true only when Git identifies a repository for this workspace.
     */
    public static boolean supported(Path workspace) {
        try {
            Path exact = realDirectory(Objects.requireNonNull(workspace, "workspace"));
            GitResult result = rawGit(exact, Map.of(), null, "rev-parse", "--show-toplevel");
            if (!result.success() || result.text().isBlank()) {
                return false;
            }
            GitProcessBoundary.requireNoExecutableFilters(realDirectory(Path.of(result.text().strip())));
            return true;
        } catch (RuntimeException failure) {
            return false;
        }
    }

    /** Original Session base-to-current review. Caller holds the complete registered workspace W. */
    public record ReviewFile(CodeWorkspaceDiffEntry evidence,String patch,int additions,int deletions) {}
    public List<ReviewFile> reviewFiles(String originalBaseCommit){
        if(!isOid(originalBaseCommit))throw new IllegalArgumentException("Exact original base commit required");
        return locked(()->{
            try {
            rejectRepositoryOperation();
            GitResult tracked=git("diff","--name-only","--no-renames","-z",originalBaseCommit,"--");
            GitResult untracked=git("ls-files","--others","--exclude-standard","-z","--");
            requireSuccess(tracked,"git.review-unavailable","Could not read original-base changes");
            requireSuccess(untracked,"git.review-unavailable","Could not read new files");
            var paths=new java.util.TreeSet<String>();paths.addAll(nulStrings(tracked.bytes()));paths.addAll(nulStrings(untracked.bytes()));
            if(paths.size()>AppProtocolLimits.MAX_GIT_DELIVERY_FILES)throw unavailable("git.review-too-large","Workspace review exceeds its file limit");
            var result=new ArrayList<ReviewFile>();long retained=0;
            for(String repositoryPath:paths){
                if(!workspacePrefix.isEmpty()&&!repositoryPath.startsWith(workspacePrefix+"/"))continue;
                String path=workspacePrefix.isEmpty()?repositoryPath:repositoryPath.substring(workspacePrefix.length()+1);
                Path current=workspace.resolve(path).normalize();
                if(!current.startsWith(workspace)||current.equals(workspace))throw unavailable("git.review-path-invalid","Review path escaped workspace");
                for(Path parent=current;parent!=null&&parent.startsWith(workspace);parent=parent.getParent())
                    if(Files.isSymbolicLink(parent))throw unavailable("git.review-path-kind","Review supports regular files only");
                byte[] before=new byte[0],after=new byte[0];String beforeDigest="absent",afterDigest="absent";
                var original=headEntry(originalBaseCommit,repositoryPath);
                if(original.isPresent()){
                    var entry=original.orElseThrow();
                    if(!entry.type().equals("blob")||!Set.of("100644","100755").contains(entry.mode()))
                        throw unavailable("git.review-path-kind","Review supports regular files only");
                    var content=git("cat-file","blob",entry.oid());requireSuccess(content,"git.review-base-unavailable","Original file content is unavailable");
                    before=content.bytes();beforeDigest=sha256(before);
                }
                if(Files.exists(current,LinkOption.NOFOLLOW_LINKS)){
                    if(!Files.isRegularFile(current,LinkOption.NOFOLLOW_LINKS)||Files.size(current)>MAX_COMMAND_OUTPUT)
                        throw unavailable("git.review-file-too-large","Review file exceeds its byte limit");
                    after=Files.readAllBytes(current);afterDigest=sha256(after);
                }
                if(beforeDigest.equals(afterDigest))throw unavailable("git.review-metadata-only-change","File metadata changes need an explicit review representation");
                String patch="";int additions=-1,deletions=-1;
                if(before.length<=262144&&after.length<=262144){
                    try {
                        var oldLines=CodeUnifiedPatch.lines(io.github.ohyusu.longo.code.workspace.WorkspaceEvidence.strictDisplayText(before));
                        var newLines=CodeUnifiedPatch.lines(io.github.ohyusu.longo.code.workspace.WorkspaceEvidence.strictDisplayText(after));
                        if(oldLines.size()+newLines.size()<=10000){
                            var formatted=CodeUnifiedPatch.between(path,oldLines,newLines,!beforeDigest.equals("absent"),!afterDigest.equals("absent"));
                            if(formatted.isPresent()){
                                var exact=formatted.orElseThrow();
                                patch=exact.text();additions=exact.additions();deletions=exact.deletions();
                            }
                        }
                    }catch(RuntimeException nonText){patch="";}
                }
                retained+=patch.getBytes(StandardCharsets.UTF_8).length;
                if(retained>512*1024)throw unavailable("git.review-patch-too-large","Review patch exceeds its byte limit");
                var evidence=new CodeWorkspaceDiffEntry(path,beforeDigest,afterDigest,-1,-1,"","",0,false,
                        CodeWorkspaceDiffEntry.DIFF_UNAVAILABLE,"Patch is carried in the original Session review material");
                result.add(new ReviewFile(evidence,patch,additions,deletions));
            }
            return List.copyOf(result);
            }catch(IOException unavailable){throw new IllegalStateException("git.review-file-unavailable",unavailable);}
        });
    }

    /**
     * Resolves committed task runs in one bounded, HEAD-cached repository
     * scan. This lets Session summaries survive refresh without persisting a
     * second delivery truth outside Git.
     */
    public Set<DeliveryRun> committedRuns(Set<DeliveryRun> candidates) {
        Set<DeliveryRun> exact = Set.copyOf(Objects.requireNonNull(candidates, "candidates"));
        if (exact.size() > 100) {
            throw new IllegalArgumentException("At most 100 task deliveries may be projected");
        }
        if (exact.isEmpty()) {
            return Set.of();
        }
        return locked(() -> {
            Map<RunBinding, DeliveryRun> requested = new LinkedHashMap<>();
            exact.forEach(candidate -> requested.put(new RunBinding(sha256(candidate.sessionId().value()),
                            sha256(candidate.runId().value())), candidate));
            LinkedHashSet<DeliveryRun> result = new LinkedHashSet<>();
            for (RunBinding binding : committedRunBindings()) {
                DeliveryRun candidate = requested.get(binding);
                if (candidate != null) {
                    result.add(candidate);
                }
            }
            return Set.copyOf(result);
        });
    }

    @Override
    public AppProtocol.GitDeliveryPreviewResult preview(AppProtocol.GitDeliveryPreviewParams params) {
        Objects.requireNonNull(params, "params");
        return locked(() -> previewLocked(params));
    }

    @Override
    public AppProtocol.GitDeliveryCommitResult commit(AppProtocol.GitDeliveryCommitParams params) {
        Objects.requireNonNull(params, "params");
        return locked(() -> commitLocked(params));
    }

    @Override
    public AppProtocol.GitDeliveryCommitResult reconcile(AppProtocol.GitDeliveryCommitParams params) {
        Objects.requireNonNull(params, "params");
        return locked(() -> reconcileLocked(params));
    }

    @Override
    public AppProtocol.GitPushPreviewResult previewPush(AppProtocol.GitPushPreviewParams params) {
        Objects.requireNonNull(params, "params");
        return locked(() -> previewPushLocked(params, null));
    }

    @Override
    public AppProtocol.GitPushResult push(AppProtocol.GitPushParams params) {
        Objects.requireNonNull(params, "params");
        return locked(() -> pushLocked(params));
    }

    @Override
    public AppProtocol.GitPushResult reconcilePush(AppProtocol.GitPushParams params) {
        Objects.requireNonNull(params, "params");
        return locked(() -> reconcilePushLocked(params));
    }

    @Override
    public AppProtocol.GitPullRequestPreviewResult previewPullRequest(AppProtocol.GitPullRequestPreviewParams params) {
        Objects.requireNonNull(params, "params");
        return locked(() -> pullRequests.preview(params));
    }

    @Override
    public AppProtocol.GitPullRequestResult createPullRequest(AppProtocol.GitPullRequestParams params) {
        Objects.requireNonNull(params, "params");
        return locked(() -> pullRequests.create(params));
    }

    @Override
    public AppProtocol.GitPullRequestResult reconcilePullRequest(AppProtocol.GitPullRequestParams params) {
        Objects.requireNonNull(params, "params");
        return locked(() -> pullRequests.reconcile(params));
    }

    private AppProtocol.GitDeliveryPreviewResult previewLocked(AppProtocol.GitDeliveryPreviewParams params) {
        Optional<ProductDeliveryEvidenceSource.Evidence> retained =
                evidenceSource.exact(SessionId.of(params.sessionId()), RunId.of(params.runId()));
        if (retained.isEmpty()) {
            return unavailable(params, "git.run-evidence-missing",
                    "The exact task result is no longer available for Git delivery");
        }
        ProductDeliveryEvidenceSource.Evidence evidence = retained.orElseThrow();
        Optional<AppProtocol.GitCommitReceipt> committed = findRunReceipt(params.sessionId(), params.runId());
        if (committed.isPresent()) {
            return alreadyCommitted(params, committed.orElseThrow());
        }
        Optional<String> inadmissible = evidence.unavailableReason();
        if (inadmissible.isPresent()) {
            return unavailable(params, "git.run-not-deliverable", inadmissible.orElseThrow());
        }
        if (evidence.diffEntries().size() > AppProtocolLimits.MAX_GIT_DELIVERY_FILES) {
            return unavailable(params, "git.too-many-files",
                    "The verified task changed more files than one bounded Git handoff can display");
        }
        try {
            return readyPreview(params, evidence);
        } catch (DeliveryUnavailable unavailable) {
            return unavailable(params, unavailable.reasonCode, unavailable.getMessage());
        }
    }

    private AppProtocol.GitDeliveryPreviewResult readyPreview(AppProtocol.GitDeliveryPreviewParams params,
            ProductDeliveryEvidenceSource.Evidence evidence) {
        rejectRepositoryOperation();
        String branchRef = currentBranchRef();
        if (!branchRef.startsWith("refs/heads/")) {
            throw unavailable("git.branch-unavailable", "Could not identify the current local branch");
        }
        String branch = branchRef.substring("refs/heads/".length());
        String head = requireOid("git.head-unavailable", "Could not identify the current Git HEAD", "rev-parse",
                "--verify", "HEAD^{commit}");
        if (!git("diff", "--name-only", "--diff-filter=U", "-z", "HEAD", "--").bytesEmpty()) {
            throw unavailable("git.conflicts-present", "Resolve Git conflicts before committing this task");
        }

        List<EvidencePath> evidencePaths = evidence
            .diffEntries()
            .stream()
            .sorted(Comparator.comparing(CodeWorkspaceDiffEntry::path))
            .map(this::evidencePath)
            .toList();
        Set<String> expectedRepositoryPaths = new LinkedHashSet<>();
        for (EvidencePath path : evidencePaths) {
            expectedRepositoryPaths.add(path.repositoryPath());
            proveBaseline(head, path);
            proveCurrent(path);
        }
        Set<String> observedChanges = changedRepositoryPaths();
        if (!observedChanges.containsAll(expectedRepositoryPaths)) {
            throw unavailable("git.reviewed-workspace-changes-missing",
                    "The repository no longer contains every path in this exact reviewed task result");
        }

        String tree = candidateTree(head, evidencePaths);
        Set<String> candidatePaths = treeChangedPaths(head, tree);
        if (!candidatePaths.equals(expectedRepositoryPaths)) {
            throw unavailable("git.candidate-tree-mismatch",
                    "The candidate Git tree does not match the exact reviewed path set");
        }
        for (EvidencePath path : evidencePaths) {
            proveCandidate(tree, path);
        }
        String verificationKind = evidence.verificationKind();
        String previewDigest = previewDigest(params, evidence, branch, head, tree, evidencePaths);
        List<AppProtocol.GitDeliveryFile> files = evidencePaths.stream().map(EvidencePath::wire).toList();
        return new AppProtocol.GitDeliveryPreviewResult(AppProtocol.GitDeliveryPreviewOutcome.READY, params.sessionId(),
                params.runId(), branch, head, tree, previewDigest, suggestedMessage(params.sessionId(), files),
                verificationKind, files, List.of(), "", "", targetHandoff(), targetVerification(), false);
    }

    private AppProtocol.GitDeliveryCommitResult commitLocked(AppProtocol.GitDeliveryCommitParams params) {
        Optional<AppProtocol.GitCommitReceipt> exactOperation =
                findOperationReceipt(params.operationId(), params.sessionId(), params.runId());
        if (exactOperation.isPresent()) {
            return committedResult(AppProtocol.GitDeliveryCommitOutcome.ALREADY_COMMITTED, params,
                    exactOperation.orElseThrow());
        }
        if (params.previewDigest().isEmpty()) {
            return knownFailure(AppProtocol.GitDeliveryCommitOutcome.NOT_COMMITTED, params, currentHead(),
                    "git.operation-not-dispatched",
                    "An empty preview digest requires an exact retained commit receipt; no new commit was dispatched");
        }
        AppProtocol.GitDeliveryPreviewResult preview =
                previewLocked(new AppProtocol.GitDeliveryPreviewParams(params.sessionId(), params.runId()));
        if (preview.outcome() == AppProtocol.GitDeliveryPreviewOutcome.ALREADY_COMMITTED) {
            return committedResult(AppProtocol.GitDeliveryCommitOutcome.ALREADY_COMMITTED, params,
                    preview.receipt().get(0));
        }
        if (preview.outcome() != AppProtocol.GitDeliveryPreviewOutcome.READY) {
            return knownFailure(AppProtocol.GitDeliveryCommitOutcome.STALE, params, currentHead(), preview.reasonCode(),
                    preview.explanation());
        }
        if (!preview.headOid().equals(params.expectedHeadOid()) || !preview.treeOid().equals(params.expectedTreeOid())
                || !preview.previewDigest().equals(params.previewDigest())) {
            return knownFailure(AppProtocol.GitDeliveryCommitOutcome.STALE, params, currentHead(), "git.preview-stale",
                    "The repository changed after the commit preview was created");
        }

        String author;
        String committer;
        try {
            author = gitIdentity("GIT_AUTHOR_IDENT");
            committer = gitIdentity("GIT_COMMITTER_IDENT");
        } catch (DeliveryUnavailable unavailable) {
            return knownFailure(AppProtocol.GitDeliveryCommitOutcome.NOT_COMMITTED, params, currentHead(),
                    unavailable.reasonCode, unavailable.getMessage());
        }
        String commitObject = commitObject(params, preview, author, committer);
        GitResult written =
                git(Map.of(), commitObject.getBytes(StandardCharsets.UTF_8), "hash-object", "-t", "commit", "-w",
                        "--stdin");
        if (!written.success() || !isOid(written.text().strip())) {
            return knownFailure(AppProtocol.GitDeliveryCommitOutcome.NOT_COMMITTED, params, currentHead(),
                    "git.commit-object-failed", "Git could not create the commit object");
        }
        String commitOid = written.text().strip();
        String branchRef = "refs/heads/" + preview.branch();
        GitResult updated = git("update-ref", "--no-deref", "-m", "compileflow delivery " + params.operationId(),
                branchRef, commitOid, params.expectedHeadOid());
        if (!updated.success()) {
            Optional<AppProtocol.GitCommitReceipt> reconciled =
                    findOperationReceipt(params.operationId(), params.sessionId(), params.runId());
            if (reconciled.isPresent()) {
                return committedResult(AppProtocol.GitDeliveryCommitOutcome.COMMITTED, params, reconciled.orElseThrow());
            }
            String head = currentHead();
            if (updated.knownFailure() && git("rev-parse", "--verify", branchRef).text().strip().equals(params.expectedHeadOid())) {
                return knownFailure(AppProtocol.GitDeliveryCommitOutcome.NOT_COMMITTED, params, head,
                        "git.ref-update-rejected", "Git rejected the branch update; no commit was applied");
            }
            return knownFailure(AppProtocol.GitDeliveryCommitOutcome.UNKNOWN, params, head, "git.commit-outcome-unknown",
                    "The commit was dispatched, but its exact branch update could not be confirmed");
        }

        synchronizeIndex(branchRef, params.expectedHeadOid(), commitOid);
        AppProtocol.GitCommitReceipt receipt = parseCommit(commitOid)
            .flatMap(commit -> receipt(commit, params.sessionId(), params.runId()))
            .orElseGet(() -> new AppProtocol.GitCommitReceipt(params.operationId(), params.sessionId(), params.runId(),
                    commitOid, params.expectedHeadOid(), params.expectedTreeOid(), preview.branch(), params.message().strip(),
                    committerTimestamp(committer)));
        return committedResult(AppProtocol.GitDeliveryCommitOutcome.COMMITTED, params, receipt);
    }

    private AppProtocol.GitDeliveryCommitResult reconcileLocked(AppProtocol.GitDeliveryCommitParams params) {
        Optional<AppProtocol.GitCommitReceipt> exact =
                findOperationReceipt(params.operationId(), params.sessionId(), params.runId());
        if (exact.isPresent()) {
            return committedResult(AppProtocol.GitDeliveryCommitOutcome.ALREADY_COMMITTED, params, exact.orElseThrow());
        }
        if (params.previewDigest().isEmpty()) {
            return knownFailure(AppProtocol.GitDeliveryCommitOutcome.NOT_COMMITTED, params, currentHead(),
                    "git.operation-not-dispatched",
                    "An empty preview digest requires an exact retained commit receipt; no new commit was dispatched");
        }
        Optional<AppProtocol.GitCommitReceipt> sameRun = findRunReceipt(params.sessionId(), params.runId());
        if (sameRun.isPresent()) {
            return committedResult(AppProtocol.GitDeliveryCommitOutcome.ALREADY_COMMITTED, params, sameRun.orElseThrow());
        }
        String head = currentHead();
        return knownFailure(AppProtocol.GitDeliveryCommitOutcome.UNKNOWN, params, head, "git.commit-outcome-unknown",
                "The exact commit operation is not reachable; the current branch head does not prove non-execution");
    }

    private AppProtocol.GitPushPreviewResult previewPushLocked(AppProtocol.GitPushPreviewParams params,
            AppProtocol.GitPushParams original) {
        Optional<AppProtocol.GitCommitReceipt> committed = findRunReceipt(params.sessionId(), params.runId());
        if (committed.isEmpty()) {
            return pushUnavailable(params, "git.push-commit-missing",
                    "Commit this reviewed task before pushing its branch");
        }
        AppProtocol.GitCommitReceipt commit = committed.orElseThrow();
        String head = currentHead();
        if (!commit.commitOid().equals(head)) {
            return pushUnavailable(params, "git.push-head-moved",
                    "The project branch moved after this task was committed; review the current branch before pushing");
        }
        try {
            PushTarget target = pushTarget(commit.branch());
            if (original != null && (!head.equals(original.expectedLocalOid()) || !matchesPushTarget(target, original))) {
                return pushUnavailable(params, "git.push-target-changed", "The original Push target or commit changed");
            }
            RemoteObservation observation = observeRemote(target);
            if (!observation.available()) {
                return pushUnavailable(params, observation.reasonCode(), observation.explanation());
            }
            String remoteOid = observation.oid();
            if (head.equals(remoteOid)) {
                String previous = original == null ? remoteOid : original.expectedRemoteOid();
                var receipt = pushReceipt(params.sessionId(), params.runId(), target, head, previous);
                return new AppProtocol.GitPushPreviewResult(AppProtocol.GitPushPreviewOutcome.ALREADY_PUSHED,
                        params.sessionId(), params.runId(), target.remote(), target.remoteLocation(), target.branch(),
                        target.remoteRef(), head, remoteOid, "", List.of(receipt), "", "");
            }
            String digest = pushPreviewDigest(params.sessionId(), params.runId(), target, head, remoteOid);
            return new AppProtocol.GitPushPreviewResult(AppProtocol.GitPushPreviewOutcome.READY, params.sessionId(),
                    params.runId(), target.remote(), target.remoteLocation(), target.branch(), target.remoteRef(), head,
                    remoteOid, digest, List.of(), "", "");
        } catch (DeliveryUnavailable unavailable) {
            return pushUnavailable(params, unavailable.reasonCode, unavailable.getMessage());
        }
    }

    private AppProtocol.GitPushResult pushLocked(AppProtocol.GitPushParams params) {
        AppProtocol.GitPushPreviewResult preview =
                previewPushLocked(new AppProtocol.GitPushPreviewParams(params.sessionId(), params.runId()), params);
        if (preview.outcome() == AppProtocol.GitPushPreviewOutcome.ALREADY_PUSHED) {
            return pushed(AppProtocol.GitPushOutcome.ALREADY_PUSHED, params, preview.localOid(),
                    preview.receipt().get(0));
        }
        if (preview.outcome() != AppProtocol.GitPushPreviewOutcome.READY || !preview.previewDigest().equals(params.previewDigest())) {
            String current = preview.outcome() == AppProtocol.GitPushPreviewOutcome.READY ? preview.remoteOid() : "";
            return pushFailure(AppProtocol.GitPushOutcome.STALE, params, current, "git.push-preview-stale",
                    preview.outcome() == AppProtocol.GitPushPreviewOutcome.UNAVAILABLE
                    ? preview.explanation()
                    : "The local or remote branch changed after the Push preview was created");
        }

        PushTarget target = pushTarget(params.branch());
        if (!matchesPushTarget(target, params)) {
            return pushFailure(AppProtocol.GitPushOutcome.STALE, params, params.expectedRemoteOid(),
                    "git.push-target-changed", "The Push target changed after the preview was created");
        }
        // An exact lease also permits forced updates. Only use it for a creation or a proven fast-forward.
        if (!params.expectedRemoteOid().isEmpty()
                && !git("merge-base", "--is-ancestor", params.expectedRemoteOid(), params.expectedLocalOid()).success()) {
            return pushFailure(AppProtocol.GitPushOutcome.NOT_PUSHED, params, params.expectedRemoteOid(),
                    "git.push-not-fast-forward", "The reviewed update cannot be proven to fast-forward the remote branch");
        }
        String lease = "--force-with-lease=" + target.remoteRef() + ":" + params.expectedRemoteOid();
        GitResult dispatched = git("push", "--porcelain", lease, target.endpoint(),
                params.expectedLocalOid() + ":" + target.remoteRef());
        RemoteObservation observed = observeRemote(target);
        if (observed.available() && params.expectedLocalOid().equals(observed.oid())) {
            AppProtocol.GitPushReceipt receipt = pushReceipt(params.sessionId(), params.runId(), target,
                    params.expectedLocalOid(), params.expectedRemoteOid());
            return pushed(AppProtocol.GitPushOutcome.PUSHED, params, observed.oid(), receipt);
        }
        if (!dispatched.started()) {
            return pushFailure(AppProtocol.GitPushOutcome.NOT_PUSHED, params, observed.available() ? observed.oid() : "",
                    "git.push-not-dispatched", "Git could not start the Push; no Push was dispatched");
        }
        if (observed.available() && dispatched.rejectedRef(target.remoteRef())) {
            if (!params.expectedRemoteOid().equals(observed.oid())) {
                return pushFailure(AppProtocol.GitPushOutcome.STALE, params, observed.oid(), "git.push-preview-stale",
                        "The remote branch changed after the Push preview was created");
            }
            return pushFailure(AppProtocol.GitPushOutcome.NOT_PUSHED, params, observed.oid(), "git.push-rejected",
                    "Git rejected the non-force Push; the remote branch was not changed");
        }
        return pushFailure(AppProtocol.GitPushOutcome.UNKNOWN, params, observed.available() ? observed.oid() : "",
                "git.push-outcome-unknown",
                "The Push was dispatched, but the exact remote branch outcome could not be confirmed");
    }

    private AppProtocol.GitPushResult reconcilePushLocked(AppProtocol.GitPushParams params) {
        PushTarget target;
        try {
            target = pushTarget(params.branch());
        } catch (DeliveryUnavailable unavailable) {
            return pushFailure(AppProtocol.GitPushOutcome.UNKNOWN, params, "", "git.push-outcome-unknown",
                    "The configured remote target can no longer be inspected safely");
        }
        if (!matchesPushTarget(target, params)) {
            return pushFailure(AppProtocol.GitPushOutcome.UNKNOWN, params, "", "git.push-target-changed",
                    "The remote target changed after dispatch; inspect the remote before taking another action");
        }
        RemoteObservation observed = observeRemote(target);
        if (!observed.available()) {
            return pushFailure(AppProtocol.GitPushOutcome.UNKNOWN, params, "", "git.push-outcome-unknown",
                    "The remote branch could not be inspected; do not retry the Push automatically");
        }
        if (params.expectedLocalOid().equals(observed.oid())) {
            AppProtocol.GitPushReceipt receipt = pushReceipt(params.sessionId(), params.runId(), target,
                    params.expectedLocalOid(), params.expectedRemoteOid());
            return pushed(AppProtocol.GitPushOutcome.ALREADY_PUSHED, params, observed.oid(), receipt);
        }
        return pushFailure(AppProtocol.GitPushOutcome.UNKNOWN, params, observed.oid(), "git.push-outcome-unknown",
                "The exact Push is not confirmed; the current remote branch does not prove non-execution");
    }

    private PushTarget pushTarget(String branch) {
        requireSafeRemoteConfiguration();
        String remote = optionalGitText("config", "--get", "branch." + branch + ".remote");
        if (remote.isEmpty()) {
            GitResult origin = git("remote", "get-url", "origin");
            if (!origin.success() || origin.text().strip().isEmpty()) {
                throw unavailable("git.push-remote-missing",
                        "Configure an upstream or origin remote before pushing this branch");
            }
            remote = "origin";
        }
        if (".".equals(remote) || unsafe(remote)) {
            throw unavailable("git.push-remote-unsupported", "The configured branch remote is not publishable");
        }
        GitResult remoteUrl = git("remote", "get-url", "--push", remote);
        if (!remoteUrl.success() || remoteUrl.text().strip().isEmpty()) {
            throw unavailable("git.push-remote-missing", "The configured branch remote is unavailable");
        }
        String endpoint = remoteUrl.text().strip();
        String remoteLocation = safeRemoteLocation(endpoint);
        String remoteRef = optionalGitText("config", "--get", "branch." + branch + ".merge");
        if (remoteRef.isEmpty()) {
            remoteRef = "refs/heads/" + branch;
        }
        try {
            // Reuse the protocol's strict branch-ref validation before any
            // remote command is dispatched.
            new AppProtocol.GitPushParams("00000000-0000-4000-8000-000000000000", "s", "r", remote, remoteLocation,
                    branch, remoteRef, "0".repeat(40), "", "0".repeat(64));
        } catch (IllegalArgumentException invalid) {
            throw unavailable("git.push-target-invalid", "The configured upstream branch is not a safe Git ref");
        }
        return new PushTarget(remote, remoteLocation, endpoint, sha256(endpoint), branch, remoteRef);
    }

    private RemoteObservation observeRemote(PushTarget target) {
        GitResult result = git("ls-remote", "--heads", target.endpoint(), target.remoteRef());
        if (!result.success()) {
            return RemoteObservation.unavailable("git.push-remote-unreachable",
                    "The remote branch could not be inspected without interactive authentication");
        }
        String text = result.text().strip();
        if (text.isEmpty()) {
            return RemoteObservation.available("");
        }
        List<String> lines = text.lines().toList();
        if (lines.size() != 1) {
            return RemoteObservation.unavailable("git.push-remote-response-invalid",
                    "The remote returned an ambiguous branch observation");
        }
        String[] fields = lines.get(0).split("\\t", -1);
        if (fields.length != 2 || !isOid(fields[0]) || !target.remoteRef().equals(fields[1])) {
            return RemoteObservation.unavailable("git.push-remote-response-invalid",
                    "The remote returned an invalid branch observation");
        }
        return RemoteObservation.available(fields[0]);
    }

    private String optionalGitText(String... arguments) {
        GitResult result = git(arguments);
        if (!result.success()) {
            return "";
        }
        String value = result.text().strip();
        return value.indexOf('\0') >= 0 || unsafe(value) ? "" : value;
    }

    private void requireSafeRemoteConfiguration() {
        GitResult configured = git("config", "--local", "--includes", "--name-only", "--list");
        if (!configured.success()) {
            throw unavailable("git.push-config-unavailable", "The repository's remote Git configuration is unreadable");
        }
        boolean executable = configured
            .text()
            .lines()
            .map(value -> value.strip().toLowerCase(Locale.ROOT))
            .anyMatch(name -> name.equals("credential.helper")
                    || name.startsWith("credential.") && name.endsWith(".helper") || name.equals("core.sshcommand")
                    || name.startsWith("remote.") && name.endsWith(".proxy")
                    || name.startsWith("url.") && (name.endsWith(".insteadof") || name.endsWith(".pushinsteadof"))
                    || name.equals("http.extraheader") || name.startsWith("http.") && name.endsWith(".extraheader"));
        if (executable) {
            throw unavailable("git.push-config-unsafe",
                    "Repository-local executable or target-rewriting Git configuration is not allowed for Product Push");
        }
    }

    static String safeRemoteLocation(String endpoint) {
        // Git selects an explicit remote helper for scheme:: before parsing SCP syntax.
        if (endpoint.isBlank() || unsafe(endpoint)
                || endpoint.matches("[A-Za-z0-9][A-Za-z0-9+.-]*::.*")) {
            throw unavailable("git.push-remote-unsafe", "The configured Push target is not a safe remote URL");
        }
        try {
            Path local = Path.of(endpoint);
            if (local.isAbsolute()) {
                return slash(local.normalize());
            }
        } catch (RuntimeException ignored) {
            // Continue with network URL validation.
        }
        // URI and SCP syntax are different Git transports. In particular,
        // the colon in ssh:// must never enter the user@host:path branch.
        if (!endpoint.contains("://") && endpoint.matches("(?:[^@/:]+@)?[^/:]+:.+")) {
            int at = endpoint.indexOf('@');
            return at >= 0 ? endpoint.substring(at + 1) : endpoint;
        }
        try {
            URI uri = new URI(endpoint);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            boolean loopbackHttp =
                    "http".equals(scheme)
                    && ("127.0.0.1".equals(uri.getHost()) || "localhost".equalsIgnoreCase(uri.getHost()));
            if (!("https".equals(scheme) || "ssh".equals(scheme) || "file".equals(scheme) || loopbackHttp)
                    || uri.getHost() == null && !"file".equals(scheme)
                    || uri.getUserInfo() != null && uri.getUserInfo().contains(":")) {
                throw unavailable("git.push-remote-unsafe", "The configured Push target uses an unsupported URL");
            }
            URI display = new URI(uri.getScheme(), null, uri.getHost(), uri.getPort(), uri.getPath(), null, null);
            return display.toString();
        } catch (URISyntaxException invalid) {
            throw unavailable("git.push-remote-unsafe", "The configured Push target is not a valid URL");
        }
    }

    private boolean matchesPushTarget(PushTarget target, AppProtocol.GitPushParams params) {
        return target.remote().equals(params.remote()) && target.remoteLocation().equals(params.remoteLocation())
                && target.branch().equals(params.branch()) && target.remoteRef().equals(params.remoteRef())
                && pushPreviewDigest(params.sessionId(), params.runId(), target, params.expectedLocalOid(),
                        params.expectedRemoteOid()).equals(params.previewDigest());
    }

    private String pushPreviewDigest(String sessionId, String runId, PushTarget target, String localOid,
            String remoteOid) {
        MessageDigest digest = sha256Digest();
        for (String value : List.of("compileflow-git-push-v1", sessionId, runId, target.remote(),
                target.endpointDigest(), target.branch(), target.remoteRef(), localOid, remoteOid)) {
            update(digest, value);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private AppProtocol.GitPushReceipt pushReceipt(String sessionId, String runId, PushTarget target, String commitOid,
            String previousRemoteOid) {
        return new AppProtocol.GitPushReceipt(sessionId, runId, target.remote(), target.remoteLocation(),
                target.branch(), target.remoteRef(), commitOid, previousRemoteOid, Instant.now().toString());
    }

    private AppProtocol.GitPushPreviewResult pushUnavailable(AppProtocol.GitPushPreviewParams params, String reasonCode,
            String explanation) {
        return new AppProtocol.GitPushPreviewResult(AppProtocol.GitPushPreviewOutcome.UNAVAILABLE, params.sessionId(),
                params.runId(), "", "", "", "", "", "", "", List.of(), reasonCode, explanation);
    }

    private AppProtocol.GitPushResult pushed(AppProtocol.GitPushOutcome outcome, AppProtocol.GitPushParams params,
            String remoteOid, AppProtocol.GitPushReceipt receipt) {
        return new AppProtocol.GitPushResult(outcome, params.operationId(), params.sessionId(), params.runId(),
                remoteOid, List.of(receipt), "", "");
    }

    private AppProtocol.GitPushResult pushFailure(AppProtocol.GitPushOutcome outcome, AppProtocol.GitPushParams params,
            String remoteOid, String reasonCode, String explanation) {
        return new AppProtocol.GitPushResult(outcome, params.operationId(), params.sessionId(), params.runId(),
                remoteOid, List.of(), reasonCode, explanation);
    }

    private EvidencePath evidencePath(CodeWorkspaceDiffEntry entry) {
        String path = entry.path();
        if (path.isBlank() || path.length() > 4_096 || unsafe(path)) {
            throw unavailable("git.path-not-display-safe", "A changed path is not safe to display or commit");
        }
        Path relative = Path.of(path).normalize();
        if (relative.isAbsolute() || relative.startsWith("..") || !slash(relative).equals(path)) {
            throw unavailable("git.path-invalid", "A changed path is outside the canonical workspace");
        }
        Path target = workspace.resolve(relative).normalize();
        if (!target.startsWith(workspace)) {
            throw unavailable("git.path-invalid", "A changed path is outside the canonical workspace");
        }
        String repositoryPath = workspacePrefix.isEmpty() ? path : workspacePrefix + "/" + path;
        AppProtocol.GitDeliveryFileStatus status = entry.baselineDigest().equals("absent")
                ? AppProtocol.GitDeliveryFileStatus.ADDED
                : entry.currentDigest().equals("absent")
                ? AppProtocol.GitDeliveryFileStatus.DELETED
                : AppProtocol.GitDeliveryFileStatus.MODIFIED;
        return new EvidencePath(entry, target, repositoryPath,
                new AppProtocol.GitDeliveryFile(path, status, entry.additions(), entry.deletions()));
    }

    private void proveBaseline(String head, EvidencePath path) {
        Optional<GitTreeEntry> entry = headEntry(head, path.repositoryPath());
        if (path.evidence().baselineDigest().equals("absent")) {
            if (entry.isPresent()) {
                throw unavailable("git.preexisting-path-change",
                        "A reviewed path already differed from Git HEAD before this task started");
            }
            return;
        }
        GitTreeEntry exact = entry.orElseThrow(() -> unavailable("git.preexisting-path-change",
                "A reviewed path did not start from the current Git HEAD"));
        if (!exact.type().equals("blob") || exact.mode().equals("120000") || exact.mode().equals("160000")) {
            throw unavailable("git.unsupported-path-kind", "Git delivery currently supports regular files only");
        }
        String digest = gitBlobSha256(exact.oid());
        if (!digest.equals(path.evidence().baselineDigest())) {
            throw unavailable("git.preexisting-path-change",
                    "A reviewed path contained changes before this task started");
        }
    }

    private void proveCurrent(EvidencePath path) {
        String expected = path.evidence().currentDigest();
        if (expected.equals("absent")) {
            if (Files.exists(path.target(), LinkOption.NOFOLLOW_LINKS)) {
                throw unavailable("git.workspace-drifted", "A deleted reviewed path has reappeared");
            }
            return;
        }
        if (!Files.isRegularFile(path.target(), LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(path.target())) {
            throw unavailable("git.unsupported-path-kind", "Git delivery currently supports regular files only");
        }
        if (!sha256(path.target()).equals(expected)) {
            throw unavailable("git.workspace-drifted", "A reviewed file changed after task settlement");
        }
    }

    private void proveCandidate(String tree, EvidencePath path) {
        // Git attributes and concurrent workspace writes can change what add
        // stages after proveCurrent. Only the immutable tree is commit authority.
        String expected = path.evidence().currentDigest();
        Optional<GitTreeEntry> candidate = headEntry(tree, path.repositoryPath());
        if (expected.equals("absent") && candidate.isEmpty()) {
            return;
        }
        if (!expected.equals("absent") && candidate.isPresent()) {
            GitTreeEntry entry = candidate.orElseThrow();
            if (entry.type().equals("blob") && (entry.mode().equals("100644") || entry.mode().equals("100755"))
                    && gitBlobSha256(entry.oid()).equals(expected)) {
                return;
            }
        }
        throw unavailable("git.candidate-content-mismatch",
                "The candidate Git tree does not contain the exact reviewed file content");
    }

    private Optional<GitTreeEntry> headEntry(String head, String repositoryPath) {
        GitResult result = git("ls-tree", "-z", head, "--", repositoryPath);
        requireSuccess(result, "git.head-read-failed", "Could not read the current Git tree");
        if (result.bytesEmpty()) {
            return Optional.empty();
        }
        List<String> records = nulStrings(result.bytes());
        if (records.size() != 1) {
            throw unavailable("git.head-read-ambiguous", "Git returned an ambiguous tree entry");
        }
        String record = records.get(0);
        int tab = record.indexOf('\t');
        String[] fields = tab < 0 ? new String[0] : record.substring(0, tab).split(" ");
        if (fields.length != 3 || !record.substring(tab + 1).equals(repositoryPath) || !isOid(fields[2])) {
            throw unavailable("git.head-read-invalid", "Git returned an invalid tree entry");
        }
        return Optional.of(new GitTreeEntry(fields[0], fields[1], fields[2]));
    }

    private Set<String> changedRepositoryPaths() {
        GitResult tracked = git("diff", "--name-only", "--no-renames", "-z", "HEAD", "--");
        GitResult untracked = git("ls-files", "--others", "--exclude-standard", "-z", "--");
        requireSuccess(tracked, "git.status-failed", "Could not inspect tracked repository changes");
        requireSuccess(untracked, "git.status-failed", "Could not inspect untracked repository changes");
        LinkedHashSet<String> result = new LinkedHashSet<>();
        result.addAll(nulStrings(tracked.bytes()));
        result.addAll(nulStrings(untracked.bytes()));
        result.forEach(path -> {
            if (path.isBlank() || unsafe(path)) {
                throw unavailable("git.path-not-display-safe", "A repository path is not safe to display");
            }
        });
        return Set.copyOf(result);
    }

    private String candidateTree(String head, List<EvidencePath> paths) {
        Path directory;
        try {
            directory = Files.createTempDirectory("compileflow-git-preview-");
        } catch (IOException cause) {
            throw unavailable("git.preview-storage-failed", "Could not prepare an isolated Git preview index");
        }
        Path index = directory.resolve("index");
        Map<String, String> environment = Map.of("GIT_INDEX_FILE", index.toString());
        try {
            requireSuccess(git(environment, null, "read-tree", head), "git.preview-index-failed",
                    "Could not initialize the isolated Git preview index");
            List<String> add = new ArrayList<>(List.of("add", "-A", "--"));
            paths.forEach(path -> add.add(path.repositoryPath()));
            requireSuccess(git(environment, null, add.toArray(String[]::new)), "git.preview-stage-failed",
                    "Could not stage the exact reviewed files in the isolated preview index");
            String tree = requireTextGit(environment, "git.preview-tree-failed",
                    "Could not create the candidate Git tree", "write-tree");
            if (!isOid(tree)) {
                throw unavailable("git.preview-tree-invalid", "Git returned an invalid candidate tree identity");
            }
            return tree;
        } finally {
            try {
                Files.deleteIfExists(index);
                Files.deleteIfExists(directory);
            } catch (IOException ignored) {
                // An isolated temporary index carries no Product authority.
            }
        }
    }

    private Set<String> treeChangedPaths(String head, String tree) {
        GitResult result = git("diff-tree", "--no-commit-id", "--name-only", "--no-renames", "-r", "-z", head, tree);
        requireSuccess(result, "git.preview-diff-failed", "Could not inspect the candidate Git tree");
        return Set.copyOf(nulStrings(result.bytes()));
    }

    private String previewDigest(AppProtocol.GitDeliveryPreviewParams params, ProductDeliveryEvidenceSource.Evidence evidence,
            String branch, String head, String tree, List<EvidencePath> paths) {
        MessageDigest digest = sha256Digest();
        update(digest, params.sessionId());
        update(digest, params.runId());
        update(digest, branch);
        update(digest, head);
        update(digest, tree);
        update(digest, evidence.commandDigest());
        update(digest, evidence.workspaceDigest());
        for (EvidencePath path : paths) {
            update(digest, path.evidence().path());
            update(digest, path.evidence().baselineDigest());
            update(digest, path.evidence().currentDigest());
            update(digest, path.evidence().patchDigest());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private String suggestedMessage(String sessionId, List<AppProtocol.GitDeliveryFile> files) {
        Optional<AppProtocol.TaskBriefReadResult> brief = taskBriefStore.map(store -> store.read(sessionId));
        String objective = brief.map(AppProtocol.TaskBriefReadResult::objective).orElse("");
        String firstLine = objective
            .lines()
            .map(String::trim)
            .filter(line -> !line.isEmpty())
            .findFirst()
            .orElse("");
        if (!firstLine.isEmpty()) {
            return firstLine.length() <= 120 ? firstLine : firstLine.substring(0, 119).stripTrailing() + "…";
        }
        String name = Path.of(files.get(0).path()).getFileName().toString();
        return files.size() == 1 ? "Update " + name : "Update " + files.size() + " files including " + name;
    }

    private String commitObject(AppProtocol.GitDeliveryCommitParams params, AppProtocol.GitDeliveryPreviewResult preview,
            String author, String committer) {
        return "tree " + params.expectedTreeOid() + '\n' + "parent " + params.expectedHeadOid() + '\n' + "author "
                + author + '\n' + "committer " + committer + '\n' + "encoding UTF-8\n" + "compileflow-operation "
                + params.operationId() + '\n' + "compileflow-session-sha256 " + sha256(params.sessionId()) + '\n'
                + "compileflow-run-sha256 " + sha256(params.runId()) + '\n' + "compileflow-branch " + preview.branch()
                + "\n\n" + params.message().strip() + '\n';
    }

    private static String committerTimestamp(String identity) {
        int zone=identity.lastIndexOf(' ');int seconds=identity.lastIndexOf(' ',zone-1);
        return Instant.ofEpochSecond(Long.parseLong(identity.substring(seconds+1,zone))).toString();
    }

    private String gitIdentity(String variable) {
        String identity = requireTextGit(Map.of(), "git.identity-missing", "Configure a Git user name and email before committing",
                "var", variable);
        if (identity.indexOf('\n') >= 0 || identity.indexOf('\r') >= 0 || identity.indexOf('\0') >= 0
                || !identity.matches(".+ <[^<>]+> [0-9]+ [+-][0-9]{4}")) {
            throw unavailable("git.identity-invalid", "Git returned an invalid author or committer identity");
        }
        return identity;
    }

    private String currentBranchRef() {
        GitResult result = git("symbolic-ref", "--quiet", "HEAD");
        return result.success() ? result.text().strip() : "";
    }

    /** The native transaction holds HEAD until the index writer has exited, including after Host termination. */
    private void synchronizeIndex(String branchRef, String parent, String commit) {
        Path directory;
        try {
            directory = Files.createTempDirectory("longo-git-index-").toAbsolutePath();
        } catch (IOException unavailable) {
            return; // The source commit is already published.
        }
        Path hook = directory.resolve("reference-transaction");
        Path binding = directory.resolve("original");
        try {
            OwnerPrivateStateFiles.ownerOnlyDirectory(directory);
            String disabledHooks = File.separatorChar == '\\' ? "NUL" : "/dev/null";
            Files.writeString(binding, String.join("\n", branchRef, parent, commit, disabledHooks) + "\n",
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
            // A fixed Product callback in a private directory, scoped to this verify-only Git process.
            Files.writeString(hook, """
                    #!/bin/sh
                    test "$1" = prepared || exit 0
                    {
                        IFS= read -r branch && IFS= read -r parent && IFS= read -r commit && IFS= read -r disabled
                    } < "${0%/*}/original" || exit 1
                    active=$(git -c "core.hooksPath=$disabled" symbolic-ref --quiet HEAD) || exit 1
                    test "$active" = "$branch" || exit 1
                    exec git -c "core.hooksPath=$disabled" read-tree -i -m "$parent" "$commit"
                    """, StandardCharsets.US_ASCII, StandardOpenOption.CREATE_NEW);
            if (!hook.toFile().setExecutable(true, true)) return;
            byte[] verify = ("start\nverify HEAD " + commit + "\nprepare\nabort\n").getBytes(StandardCharsets.US_ASCII);
            git(Map.of(), verify, "-c", "core.hooksPath=" + directory, "update-ref", "--stdin");
        } catch (IOException unavailable) {
            // Index synchronization is best effort after successful ref publication.
        } finally {
            try {
                Files.deleteIfExists(hook);
                Files.deleteIfExists(binding);
                Files.deleteIfExists(directory);
            } catch (IOException ignored) { }
        }
    }

    private Optional<AppProtocol.GitCommitReceipt> findOperationReceipt(String operationId, String sessionId,
            String runId) {
        String head = currentHead();
        Optional<AppProtocol.GitCommitReceipt> current = head.isEmpty() ? Optional.empty()
                : operationReceipt(recentCommits(head), operationId, sessionId, runId);
        if (current.isPresent()) {
            return current;
        }
        // An original may still be published on a local branch after the user checks out another one.
        // Exclude the already inspected ancestry. Never infer a delivery from a dangling object or a remote ref.
        List<String> other = head.isEmpty() ? recentCommits("--branches") : recentCommits("--branches", "--not", head);
        return operationReceipt(other, operationId, sessionId, runId);
    }

    private Optional<AppProtocol.GitCommitReceipt> operationReceipt(List<String> commits, String operationId,
            String sessionId, String runId) {
        String session = sha256(sessionId);
        String run = sha256(runId);
        return commits.stream().map(this::parseCommit).flatMap(Optional::stream)
            .filter(commit -> commit.operationId().equals(operationId)
                    && commit.sessionSha256().equals(session) && commit.runSha256().equals(run))
            .findFirst().flatMap(commit -> receipt(commit, sessionId, runId));
    }

    private Optional<AppProtocol.GitCommitReceipt> findRunReceipt(String sessionId, String runId) {
        String sessionDigest = sha256(sessionId);
        String runDigest = sha256(runId);
        return recentCommits()
            .stream()
            .map(this::parseCommit)
            .flatMap(Optional::stream)
            .filter(commit -> commit.sessionSha256().equals(sessionDigest) && commit.runSha256().equals(runDigest))
            .findFirst()
            .flatMap(commit -> receipt(commit, sessionId, runId));
    }

    private Set<RunBinding> committedRunBindings() {
        String head = currentHead();
        if (head.isEmpty()) {
            return Set.of();
        }
        if (head.equals(deliveryIndexHead)) {
            return deliveryIndex;
        }
        LinkedHashSet<RunBinding> bindings = new LinkedHashSet<>();
        recentCommits(head)
            .stream()
            .map(this::parseCommit)
            .flatMap(Optional::stream)
            .forEach(commit -> bindings.add(new RunBinding(commit.sessionSha256(), commit.runSha256())));
        deliveryIndexHead = head;
        deliveryIndex = Set.copyOf(bindings);
        return deliveryIndex;
    }

    private List<String> recentCommits() {
        String head = currentHead();
        return head.isEmpty() ? List.of() : recentCommits(head);
    }

    private List<String> recentCommits(String... revisions) {
        List<String> args = new ArrayList<>(List.of("rev-list", "--max-count=" + MAX_RECONCILE_COMMITS));
        args.addAll(Arrays.asList(revisions));
        GitResult result = git(args.toArray(String[]::new));
        if (!result.success()) {
            return List.of();
        }
        return result.text().lines().map(String::strip).filter(ProductGitDeliveryService::isOid).toList();
    }

    private Optional<ParsedCommit> parseCommit(String oid) {
        GitResult result = git("cat-file", "-p", oid);
        if (!result.success()) {
            return Optional.empty();
        }
        String value = result.text();
        int separator = value.indexOf("\n\n");
        if (separator < 0) {
            return Optional.empty();
        }
        Map<String, String> headers = new LinkedHashMap<>();
        for (String line : value.substring(0, separator).split("\n")) {
            int space = line.indexOf(' ');
            if (space > 0) {
                headers.putIfAbsent(line.substring(0, space), line.substring(space + 1));
            }
        }
        String tree = headers.getOrDefault("tree", "");
        String parent = headers.getOrDefault("parent", "");
        String operation = headers.getOrDefault("compileflow-operation", "");
        String session = headers.getOrDefault("compileflow-session-sha256", "");
        String run = headers.getOrDefault("compileflow-run-sha256", "");
        String branch = headers.getOrDefault("compileflow-branch", "");
        if (!isOid(tree) || !isOid(parent) || !operation.matches("[a-f0-9-]{36}") || !session.matches("[a-f0-9]{64}")
                || !run.matches("[a-f0-9]{64}") || branch.isBlank() || unsafe(branch)) {
            return Optional.empty();
        }
        return Optional.of(
                new ParsedCommit(oid, tree, parent, operation, session, run, branch,
                        value.substring(separator + 2).strip()));
    }

    private Optional<AppProtocol.GitCommitReceipt> receipt(ParsedCommit commit, String sessionId, String runId) {
        GitResult timestamp = git("show", "-s", "--format=%ct", commit.oid());
        if (!timestamp.success()) {
            return Optional.empty();
        }
        try {
            return Optional.of(
                    new AppProtocol.GitCommitReceipt(commit.operationId(), sessionId, runId, commit.oid(),
                            commit.parent(), commit.tree(), commit.branch(), commit.message(),
                            Instant.ofEpochSecond(Long.parseLong(timestamp.text().strip())).toString()));
        } catch (IllegalArgumentException invalid) {
            return Optional.empty();
        }
    }

    private List<String> commitPaths(String parent, String tree) {
        GitResult result = git("diff-tree", "--no-commit-id", "--name-only", "--no-renames", "-r", "-z", parent, tree);
        return result.success() ? nulStrings(result.bytes()) : List.of();
    }

    private boolean indexSynchronized(String commitOid, List<String> paths) {
        if (paths.isEmpty()) {
            return false;
        }
        List<String> command = new ArrayList<>(List.of("diff", "--cached", "--quiet", commitOid, "--"));
        command.addAll(paths);
        return git(command.toArray(String[]::new)).exitCode() == 0;
    }

    private void rejectRepositoryOperation() {
        for (String ref : List.of("MERGE_HEAD", "CHERRY_PICK_HEAD", "REVERT_HEAD", "REBASE_HEAD")) {
            if (git("rev-parse", "--quiet", "--verify", ref).success()) {
                throw unavailable("git.operation-in-progress",
                        "Finish the current Git merge, rebase, cherry-pick or revert before delivery");
            }
        }
    }

    private String repositoryPath(String workspacePath) {
        return workspacePrefix.isEmpty() ? workspacePath : workspacePrefix + "/" + workspacePath;
    }

    private String currentHead() {
        GitResult result = git("rev-parse", "--verify", "HEAD^{commit}");
        return result.success() && isOid(result.text().strip()) ? result.text().strip() : "";
    }

    private String gitBlobSha256(String oid) {
        GitResult result = git(Map.of(), null, "cat-file", "blob", oid);
        requireSuccess(result, "git.head-blob-failed", "Could not read a reviewed path from Git HEAD");
        return sha256(result.bytes());
    }

    private String sha256(Path path) {
        try (InputStream input = Files.newInputStream(path, StandardOpenOption.READ)) {
            MessageDigest digest = sha256Digest();
            byte[] buffer = new byte[16 * 1_024];
            long bytes = 0;
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read == 0) {
                    continue;
                }
                bytes += read;
                if (bytes > MAX_HASH_BYTES) {
                    throw unavailable("git.file-too-large", "A reviewed file exceeds the Git delivery hash bound");
                }
                digest.update(buffer, 0, read);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException failure) {
            throw unavailable("git.workspace-read-failed", "Could not read one reviewed workspace file");
        }
    }

    private String sha256(String value) {
        return sha256(value.getBytes(StandardCharsets.UTF_8));
    }

    private String sha256(byte[] value) {
        return HexFormat.of().formatHex(sha256Digest().digest(value));
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by Java", impossible);
        }
    }

    private static void update(MessageDigest digest, String value) {
        digest.update(value.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
    }

    private AppProtocol.GitDeliveryPreviewResult unavailable(AppProtocol.GitDeliveryPreviewParams params,
            String reasonCode, String explanation) {
        return new AppProtocol.GitDeliveryPreviewResult(AppProtocol.GitDeliveryPreviewOutcome.UNAVAILABLE,
                params.sessionId(), params.runId(), "", "", "", "", "", "", List.of(), List.of(), reasonCode,
                explanation, targetHandoff(), targetVerification(), false);
    }

    private AppProtocol.GitDeliveryPreviewResult alreadyCommitted(AppProtocol.GitDeliveryPreviewParams params,
            AppProtocol.GitCommitReceipt receipt) {
        return new AppProtocol.GitDeliveryPreviewResult(AppProtocol.GitDeliveryPreviewOutcome.ALREADY_COMMITTED,
                params.sessionId(), params.runId(), "", "", "", "", "", "", List.of(), List.of(receipt), "", "", targetHandoff(), targetVerification(), targetKind == AppProtocol.GitDeliveryTargetKind.LOCAL);
    }

    private AppProtocol.GitDeliveryCommitResult committedResult(AppProtocol.GitDeliveryCommitOutcome outcome,
            AppProtocol.GitDeliveryCommitParams params, AppProtocol.GitCommitReceipt receipt) {
        return new AppProtocol.GitDeliveryCommitResult(outcome, params.operationId(), params.sessionId(), params.runId(),
                currentHead(), List.of(receipt), "", "", targetHandoff(), targetVerification(), targetKind == AppProtocol.GitDeliveryTargetKind.LOCAL);
    }

    private AppProtocol.GitDeliveryCommitResult knownFailure(AppProtocol.GitDeliveryCommitOutcome outcome,
            AppProtocol.GitDeliveryCommitParams params, String currentHead, String reasonCode, String explanation) {
        return new AppProtocol.GitDeliveryCommitResult(outcome, params.operationId(), params.sessionId(), params.runId(),
                currentHead, List.of(), reasonCode, explanation, targetHandoff(), targetVerification(), false);
    }

    private AppProtocol.GitTargetHandoff targetHandoff() {
        return targetKind == AppProtocol.GitDeliveryTargetKind.LOCAL ? AppProtocol.GitTargetHandoff.local()
                : AppProtocol.GitTargetHandoff.managedNotStarted("");
    }

    private AppProtocol.GitTargetVerification targetVerification() {
        return targetKind == AppProtocol.GitDeliveryTargetKind.LOCAL ? AppProtocol.GitTargetVerification.local()
                : AppProtocol.GitTargetVerification.notStarted();
    }

    private String requireOid(String reasonCode, String explanation, String... arguments) {
        String value = requireTextGit(Map.of(), reasonCode, explanation, arguments);
        if (!isOid(value)) {
            throw unavailable(reasonCode, explanation);
        }
        return value;
    }

    private String requireTextGit(Map<String, String> environment, String reasonCode, String explanation,
            String... arguments) {
        GitResult result = git(environment, null, arguments);
        requireSuccess(result, reasonCode, explanation);
        String value = result.text().strip();
        if (value.isEmpty() || value.indexOf('\0') >= 0) {
            throw unavailable(reasonCode, explanation);
        }
        return value;
    }

    private void requireSuccess(GitResult result, String reasonCode, String explanation) {
        if (!result.success()) {
            throw unavailable(reasonCode, explanation);
        }
    }

    private GitResult git(String... arguments) {
        return git(Map.of(), null, arguments);
    }

    private GitResult git(Map<String, String> environment, byte[] input, String... arguments) {
        return rawGit(repository, environment, input, arguments);
    }

    private static GitResult rawGit(Path directory, Map<String, String> environment, byte[] input, String... arguments) {
        List<String> command = new ArrayList<>(arguments.length + 3);
        command.add("git");
        command.add("-C");
        command.add(directory.toString());
        command.addAll(Arrays.asList(arguments));
        Process process = null;
        Set<ProcessHandle> owned = new LinkedHashSet<>();
        GitResult result = GitResult.notStarted("Git command could not start");
        boolean interrupted = false;
        ExecutorService readers = Executors.newFixedThreadPool(3, runnable -> {
            Thread thread = new Thread(runnable, "longo-product-git");
            thread.setDaemon(true);
            return thread;
        });
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            GitProcessBoundary.isolate(builder);
            GitProcessBoundary.applyInternalOverrides(builder, environment);
            if ("merge-base".equals(arguments[0])) {
                // Prove parentage from actual commits, including in checkouts with local history overlays.
                builder.environment().put("GIT_NO_REPLACE_OBJECTS", "1");
                builder.environment().put("GIT_GRAFT_FILE", java.io.File.separatorChar == '\\' ? "NUL" : "/dev/null");
            }
            process = builder.start();
            owned.add(process.toHandle());
            Process running = process;
            Future<Captured> stderr = readers.submit(() -> drain(running.getErrorStream(), MAX_COMMAND_OUTPUT));
            Future<Captured> stdout = readers.submit(() -> drain(running.getInputStream(), MAX_HASH_BYTES));
            Future<?> stdin = readers.submit(() -> {
                try (OutputStream output = running.getOutputStream()) {
                    if (input != null) output.write(input);
                }
                return null;
            });
            if (!awaitGit(process, owned)) {
                result = GitResult.failed("Git command timed out");
            } else {
                Captured capturedOut = stdout.get(1, TimeUnit.SECONDS);
                Captured capturedErr = stderr.get(1, TimeUnit.SECONDS);
                stdin.get(1, TimeUnit.SECONDS);
                result = capturedOut.truncated() || capturedErr.truncated()
                        ? GitResult.failed("Git command output exceeded its byte budget")
                        : new GitResult(process.exitValue(), capturedOut.bytes(), capturedErr.text(), true);
            }
        } catch (InterruptedException failure) {
            interrupted = true;
            result = GitResult.failed("Git command was interrupted");
        } catch (Exception failure) {
            result = process == null ? GitResult.notStarted(failure.getClass().getSimpleName())
                    : GitResult.failed(failure.getClass().getSimpleName());
        } finally {
            try {
                if (process != null && owned.stream().anyMatch(ProcessHandle::isAlive)) {
                    if (result.exitCode() >= 0) {
                        result = result.uncertain("Git command left a running child process");
                    }
                    if (!terminate(process, owned)) {
                        result = result.uncertain("Git process cleanup could not be confirmed");
                    }
                }
            } catch (RuntimeException failure) {
                result = result.uncertain("Git process cleanup could not be confirmed: "
                        + failure.getClass().getSimpleName());
            }
            readers.shutdownNow();
            if (!awaitReaders(readers)) {
                result = result.uncertain("Git stream cleanup could not be confirmed");
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        return result;
    }

    private static boolean awaitGit(Process process, Set<ProcessHandle> owned) throws InterruptedException {
        long deadline = System.nanoTime() + GIT_TIMEOUT.toNanos();
        while (true) {
            rememberDescendants(owned);
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                return false;
            }
            if (process.waitFor(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(50)), TimeUnit.NANOSECONDS)) {
                return true;
            }
        }
    }

    private static void rememberDescendants(Set<ProcessHandle> owned) {
        for (ProcessHandle handle : List.copyOf(owned)) {
            owned.addAll(handle.descendants().toList());
        }
    }

    private static Captured drain(InputStream input, long maximum) throws IOException {
        ByteArrayOutputStream retained = new ByteArrayOutputStream((int) Math.min(maximum, 64 * 1_024));
        byte[] buffer = new byte[16 * 1_024];
        long observed = 0;
        int read;
        try (input) {
            while ((read = input.read(buffer)) >= 0) {
                if (read == 0) {
                    continue;
                }
                observed += read;
                int remaining = (int) Math.min(Integer.MAX_VALUE, maximum - retained.size());
                if (remaining > 0) {
                    retained.write(buffer, 0, Math.min(read, remaining));
                }
            }
        }
        return new Captured(retained.toByteArray(), observed > maximum);
    }

    private static boolean terminate(Process process, Set<ProcessHandle> owned) {
        boolean interrupted = Thread.interrupted();
        try {
            rememberDescendants(owned);
            owned.forEach(ProcessHandle::destroy);
            try {
                process.waitFor(200, TimeUnit.MILLISECONDS);
            } catch (InterruptedException failure) {
                interrupted = true;
            }
            // Keep the original handles: descendants can outlive and be reparented away from Git.
            rememberDescendants(owned);
            owned.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            for (ProcessHandle handle : owned) {
                while (handle.isAlive()) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        return false;
                    }
                    try {
                        handle.onExit().get(remaining, TimeUnit.NANOSECONDS);
                    } catch (InterruptedException failure) {
                        interrupted = true;
                    } catch (Exception failure) {
                        return false;
                    }
                }
            }
            return true;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static boolean awaitReaders(ExecutorService readers) {
        boolean interrupted = Thread.interrupted();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        try {
            while (!readers.isTerminated()) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return false;
                }
                try {
                    return readers.awaitTermination(remaining, TimeUnit.NANOSECONDS);
                } catch (InterruptedException failure) {
                    interrupted = true;
                }
            }
            return true;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static List<String> nulStrings(byte[] bytes) {
        List<String> values = new ArrayList<>();
        int start = 0;
        for (int index = 0; index < bytes.length; index++) {
            if (bytes[index] != 0) {
                continue;
            }
            values.add(utf8(bytes, start, index));
            start = index + 1;
        }
        if (start != bytes.length) {
            throw unavailable("git.output-invalid", "Git returned a non-terminated path list");
        }
        return values;
    }

    private static String utf8(byte[] bytes, int start, int end) {
        String value = new String(bytes, start, end - start, StandardCharsets.UTF_8);
        if (!Arrays.equals(value.getBytes(StandardCharsets.UTF_8), Arrays.copyOfRange(bytes, start, end))) {
            throw unavailable("git.path-encoding-unsupported", "A Git path is not valid UTF-8");
        }
        return value;
    }

    private static boolean unsafe(String value) {
        return value
            .codePoints()
            .anyMatch(codePoint -> Character.isISOControl(codePoint) || Character.getType(codePoint) == Character.FORMAT
                    || Character.getType(codePoint) == Character.LINE_SEPARATOR
                    || Character.getType(codePoint) == Character.PARAGRAPH_SEPARATOR);
    }

    private static boolean isOid(String value) {
        return value.matches("(?:[a-f0-9]{40}|[a-f0-9]{64})");
    }

    private static Path realDirectory(Path path) {
        try {
            Path value = path.toRealPath();
            if (!Files.isDirectory(value, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("Expected one canonical directory");
            }
            return value;
        } catch (IOException failure) {
            throw new IllegalStateException("Could not resolve canonical directory", failure);
        }
    }

    private static String slash(Path path) {
        return path.toString().replace('\\', '/');
    }

    private <T> T locked(Supplier<T> action) {
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    private static DeliveryUnavailable unavailable(String reasonCode, String explanation) {
        return new DeliveryUnavailable(reasonCode, explanation);
    }

    private record EvidencePath(CodeWorkspaceDiffEntry evidence, Path target, String repositoryPath,
            AppProtocol.GitDeliveryFile wire) {}

    private record GitTreeEntry(String mode, String type, String oid) {}

    private record ParsedCommit(String oid, String tree, String parent, String operationId, String sessionSha256,
            String runSha256, String branch, String message) {}

    private record RunBinding(String sessionSha256, String runSha256) {}

    private record PushTarget(String remote, String remoteLocation, String endpoint, String endpointDigest,
            String branch, String remoteRef) {}

    private record RemoteObservation(boolean available, String oid, String reasonCode, String explanation) {
        private static RemoteObservation available(String oid) {
            return new RemoteObservation(true, oid, "", "");
        }

        private static RemoteObservation unavailable(String reasonCode, String explanation) {
            return new RemoteObservation(false, "", reasonCode, explanation);
        }
    }

    private record Captured(byte[] bytes, boolean truncated) {
        private String text() {
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private record GitResult(int exitCode, byte[] bytes, String stderr, boolean started) {
        private static GitResult failed(String stderr) {
            return new GitResult(-1, new byte[0], stderr, true);
        }

        private static GitResult notStarted(String stderr) {
            return new GitResult(-1, new byte[0], stderr, false);
        }

        private GitResult uncertain(String reason) {
            return new GitResult(-1, new byte[0], (exitCode < 0 ? stderr + "; " : "") + reason, started);
        }

        private boolean knownFailure() {
            return !started || exitCode > 0;
        }

        private boolean rejectedRef(String remoteRef) {
            if (!knownFailure() || !started) {
                return false;
            }
            return text().lines().anyMatch(line -> {
                String[] fields = line.split("\t", -1);
                return fields.length == 3 && fields[0].equals("!") && fields[1].endsWith(":" + remoteRef)
                        && (fields[2].startsWith("[rejected]") || fields[2].startsWith("[remote rejected]"));
            });
        }

        private boolean success() {
            return exitCode == 0;
        }

        private String text() {
            return new String(bytes, StandardCharsets.UTF_8);
        }

        private boolean bytesEmpty() {
            return bytes.length == 0;
        }
    }

    private static final class DeliveryUnavailable extends RuntimeException {
        private final String reasonCode;

        private DeliveryUnavailable(String reasonCode, String explanation) {
            super(explanation);
            this.reasonCode = reasonCode;
        }
    }
}
