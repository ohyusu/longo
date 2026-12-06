package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.identity.ExactTextEncoding;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.session.file.SessionStorageKey;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Internal immutable plan. Neither construction nor decoding grants resource execution authority. */
record WorkspaceResourcePlan(UUID storeId, int layoutVersion, SessionId ownerSessionId, String ownerKey,
        UUID resourceOperationId, Path sourceRepositoryRoot, Path sourceGitCommonDirectory,
        String sourceWorkspaceRelative, Optional<String> sourceBaseBranch, String sourceBaseCommit,
        boolean sourceDirty, String sourceCapabilityDigest, CheckoutPolicy checkoutPolicySnapshot,
        Path targetRepositoryRoot, Path targetGitDirectory, Path executionWorkspace, String taskRef,
        MaterializationBudget materializationBudget, Instant createdAt) {
    static final int MAX_DOCUMENT_BYTES = 32 * 1024;
    static final String TASK_REF_DIRECTORY = "refs/heads/longo";
    static final String TASK_REF = TASK_REF_DIRECTORY + "/task";
    static final String LAYOUT = "ISOLATED_REPOSITORY";
    static final String SNAPSHOT_SCOPE = "BASE_REACHABLE_HISTORY";

    WorkspaceResourcePlan {
        Objects.requireNonNull(storeId, "storeId");
        if (layoutVersion != 1) throw invalid("Unsupported resource layout version");
        Objects.requireNonNull(ownerSessionId, "ownerSessionId");
        if (!SessionStorageKey.of(ownerSessionId).equals(ownerKey)) throw invalid("Resource owner key mismatch");
        Objects.requireNonNull(resourceOperationId, "resourceOperationId");
        sourceRepositoryRoot = absolute(sourceRepositoryRoot);
        sourceGitCommonDirectory = absolute(sourceGitCommonDirectory);
        sourceWorkspaceRelative = relative(sourceWorkspaceRelative);
        sourceBaseBranch = Objects.requireNonNull(sourceBaseBranch, "sourceBaseBranch");
        sourceBaseBranch.ifPresent(v -> plain(v, 1024));
        if (!sourceBaseCommit.matches("[0-9a-f]{40}")) throw invalid("Unsupported base object identity");
        digest(sourceCapabilityDigest);
        Objects.requireNonNull(checkoutPolicySnapshot, "checkoutPolicySnapshot");
        targetRepositoryRoot = absolute(targetRepositoryRoot);
        targetGitDirectory = absolute(targetGitDirectory);
        executionWorkspace = absolute(executionWorkspace);
        if (!targetGitDirectory.equals(targetRepositoryRoot.resolve(".git"))
                || !executionWorkspace.equals(targetRepositoryRoot.resolve(sourceWorkspaceRelative).normalize()))
            throw invalid("Resource target layout mismatch");
        if (overlaps(sourceRepositoryRoot, targetRepositoryRoot)
                || overlaps(sourceGitCommonDirectory, targetRepositoryRoot))
            throw invalid("Resource target overlaps source authority");
        plain(taskRef, 1024);
        if (!taskRef.equals(TASK_REF)) throw invalid("Unsupported resource task ref");
        Objects.requireNonNull(materializationBudget, "materializationBudget");
        Objects.requireNonNull(createdAt, "createdAt");
        // These bounds precede any UTF-8 serialization or malformed-text expansion.
        ExactTextEncoding.encodeMalformed(ownerSessionId.value(), 4096, 10924);
    }

    /** Rechecks the fixed store-relative placement; a supplied path never authorizes mkdir. */
    void requireLayout(Path canonicalDataDirectory) {
        Path data = absolute(canonicalDataDirectory);
        Path parent = data.getParent();
        if (parent == null) throw invalid("Product data root has no parent");
        Path expected = parent.resolve("managed-workspaces").resolve(storeId.toString())
                .resolve(WorkspaceResourceDocuments.digest(sourceRepositoryRoot.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .resolve(ownerKey);
        if (!targetRepositoryRoot.equals(expected) || overlaps(data, targetRepositoryRoot)
                || overlaps(data, sourceRepositoryRoot) || overlaps(data, sourceGitCommonDirectory))
            throw invalid("Resource plan does not belong to this Product data root");
    }

    static Path absolute(Path path) {
        Objects.requireNonNull(path, "path");
        plain(path.toString(), 4096);
        if (!path.isAbsolute() || !path.equals(path.normalize())) throw invalid("Resource path is not absolute normalized");
        return path;
    }

    private static String relative(String value) {
        plain(value, 4096);
        Path path = Path.of(value);
        if (path.isAbsolute() || (!value.equals(".") && !path.equals(path.normalize())) || path.startsWith("..")
                || value.indexOf('\\') >= 0 || value.isEmpty()) throw invalid("Invalid resource relative workspace");
        return value;
    }

    static String plain(String value, int bound) {
        if (value == null || value.isEmpty()) throw invalid("Missing resource text");
        return ExactTextEncoding.decodePlain(value, bound);
    }

    static String digest(String value) {
        if (value == null || !value.matches("[0-9a-f]{64}")) throw invalid("Invalid resource digest");
        return value;
    }

    private static boolean overlaps(Path a, Path b) { return a.startsWith(b) || b.startsWith(a); }
    private static IllegalArgumentException invalid(String message) { return new IllegalArgumentException(message); }

    record CheckoutPolicy(boolean fileMode, boolean symlinks, AutoCrlf autoCrlf, Eol eol) {
        CheckoutPolicy { Objects.requireNonNull(autoCrlf, "autoCrlf"); Objects.requireNonNull(eol, "eol"); }
    }
    enum AutoCrlf { FALSE, TRUE, INPUT }
    enum Eol { NATIVE, LF, CRLF }

    record MaterializationBudget(long maxPeakBytesPerResource, long maxReservedBytesPerStore,
            long maxObjects, long maxInflatedObjectBytes, long maxWorkerHeapBytes, int maxTreeDepth,
            long maxPaths, long attemptDeadlineMillis, long minFreeBytes, BigDecimal minFreeRatio,
            int maxConcurrentMaterializations) {
        MaterializationBudget {
            if (maxPeakBytesPerResource <= 0 || maxReservedBytesPerStore < maxPeakBytesPerResource
                    || maxObjects <= 0 || maxInflatedObjectBytes <= 0 || maxWorkerHeapBytes <= 0
                    || maxTreeDepth <= 0 || maxPaths <= 0 || attemptDeadlineMillis <= 0 || minFreeBytes <= 0
                    || maxConcurrentMaterializations <= 0) throw invalid("Resource budgets must be finite positive values");
            Objects.requireNonNull(minFreeRatio, "minFreeRatio");
            minFreeRatio = minFreeRatio.stripTrailingZeros();
            if (minFreeRatio.signum() <= 0 || minFreeRatio.compareTo(BigDecimal.ONE) >= 0
                    || minFreeRatio.scale() > 6) throw invalid("Invalid free-volume ratio");
        }
    }
}
