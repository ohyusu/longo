package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.harness.session.SessionId;
import java.nio.file.Path;
import java.util.*;

/** Immutable intent for the original delivery operation. Structural validation grants no execution authority. */
public record WorkspaceResourceDeliveryAuthority(String originalDeliveryOperationId, String deliveryIntentDigest,
        String originalCommitReceiptDigest, SessionId deliverySessionId, String runId, String resourcePlanDigest,
        Path reviewedRepositoryRoot, Path reviewedGitDirectory, Path reviewedWorkspace,
        String reviewedCommitOid, String reviewedTreeOid, String reviewedClosureDigest,
        Path destinationRepositoryRoot, Path destinationGitCommonDirectory, Path destinationWorkspace,
        String destinationRef, String expectedOldOid) {
    public static final int MAX_DOCUMENT_BYTES = 32 * 1024;
    public WorkspaceResourceDeliveryAuthority {
        WorkspaceResourcePlan.plain(originalDeliveryOperationId, 160);
        WorkspaceResourcePlan.digest(deliveryIntentDigest);
        WorkspaceResourcePlan.digest(originalCommitReceiptDigest);
        Objects.requireNonNull(deliverySessionId, "deliverySessionId");
        WorkspaceResourcePlan.plain(runId, 160);
        WorkspaceResourcePlan.digest(resourcePlanDigest);
        reviewedRepositoryRoot = WorkspaceResourcePlan.absolute(reviewedRepositoryRoot);
        reviewedGitDirectory = WorkspaceResourcePlan.absolute(reviewedGitDirectory);
        reviewedWorkspace = WorkspaceResourcePlan.absolute(reviewedWorkspace);
        destinationRepositoryRoot = WorkspaceResourcePlan.absolute(destinationRepositoryRoot);
        destinationGitCommonDirectory = WorkspaceResourcePlan.absolute(destinationGitCommonDirectory);
        destinationWorkspace = WorkspaceResourcePlan.absolute(destinationWorkspace);
        if (!reviewedGitDirectory.equals(reviewedRepositoryRoot.resolve(".git"))
                || !reviewedWorkspace.startsWith(reviewedRepositoryRoot)
                || !destinationWorkspace.startsWith(destinationRepositoryRoot)
                || reviewedRepositoryRoot.startsWith(destinationRepositoryRoot)
                || destinationRepositoryRoot.startsWith(reviewedRepositoryRoot)) throw invalid();
        oid(reviewedCommitOid); oid(reviewedTreeOid); oid(expectedOldOid);
        WorkspaceResourcePlan.digest(reviewedClosureDigest);
        WorkspaceResourcePlan.plain(destinationRef, 1024);
        if (!destinationRef.startsWith("refs/heads/") || destinationRef.length() == 11
                || destinationRef.endsWith("/") || destinationRef.contains("..") || destinationRef.contains("@{")
                || destinationRef.contains("//") || destinationRef.chars().anyMatch(c -> c <= 32 || c == 127
                    || "~^:?*[\\".indexOf(c) >= 0)) throw invalid();
    }

    /** Plan provenance is distinct from this delivery operation's authority. */
    void validateAgainst(WorkspaceResourcePlan plan) {
        Objects.requireNonNull(plan, "plan");
        if (!resourcePlanDigest.equals(WorkspaceResourceDocuments.digest(WorkspaceResourceDocuments.plan(plan)))
                || !reviewedRepositoryRoot.equals(plan.targetRepositoryRoot())
                || !reviewedGitDirectory.equals(plan.targetGitDirectory())
                || !reviewedWorkspace.equals(plan.executionWorkspace())
                || !destinationRepositoryRoot.equals(plan.sourceRepositoryRoot())
                || !destinationGitCommonDirectory.equals(plan.sourceGitCommonDirectory())
                || !destinationWorkspace.equals(plan.sourceRepositoryRoot().resolve(plan.sourceWorkspaceRelative()).normalize())
                || !destinationRef.equals(plan.sourceBaseBranch().orElseThrow(WorkspaceResourceDeliveryAuthority::invalid))
                || !expectedOldOid.equals(plan.sourceBaseCommit()) || plan.sourceDirty()) throw invalid();
        // Borrowed branches have their own delivery Session identity; the original resource owner stays in plan.
    }

    /** Canonical identity of the complete immutable Git commit receipt. */
    public static String commitReceiptDigest(io.github.ohyusu.longo.appserver.protocol.AppProtocol.GitCommitReceipt receipt) {
        return io.github.ohyusu.longo.code.evidence.CodeDigests.sha256(io.github.ohyusu.longo.code.evidence.CodeJson.write(receipt));
    }

    public List<Path> requiredWorkspaces() {
        return List.of(reviewedRepositoryRoot, reviewedGitDirectory, reviewedWorkspace,
                        destinationRepositoryRoot, destinationGitCommonDirectory, destinationWorkspace)
                .stream().distinct().sorted(Comparator.comparing(Path::toString)).toList();
    }

    public byte[] canonicalBytes() {
        var f = new LinkedHashMap<String, Object>();
        f.put("schema", "cfa.product-delivery-authority/1");
        f.put("originalDeliveryOperationId", originalDeliveryOperationId);
        f.put("deliveryIntentDigest", deliveryIntentDigest);
        f.put("originalCommitReceiptDigest", originalCommitReceiptDigest);
        f.put("deliverySessionId", WorkspaceResourceDocuments.text(deliverySessionId.value()));
        f.put("runId", runId); f.put("resourcePlanDigest", resourcePlanDigest);
        f.put("reviewedRepositoryRoot", reviewedRepositoryRoot.toString());
        f.put("reviewedGitDirectory", reviewedGitDirectory.toString()); f.put("reviewedWorkspace", reviewedWorkspace.toString());
        f.put("reviewedCommitOid", reviewedCommitOid); f.put("reviewedTreeOid", reviewedTreeOid);
        f.put("reviewedClosureDigest", reviewedClosureDigest);
        f.put("destinationRepositoryRoot", destinationRepositoryRoot.toString());
        f.put("destinationGitCommonDirectory", destinationGitCommonDirectory.toString());
        f.put("destinationWorkspace", destinationWorkspace.toString());
        f.put("destinationRef", destinationRef); f.put("expectedOldOid", expectedOldOid);
        return WorkspaceResourceDocuments.encode(f, MAX_DOCUMENT_BYTES);
    }
    public String digest() { return WorkspaceResourceDocuments.digest(canonicalBytes()); }
    public static WorkspaceResourceDeliveryAuthority read(byte[] bytes) {
        var n = WorkspaceResourceDocuments.read(bytes, MAX_DOCUMENT_BYTES);
        if (!WorkspaceResourceDocuments.string(n, "schema").equals("cfa.product-delivery-authority/1")) throw invalid();
        var a = new WorkspaceResourceDeliveryAuthority(text(n,"originalDeliveryOperationId"),text(n,"deliveryIntentDigest"),
                text(n,"originalCommitReceiptDigest"),SessionId.of(WorkspaceResourceDocuments.exact(n.get("deliverySessionId"))),
                text(n,"runId"),text(n,"resourcePlanDigest"),path(n,"reviewedRepositoryRoot"),path(n,"reviewedGitDirectory"),
                path(n,"reviewedWorkspace"),text(n,"reviewedCommitOid"),text(n,"reviewedTreeOid"),text(n,"reviewedClosureDigest"),
                path(n,"destinationRepositoryRoot"),path(n,"destinationGitCommonDirectory"),path(n,"destinationWorkspace"),
                text(n,"destinationRef"),text(n,"expectedOldOid"));
        if (!Arrays.equals(bytes,a.canonicalBytes())) throw invalid(); return a;
    }
    private static String text(tools.jackson.databind.JsonNode n,String k) { return WorkspaceResourceDocuments.string(n,k); }
    private static Path path(tools.jackson.databind.JsonNode n,String k) { return Path.of(text(n,k)); }
    private static void oid(String v) { if (v==null || !v.matches("[0-9a-f]{40}")) throw invalid(); }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid original delivery authority"); }
}
