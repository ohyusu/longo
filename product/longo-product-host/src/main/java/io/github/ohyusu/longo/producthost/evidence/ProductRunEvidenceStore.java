package io.github.ohyusu.longo.producthost.evidence;

import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import java.math.BigDecimal;
import java.util.HashSet;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.forceDirectory;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.ownerOnlyFile;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.privateDirectory;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.prospectiveRealPath;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.requirePrivateRegularFile;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.appserver.runtime.CodeApprovalReceipt;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidence;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidencePage;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunDiffPage;
import io.github.ohyusu.longo.code.evidence.CodeArtifactPage;
import io.github.ohyusu.longo.code.evidence.CodeDeliveryRecoveryState;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import io.github.ohyusu.longo.api.identity.ExactTextDigests;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.UUID;

/**
 * Owner-private, atomic terminal Product evidence independent of Browser state.
 */
public final class ProductRunEvidenceStore {
    private static final int RUN_EVIDENCE_SCHEMA_VERSION = 2;
    private static final int APPROVAL_RECEIPT_SCHEMA_VERSION = 1;
    private static final int MAX_RECORD_BYTES = 16 * 1_024 * 1_024;
    private static final Comparator<CodeSessionRunEvidence> RECORD_ORDER =
            Comparator
        .comparingLong(CodeSessionRunEvidence::sessionVersion)
        .thenComparing(item -> item.runId().value());
    private static final int MAX_ARTIFACTS_PER_RUN = 512;
    private static final int MAX_APPROVAL_RECEIPTS_PER_RUN = 1_024;
    private static final long MAX_ARTIFACT_BYTES = 16L * 1_024 * 1_024;
    private static final long MAX_ARTIFACT_BYTES_PER_RUN = 256L * 1_024 * 1_024;
    private static final int ARTIFACT_COPY_PAGE_BYTES = 64 * 1_024;
    private static final Set<String> ARTIFACT_FIELDS =
            Set.of("uri", "stream", "toolCallId", "digest", "sizeBytes", "truncated");
    private static final Set<String> ROOT_FIELDS = Set.of("schemaVersion", "workspace", "sessionId", "sessionVersion",
            "runId", "occurredAt", "terminalType", "data", "diffEntries");
    private static final Set<String> DIFF_FIELDS = Set.of("path", "baselineDigest", "currentDigest", "additions",
            "deletions", "patchUri", "patchDigest", "patchBytes", "patchAvailable", "unavailableReasonCode",
            "unavailableReason");
    private static final Set<String> APPROVAL_RECEIPT_FIELDS = Set.of("schemaVersion", "workspace", "sessionId", "runId",
            "turnId", "toolCallId", "approvalId", "toolName", "argumentsSha256", "effectKind", "policy",
            "requestExpiresAt", "outcome", "actor", "reason", "decidedAt", "scope", "automatic", "grantScopeId",
            "grantKind");
    private static final JsonFactory JSON = JsonFactory
        .builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .streamReadConstraints(StreamReadConstraints
            .builder()
            .maxNestingDepth(12)
            .maxDocumentLength(MAX_RECORD_BYTES)
            .maxTokenCount(300_000)
            .maxNumberLength(24)
            .maxStringLength(524_288)
            .maxNameLength(4_096)
            .build())
        .build();
    private static final ObjectMapper MAPPER = JsonMapper.builder(JSON).build();
    private final String workspace;
    private final Path records;
    private final Path artifacts;
    private final Path approvalReceipts;
    private final Path lockFile;
    private final Path trustedVerifiers;
    private final Path deliveryOperations;
    private final Path managedReviews;

    public ProductRunEvidenceStore(Path stateDirectory, Path workspacePath) {
        Objects.requireNonNull(stateDirectory, "stateDirectory");
        Objects.requireNonNull(workspacePath, "workspacePath");
        try {
            Path canonicalWorkspace = workspacePath.toRealPath();
            workspace = canonicalWorkspace.toString();
            Path requestedRoot = prospectiveRealPath(stateDirectory);
            if (requestedRoot.startsWith(canonicalWorkspace)) {
                throw failure("Run evidence must remain outside the workspace", null);
            }
            Path root = privateDirectory(requestedRoot, "Longo state");
            // The directory versions the storage layout; each retained document has its own schema.
            Path evidenceRoot = privateDirectory(root.resolve("run-evidence-v1"), "Run evidence");
            Path workspaceRoot = privateDirectory(evidenceRoot.resolve(sha256(workspace)), "Workspace run evidence");
            records = privateDirectory(workspaceRoot.resolve("records"), "Run evidence records");
            artifacts = privateDirectory(workspaceRoot.resolve("artifacts"), "Run evidence artifacts");
            approvalReceipts = privateDirectory(workspaceRoot.resolve("approval-receipts"), "Approval receipts");
            lockFile = workspaceRoot.resolve("evidence.lock");
            trustedVerifiers = privateDirectory(workspaceRoot.resolve("trusted-verifiers"), "Trusted verifiers");
            deliveryOperations = privateDirectory(workspaceRoot.resolve("delivery-operations"), "Delivery operations");
            managedReviews = privateDirectory(workspaceRoot.resolve("managed-reviews"), "Managed workspace reviews");
        } catch (IOException cause) {
            throw failure("Could not initialize run evidence", cause);
        }
    }

    /** Content-addressed original Session review; separate from Local Runtime terminal records. */
    public void retainManagedReview(SessionId storageOwner,String reviewRef,byte[] canonicalReview){
        Objects.requireNonNull(storageOwner);Objects.requireNonNull(canonicalReview);
        if(!reviewRef.equals("sha256:"+io.github.ohyusu.longo.code.evidence.CodeDigests.sha256(canonicalReview))||canonicalReview.length>4*1024*1024)
            throw new IllegalArgumentException("Invalid Managed review identity");
        withLock(()->{
            Path path=managedReviewPath(storageOwner,reviewRef);
            if(Files.exists(path,LinkOption.NOFOLLOW_LINKS)){
                requirePrivateRegularFile(path,"Original Managed review");
                if(!java.util.Arrays.equals(Files.readAllBytes(path),canonicalReview))throw failure("Original review changed",null);
            }else OwnerPrivateStateFiles.atomicReplace(path,"Original Managed review",out->out.write(canonicalReview));
            return null;
        });
    }
    public Optional<byte[]> managedReview(SessionId storageOwner,String reviewRef){
        return withLock(()->{
            Path path=managedReviewPath(storageOwner,reviewRef);
            if(!Files.exists(path,LinkOption.NOFOLLOW_LINKS))return Optional.empty();
            requirePrivateRegularFile(path,"Original Managed review");
            if(Files.size(path)>4*1024*1024)throw failure("Original review exceeds bound",null);
            byte[] bytes=Files.readAllBytes(path);
            if(!reviewRef.equals("sha256:"+io.github.ohyusu.longo.code.evidence.CodeDigests.sha256(bytes)))throw failure("Original review digest differs",null);
            return Optional.of(bytes);
        });
    }
    private Path managedReviewPath(SessionId owner,String ref){
        if(!ref.matches("sha256:[a-f0-9]{64}"))throw new IllegalArgumentException("Invalid review reference");
        return managedReviews.resolve(sha256(owner.value())+"-"+ref.substring(7)+".json");
    }

    /** Private execution material, never addressable by readArtifact or public evidence export. */
    public void writeTrustedVerifierSpec(SessionId session, RunId run,
            io.github.ohyusu.longo.code.execution.TrustedVerifierSpec spec) {
        Objects.requireNonNull(session); Objects.requireNonNull(run); Objects.requireNonNull(spec);
        withLock(() -> {
            Path target = trustedVerifiers.resolve(sha256(session.value()) + "-" + sha256(run.value()) + ".json");
            byte[] bytes=spec.canonicalBytes();
            if(Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                requirePrivateRegularFile(target,"Trusted verifier");
                if(!java.util.Arrays.equals(Files.readAllBytes(target),bytes)) throw failure("Original verifier specification changed",null);
            } else OwnerPrivateStateFiles.atomicReplace(target,"Trusted verifier", out -> out.write(bytes));
            return null;
        });
    }

    public Optional<io.github.ohyusu.longo.code.execution.TrustedVerifierSpec> trustedVerifierSpec(SessionId session, RunId run) {
        return withLock(() -> {
            Path target=trustedVerifiers.resolve(sha256(session.value())+"-"+sha256(run.value())+".json");
            if(!Files.exists(target,LinkOption.NOFOLLOW_LINKS))return Optional.empty();
            requirePrivateRegularFile(target,"Trusted verifier");
            if(Files.size(target)>io.github.ohyusu.longo.code.execution.TrustedVerifierSpec.MAX_BYTES)
                throw failure("Trusted verifier exceeds bound",null);
            return Optional.of(io.github.ohyusu.longo.code.execution.TrustedVerifierSpec.read(Files.readAllBytes(target)));
        });
    }

    /** Original delivery operation storage; names carry only digests and are outside ordinary evidence artifacts. */
    public Path deliveryOperationDirectory(SessionId session, RunId run, String operationId) {
        Objects.requireNonNull(session);Objects.requireNonNull(run);Objects.requireNonNull(operationId);
        if(operationId.isBlank()||operationId.length()>160)throw new IllegalArgumentException("Invalid delivery operation");
        return withLock(() -> privateDirectory(deliveryOperations.resolve(deliveryOperationDigest(session, run, operationId)),
                "Original delivery operation"));
    }

    public void write(CodeSessionRunEvidence evidence) {
        write(evidence, null);
    }

    public void writeApprovalReceipt(CodeApprovalReceipt receipt) {
        CodeApprovalReceipt exact = Objects.requireNonNull(receipt, "receipt");
        if (exact.sessionId().isEmpty()) {
            return;
        }
        withLock(() -> {
            Path target = approvalReceiptFile(exact);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                CodeApprovalReceipt existing = readApprovalReceipt(target);
                if (existing.equals(exact)) {
                    return null;
                }
                throw failure("Approval receipt identity conflicts with persisted state", null);
            }
            writeApprovalReceiptLocked(exact, target);
            return null;
        });
    }

    /**
     * Removes all authoritative run records and approval receipts for one Session.
     */
    public void deleteSession(SessionId sessionId) {
        SessionId exact = Objects.requireNonNull(sessionId, "sessionId");
        withLock(() -> {
            String prefix = sha256(exact.value()) + "-";
            // Delete sidecars first. Until the last unlink the original record remains the durable
            // retry inventory. Writers and other Session removals use this same workspace lock.
            var exclusive = new java.util.HashSet<String>();
            try (var owned = Files.newDirectoryStream(records, prefix + "*.json")) {
                for (Path path : owned) exclusive.addAll(artifactClaims(readRecord(path)).keySet());
            }
            if (!exclusive.isEmpty()) {
                try (var others = Files.newDirectoryStream(records, "*.json")) {
                    for (Path path : others) {
                        if (!path.getFileName().toString().startsWith(prefix)) {
                            exclusive.removeAll(artifactClaims(readRecord(path)).keySet());
                            if (exclusive.isEmpty()) break;
                        }
                    }
                }
                for (String uri : exclusive) Files.deleteIfExists(artifactFile(uri));
                forceDirectory(artifacts);
            }
            deleteMatching(trustedVerifiers, prefix + "*.json", "Trusted verifier");
            deleteMatching(records, prefix + "*.json", "Run evidence");
            deleteMatching(approvalReceipts, prefix + "*.json", "Approval receipt");
            return null;
        });
    }

    private static void deleteMatching(Path directory, String glob, String label) {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory, glob)) {
            for (Path path : stream) {
                requirePrivateRegularFile(path, label);
                Files.delete(path);
            }
            forceDirectory(directory);
        } catch (IOException cause) {
            throw failure("Could not delete retained " + label, cause);
        }
    }

    public void write(CodeSessionRunEvidence evidence, ArtifactSource artifactSource) {
        CodeSessionRunEvidence exact = fitArtifacts(Objects.requireNonNull(evidence, "evidence"));
        if (exact.terminalType() != terminalType(exact.data())) {
            throw failure("Run evidence terminal type disagrees with Runtime termination", null);
        }
        withLock(() -> {
            Path target = recordFile(exact.sessionId(), exact.runId());
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                CodeSessionRunEvidence existing = readRecord(target);
                if (sameEvidence(existing, exact)) {
                    return null;
                }
                throw failure("Run evidence identity conflicts with persisted state", null);
            }
            // Validate every deterministic record/claim bound before publishing
            // any artifact. A failed source or crash can still leave unreferenced
            // content, but an invalid record must not do so predictably.
            byte[] payload = recordPayload(exact);
            retainArtifacts(exact, artifactSource);
            writeLocked(exact, payload);
            return null;
        });
    }

    public CodeArtifactPage readArtifact(String uri, String expectedDigest, long expectedBytes, long offset,
            int maxBytes) {
        ArtifactClaim claim = new ArtifactClaim(uri, "diff", "", expectedDigest, expectedBytes, false);
        if (offset < 0 || offset > expectedBytes || maxBytes < 1 || maxBytes > 1_048_576) {
            throw new IllegalArgumentException("Invalid run-artifact page request");
        }
        return withLock(() -> readArtifactLocked(claim, offset, maxBytes));
    }

    public CodeSessionRunDiffPage diff(SessionId sessionId, long sessionVersion, RunId runId, int cursor,
            int maxEntries) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(runId, "runId");
        if (sessionVersion < 1 || cursor < 0 || maxEntries < 1 || maxEntries > 256) {
            throw new IllegalArgumentException("Invalid Session run Diff request");
        }
        return withLock(() -> {
            Path target = recordFile(sessionId, runId);
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            CodeSessionRunEvidence evidence = readRecord(target);
            if (!evidence.sessionId().equals(sessionId) || evidence.sessionVersion() != sessionVersion
                    || !evidence.runId().equals(runId)) {
                throw failure("Session run Diff identity conflicts with persisted evidence", null);
            }
            List<CodeWorkspaceDiffEntry> all = evidence.diffEntries();
            if (cursor > all.size()) {
                throw new IllegalArgumentException("Session run Diff cursor exceeds its terminal result");
            }
            int end = Math.min(all.size(), Math.addExact(cursor, maxEntries));
            boolean truncated = booleanData(evidence.data(), "changeEvidenceTruncated");
            return new CodeSessionRunDiffPage(sessionId, sessionVersion, runId, cursor, all.subList(cursor, end),
                    end < all.size() ? end : -1, all.size(), truncated);
        });
    }

    /**
     * Returns one immutable exact-run record for Product-owned reference resolution.
     */
    public Optional<CodeSessionRunEvidence> exactRun(SessionId sessionId, RunId runId) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(runId, "runId");
        return withLock(() -> {
            Path target = recordFile(sessionId, runId);
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                return Optional.empty();
            }
            CodeSessionRunEvidence evidence = readRecord(target);
            if (!evidence.sessionId().equals(sessionId) || !evidence.runId().equals(runId)) {
                throw failure("Run evidence identity conflicts with persisted evidence", null);
            }
            return Optional.of(evidence);
        });
    }

    /**
     * Proves that one outstanding change checkpoint is the exact latest
     * Runtime-completed BUILD result for a Session. Missing or failed
     * verification is Product review debt, not an interrupted delivery: the
     * operator may continue the same task and establish current verification
     * in a later turn. Only a non-terminal Runtime or incomplete change
     * evidence requires the explicit recovery path.
     */
    public boolean matchesContinuableDelivery(SessionId sessionId, long snapshotVersion,
            CodeDeliveryRecoveryState state) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(state, "state");
        CodeSessionRunEvidence evidence = latestBySession(Map.of(sessionId, snapshotVersion)).get(sessionId);
        if (evidence == null || evidence.terminalType() != CodeSessionRunEvidence.TerminalType.COMPLETED
                || !"COMPLETED".equals(evidence.data().get("runtimeTermination")) || !continuableStatus(evidence.data())
                || !Boolean.FALSE.equals(evidence.data().get("changeEvidenceTruncated"))) {
            return false;
        }
        Map<String, String> baselines = new LinkedHashMap<>();
        Map<String, String> currents = new LinkedHashMap<>();
        for (CodeWorkspaceDiffEntry entry : evidence.diffEntries()) {
            baselines.put(entry.path(), entry.baselineDigest());
            currents.put(entry.path(), entry.currentDigest());
        }
        return Map.copyOf(baselines).equals(state.originalFiles()) && Map
                    .copyOf(currents)
                    .equals(state.expectedFiles());
    }

    private static boolean continuableStatus(Map<String, Object> data) {
        Object status = data.get("status");
        return "COMPLETED".equals(status)
                || "PARTIAL".equals(status) && "code.verification-required".equals(data.get("reasonCode"));
    }

    /**
     * Reads the latest retained terminal result for each requested Session in
     * Session-scoped scans with at most one retained result per Session.
     * The supplied version is the immutable
     * Session snapshot ceiling, so evidence from a later head cannot leak in.
     */
    public Map<SessionId, CodeSessionRunEvidence> latestBySession(Map<SessionId, Long> snapshotVersions) {
        Objects.requireNonNull(snapshotVersions, "snapshotVersions");
        if (snapshotVersions.isEmpty()) {
            return Map.of();
        }
        if (snapshotVersions.size() > 100) {
            throw new IllegalArgumentException("At most 100 Session summaries may be projected");
        }
        snapshotVersions.forEach((sessionId, version) -> {
            Objects.requireNonNull(sessionId, "snapshotVersions key");
            if (version == null || version < 1 || version > 9_007_199_254_740_991L) {
                throw new IllegalArgumentException("Session snapshot version must be a positive safe integer");
            }
        });
        return withLock(() -> {
            Map<SessionId, CodeSessionRunEvidence> latest = new LinkedHashMap<>();
            for (Map.Entry<SessionId, Long> requested : snapshotVersions.entrySet()) {
                String prefix = sha256(requested.getKey().value()) + "-";
                try (DirectoryStream<Path> stream = Files.newDirectoryStream(records, prefix + "*.json")) {
                    for (Path path : stream) {
                        CodeSessionRunEvidence candidate = readSessionRecord(path, requested.getKey());
                        if (candidate.sessionVersion() > requested.getValue()) {
                            continue;
                        }
                        CodeSessionRunEvidence current = latest.get(requested.getKey());
                        if (current == null || RECORD_ORDER.compare(candidate, current) > 0) {
                            latest.put(requested.getKey(), candidate);
                        }
                    }
                } catch (IOException cause) {
                    throw failure("Could not list run evidence", cause);
                }
            }
            return Map.copyOf(latest);
        });
    }

    public CodeSessionRunEvidencePage page(SessionId sessionId, long snapshotVersion, long beforeVersion, int maxItems) {
        Objects.requireNonNull(sessionId, "sessionId");
        if (snapshotVersion < 0 || beforeVersion < (snapshotVersion == 0 ? 1 : 2)
                || beforeVersion > snapshotVersion + 1 || maxItems < 1 || maxItems > 128) {
            throw new IllegalArgumentException("Invalid run-evidence page request");
        }
        return withLock(() -> pageLocked(sessionId, snapshotVersion, beforeVersion, maxItems));
    }

    private CodeSessionRunEvidencePage pageLocked(SessionId sessionId, long snapshotVersion, long beforeVersion,
            int maxItems) {
        // Keep only the requested page and one look-ahead record. Retention
        // volume is not an admission limit: published records remain queryable.
        PriorityQueue<CodeSessionRunEvidence> matching = new PriorityQueue<>(maxItems + 1, RECORD_ORDER);
        String sessionPrefix = sha256(sessionId.value()) + "-";
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(records, sessionPrefix + "*.json")) {
            for (Path path : stream) {
                CodeSessionRunEvidence item = readSessionRecord(path, sessionId);
                if (item.sessionVersion() <= snapshotVersion && item.sessionVersion() < beforeVersion) {
                    matching.add(item);
                    if (matching.size() > maxItems + 1) {
                        matching.remove();
                    }
                }
            }
        } catch (IOException cause) {
            throw failure("Could not list run evidence", cause);
        }
        boolean hasMore = matching.size() > maxItems;
        if (hasMore) {
            matching.remove();
        }
        List<CodeSessionRunEvidence> page =
                matching.stream().sorted(RECORD_ORDER).map(this::withApprovalReceipts).toList();
        long nextBefore = hasMore ? page.get(0).sessionVersion() : 0;
        return new CodeSessionRunEvidencePage(sessionId, snapshotVersion, beforeVersion, page, hasMore, nextBefore);
    }

    private CodeSessionRunEvidence readSessionRecord(Path path, SessionId sessionId) {
        CodeSessionRunEvidence evidence = readRecord(path);
        if (!evidence.sessionId().equals(sessionId) || !path.equals(recordFile(sessionId, evidence.runId()))) {
            throw failure("Run evidence identity conflicts with its Session file prefix", null);
        }
        return evidence;
    }

    private CodeSessionRunEvidence withApprovalReceipts(CodeSessionRunEvidence evidence) {
        List<Map<String, Object>> receipts = approvalReceiptsLocked(evidence.sessionId(), evidence.runId())
            .stream()
            .map(CodeApprovalReceipt::data)
            .toList();
        if (receipts.isEmpty() && !evidence.data().containsKey("approvalReceipts")) {
            return evidence;
        }
        Map<String, Object> data = new LinkedHashMap<>(evidence.data());
        data.put("approvalReceipts", receipts);
        return new CodeSessionRunEvidence(evidence.sessionId(), evidence.sessionVersion(), evidence.runId(),
                evidence.occurredAt(), evidence.terminalType(), Map.copyOf(data), evidence.diffEntries());
    }

    private List<CodeApprovalReceipt> approvalReceiptsLocked(SessionId sessionId, RunId runId) {
        List<CodeApprovalReceipt> result = new ArrayList<>();
        String prefix = sha256(sessionId.value()) + "-" + sha256(runId.value()) + "-";
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(approvalReceipts, prefix + "*.json")) {
            for (Path path : stream) {
                if (result.size() >= MAX_APPROVAL_RECEIPTS_PER_RUN) {
                    throw failure("Approval receipt count exceeds its run bound", null);
                }
                CodeApprovalReceipt receipt = readApprovalReceipt(path);
                if (!receipt.sessionId().equals(sessionId.value()) || !receipt.runId().equals(runId)) {
                    throw failure("Approval receipt identity conflicts with its file", null);
                }
                result.add(receipt);
            }
        } catch (IOException cause) {
            throw failure("Could not list approval receipts", cause);
        }
        result.sort(Comparator
            .comparing(CodeApprovalReceipt::decidedAt)
            .thenComparing(CodeApprovalReceipt::approvalId));
        return List.copyOf(result);
    }

    private void writeApprovalReceiptLocked(CodeApprovalReceipt receipt, Path target) {
        Path temporary =
                approvalReceipts.resolve(
                        ".approval." + ProcessHandle.current().pid() + "." + UUID.randomUUID() + ".tmp");
        try {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("schemaVersion", APPROVAL_RECEIPT_SCHEMA_VERSION);
            root.put("workspace", workspace);
            receipt
                .data()
                .forEach((key, value) -> root.set(key, MAPPER.valueToTree(value)));
            byte[] payload = MAPPER.writeValueAsBytes(root);
            if (payload.length > 64 * 1_024) {
                throw failure("Approval receipt exceeds its byte bound", null);
            }
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                ownerOnlyFile(temporary);
                ByteBuffer buffer = ByteBuffer.wrap(payload);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException cause) {
                throw failure("Filesystem does not support atomic approval receipts", cause);
            }
            forceDirectory(approvalReceipts);
        } catch (JacksonException | IOException cause) {
            throw failure("Could not persist approval receipt", cause);
        } finally {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException ignored) {
                // An unpublished private temporary receipt has no authority.
            }
        }
    }

    private CodeApprovalReceipt readApprovalReceipt(Path path) {
        try {
            requirePrivateRegularFile(path, "Approval receipt");
            long size = Files.size(path);
            if (size < 1 || size > 64 * 1_024) {
                throw failure("Approval receipt has an invalid size", null);
            }
            JsonNode root;
            try (InputStream input = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                root = MAPPER.readTree(input);
            }
            if (root == null || !root.isObject() || !fieldNames(root).equals(APPROVAL_RECEIPT_FIELDS)
                    || !root.path("schemaVersion").isInt() || root.path("schemaVersion").intValue() != APPROVAL_RECEIPT_SCHEMA_VERSION
                    || !root.path("workspace").isString() || !root.path("workspace").stringValue().equals(workspace)) {
                throw failure("Approval receipt failed schema or workspace binding", null);
            }
            return new CodeApprovalReceipt(requiredString(root, "sessionId"), RunId.of(requiredText(root, "runId")),
                    TurnId.of(requiredText(root, "turnId")), requiredText(root, "toolCallId"),
                    requiredText(root, "approvalId"), requiredText(root, "toolName"),
                    requiredText(root, "argumentsSha256"), EffectKind.valueOf(requiredText(root, "effectKind")),
                    requiredText(root, "policy"), Instant.parse(requiredText(root, "requestExpiresAt")),
                    CodeApprovalReceipt.Outcome.valueOf(requiredText(root, "outcome")), requiredText(root, "actor"),
                    requiredText(root, "reason"), Instant.parse(requiredText(root, "decidedAt")),
                    CodeApprovalReceipt.Scope.valueOf(requiredText(root, "scope")), requiredBoolean(root, "automatic"),
                    requiredString(root, "grantScopeId"), requiredString(root, "grantKind"));
        } catch (JacksonException | IOException | IllegalArgumentException cause) {
            throw failure("Could not read approval receipt", cause);
        }
    }

    private Path approvalReceiptFile(CodeApprovalReceipt receipt) {
        return approvalReceipts.resolve(
                sha256(receipt.sessionId()) + "-" + sha256(receipt.runId().value()) + "-" + sha256(receipt.approvalId()) + ".json");
    }

    private byte[] recordPayload(CodeSessionRunEvidence evidence) {
        try {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("schemaVersion", RUN_EVIDENCE_SCHEMA_VERSION);
            root.put("workspace", workspace);
            root.put("sessionId", evidence.sessionId().value());
            root.put("sessionVersion", evidence.sessionVersion());
            root.put("runId", evidence.runId().value());
            root.put("occurredAt", evidence.occurredAt().toString());
            root.put("terminalType", evidence.terminalType().name());
            root.set("data", MAPPER.valueToTree(evidence.data()));
            ArrayNode diffs = root.putArray("diffEntries");
            for (CodeWorkspaceDiffEntry entry : evidence.diffEntries()) {
                ObjectNode node = diffs.addObject();
                node.put("path", entry.path());
                node.put("baselineDigest", entry.baselineDigest());
                node.put("currentDigest", entry.currentDigest());
                node.put("additions", entry.additions());
                node.put("deletions", entry.deletions());
                node.put("patchUri", entry.patchUri());
                node.put("patchDigest", entry.patchDigest());
                node.put("patchBytes", entry.patchBytes());
                node.put("patchAvailable", entry.patchAvailable());
                node.put("unavailableReasonCode", entry.unavailableReasonCode());
                node.put("unavailableReason", entry.unavailableReason());
            }
            byte[] payload = MAPPER.writeValueAsBytes(root);
            if (payload.length > MAX_RECORD_BYTES) {
                throw failure("Run evidence exceeds its byte bound", null);
            }
            // Use the same parser constraints as recovery, before any content
            // is retained or the authoritative record becomes visible.
            MAPPER.readTree(payload);
            return payload;
        } catch (JacksonException cause) {
            throw failure("Run evidence exceeds its recovery bounds", cause);
        }
    }

    private void writeLocked(CodeSessionRunEvidence evidence, byte[] payload) {
        Path target = recordFile(evidence.sessionId(), evidence.runId());
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            CodeSessionRunEvidence existing = readRecord(target);
            if (sameEvidence(existing, evidence)) {
                return;
            }
            throw failure("Run evidence identity conflicts with persisted state", null);
        }
        Path temporary =
                records.resolve(".evidence." + ProcessHandle.current().pid() + "." + UUID.randomUUID() + ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                ownerOnlyFile(temporary);
                ByteBuffer buffer = ByteBuffer.wrap(payload);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException cause) {
                throw failure("Filesystem does not support atomic run-evidence publication", cause);
            }
            forceDirectory(records);
        } catch (JacksonException | IOException cause) {
            throw failure("Could not persist run evidence", cause);
        } finally {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException ignored) {
                // An unpublished private temporary record has no authority.
            }
        }
    }

    private CodeSessionRunEvidence fitArtifacts(CodeSessionRunEvidence evidence) {
        var claims = artifactClaims(evidence);
        long bytes = claims.values().stream().mapToLong(ArtifactClaim::sizeBytes).sum();
        if (claims.size() <= MAX_ARTIFACTS_PER_RUN && bytes <= MAX_ARTIFACT_BYTES_PER_RUN) return evidence;
        var retained = new java.util.HashSet<String>();
        long used = 0;
        for (var claim : claims.values()) {
            if (retained.size() == MAX_ARTIFACTS_PER_RUN) break;
            if (used + claim.sizeBytes() <= MAX_ARTIFACT_BYTES_PER_RUN) {
                retained.add(claim.uri());
                used += claim.sizeBytes();
            }
        }
        var diffs = evidence.diffEntries().stream().map(diff -> !diff.patchAvailable()
                || retained.contains(diff.patchUri()) ? diff : new CodeWorkspaceDiffEntry(diff.path(),
                diff.baselineDigest(), diff.currentDigest(), -1, -1, "", "", 0, false,
                CodeWorkspaceDiffEntry.ARTIFACT_RETENTION_FAILED, "Run patch retention budget exhausted")).toList();
        return new CodeSessionRunEvidence(evidence.sessionId(), evidence.sessionVersion(), evidence.runId(),
                evidence.occurredAt(), evidence.terminalType(), evidence.data(), diffs);
    }

    private void retainArtifacts(CodeSessionRunEvidence evidence, ArtifactSource source) {
        LinkedHashMap<String, ArtifactClaim> claims = artifactClaims(evidence);
        if (claims.isEmpty()) {
            return;
        }
        if (source == null) {
            throw failure("Run evidence advertises artifacts without a retention source", null);
        }
        if (claims.size() > MAX_ARTIFACTS_PER_RUN) {
            throw failure("Run evidence artifact count exceeds its bound", null);
        }
        long totalBytes = 0;
        for (ArtifactClaim claim : claims.values()) {
            totalBytes = Math.addExact(totalBytes, claim.sizeBytes());
            if (totalBytes > MAX_ARTIFACT_BYTES_PER_RUN) {
                throw failure("Run evidence artifacts exceed their byte bound", null);
            }
        }
        for (ArtifactClaim claim : claims.values()) {
            persistArtifact(claim, source);
        }
    }

    private LinkedHashMap<String, ArtifactClaim> artifactClaims(CodeSessionRunEvidence evidence) {
        LinkedHashMap<String, ArtifactClaim> claims = new LinkedHashMap<>();
        Object rawArtifacts = evidence.data().get("artifacts");
        if (!(rawArtifacts instanceof List<?> values)) {
            throw failure("Run evidence artifact facts are missing", null);
        }
        for (Object value : values) {
            if (!(value instanceof Map<?, ?> raw) || !raw.keySet().equals(ARTIFACT_FIELDS)) {
                throw failure("Run evidence artifact facts are malformed", null);
            }
            ArtifactClaim claim = new ArtifactClaim(stringValue(raw, "uri"), stringValue(raw, "stream"),
                    stringValue(raw, "toolCallId"), stringValue(raw, "digest"), longValue(raw, "sizeBytes"),
                    booleanValue(raw, "truncated"));
            putClaim(claims, claim);
        }
        for (CodeWorkspaceDiffEntry diff : evidence.diffEntries()) {
            if (!diff.patchAvailable()) {
                continue;
            }
            ArtifactClaim claim =
                    new ArtifactClaim(diff.patchUri(), "diff", "", diff.patchDigest(), diff.patchBytes(), false);
            putClaim(claims, claim);
        }
        return claims;
    }

    private void persistArtifact(ArtifactClaim claim, ArtifactSource source) {
        Path target = artifactFile(claim.uri());
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            readArtifactLocked(claim, 0, 1);
            return;
        }
        Path temporary =
                artifacts.resolve(".artifact." + ProcessHandle.current().pid() + "." + UUID.randomUUID() + ".tmp");
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long offset = 0;
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                ownerOnlyFile(temporary);
                do {
                    CodeArtifactPage page = Objects.requireNonNull(source.read(claim.uri(), offset,
                                    ARTIFACT_COPY_PAGE_BYTES), "ArtifactSource returned null");
                    byte[] bytes = page.bytes();
                    if (!page.uri().equals(claim.uri()) || !page.digest().equals(claim.digest())
                            || page.totalBytes() != claim.sizeBytes() || page.offset() != offset
                            || bytes.length > ARTIFACT_COPY_PAGE_BYTES || bytes.length == 0 && !page.endOfArtifact()) {
                        throw failure("Run evidence artifact source disagrees with its claim", null);
                    }
                    ByteBuffer buffer = ByteBuffer.wrap(bytes);
                    while (buffer.hasRemaining()) {
                        channel.write(buffer);
                    }
                    digest.update(bytes);
                    offset = Math.addExact(offset, bytes.length);
                    if (page.endOfArtifact()) {
                        break;
                    }
                } while (offset < claim.sizeBytes());
                if (offset != claim.sizeBytes() || !HexFormat.of().formatHex(digest.digest()).equals(claim.digest())) {
                    throw failure("Run evidence artifact bytes failed integrity validation", null);
                }
                channel.force(true);
            }
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException cause) {
                throw failure("Filesystem does not support atomic run-artifact publication", cause);
            }
            forceDirectory(artifacts);
        } catch (IOException | NoSuchAlgorithmException cause) {
            throw failure("Could not retain run evidence artifact", cause);
        } finally {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException ignored) {
                // An unpublished private artifact has no authority.
            }
        }
    }

    private CodeArtifactPage readArtifactLocked(ArtifactClaim claim, long offset, int maxBytes) {
        Path path = artifactFile(claim.uri());
        try {
            requirePrivateRegularFile(path, "Run evidence artifact");
            BasicFileAttributes before =
                    Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (before.size() != claim.sizeBytes()) {
                throw failure("Run evidence artifact size changed", null);
            }
            int length = Math.toIntExact(Math.min(maxBytes, claim.sizeBytes() - offset));
            byte[] result = new byte[length];
            byte[] bufferBytes = new byte[8_192];
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long position = 0;
            try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(bufferBytes);
                int read;
                while ((read = channel.read(buffer)) >= 0) {
                    if (read == 0) {
                        throw failure("Run evidence artifact read made no progress", null);
                    }
                    long end = Math.addExact(position, read);
                    long overlapStart = Math.max(position, offset);
                    long overlapEnd = Math.min(end, offset + length);
                    if (overlapStart < overlapEnd) {
                        System.arraycopy(bufferBytes, (int) (overlapStart - position), result,
                                (int) (overlapStart - offset), (int) (overlapEnd - overlapStart));
                    }
                    digest.update(bufferBytes, 0, read);
                    position = end;
                    if (position > MAX_ARTIFACT_BYTES) {
                        throw failure("Run evidence artifact exceeds its retained bound", null);
                    }
                    buffer.clear();
                }
            }
            BasicFileAttributes after = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!after.isRegularFile() || before.size() != after.size()
                    || !before.lastModifiedTime().equals(after.lastModifiedTime())
                    || !Objects.equals(before.fileKey(), after.fileKey()) || position != claim.sizeBytes()
                    || !HexFormat.of().formatHex(digest.digest()).equals(claim.digest())) {
                throw failure("Run evidence artifact failed stable integrity validation", null);
            }
            return new CodeArtifactPage(claim.uri(), claim.digest(), claim.sizeBytes(), offset, result,
                    offset + result.length == claim.sizeBytes());
        } catch (IOException | NoSuchAlgorithmException cause) {
            throw failure("Could not read run evidence artifact", cause);
        }
    }

    private Path artifactFile(String uri) {
        if (uri == null || !uri.matches("artifact://[a-f0-9]{32}")) {
            throw new IllegalArgumentException("Invalid run evidence artifact URI");
        }
        return artifacts.resolve(uri.substring("artifact://".length()) + ".data");
    }

    private static void putClaim(Map<String, ArtifactClaim> claims, ArtifactClaim claim) {
        ArtifactClaim previous = claims.putIfAbsent(claim.uri(), claim);
        if (previous != null && !previous.sameContent(claim)) {
            throw failure("Run evidence artifact identity conflicts", null);
        }
    }

    private static String stringValue(Map<?, ?> value, String field) {
        Object found = value.get(field);
        if (!(found instanceof String text)) {
            throw failure("Run evidence artifact " + field + " is invalid", null);
        }
        return text;
    }

    private static long longValue(Map<?, ?> value, String field) {
        Object found = value.get(field);
        if (!(found instanceof Number number)) {
            throw failure("Run evidence artifact " + field + " is invalid", null);
        }
        if (number instanceof Float || number instanceof Double || number instanceof BigDecimal) {
            throw failure("Run evidence artifact " + field + " is not an integer", null);
        }
        try {
            return new BigDecimal(number.toString()).longValueExact();
        } catch (ArithmeticException invalid) {
            throw failure("Run evidence artifact " + field + " is out of range", invalid);
        }
    }

    private static boolean booleanValue(Map<?, ?> value, String field) {
        Object found = value.get(field);
        if (!(found instanceof Boolean flag)) {
            throw failure("Run evidence artifact " + field + " is invalid", null);
        }
        return flag;
    }

    private static boolean booleanData(Map<String, Object> value, String field) {
        Object found = value.get(field);
        if (!(found instanceof Boolean flag)) {
            throw failure("Run evidence " + field + " is invalid", null);
        }
        return flag;
    }

    private CodeSessionRunEvidence readRecord(Path path) {
        try {
            requirePrivateRegularFile(path, "Run evidence record");
            long size = Files.size(path);
            if (size < 1 || size > MAX_RECORD_BYTES) {
                throw failure("Run evidence has an invalid bounded size", null);
            }
            JsonNode root;
            try (InputStream input = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                root = MAPPER.readTree(input);
            }
            if (root == null || !root.isObject() || !fieldNames(root).equals(ROOT_FIELDS)
                    || !root.path("schemaVersion").isInt() || root.path("schemaVersion").intValue() != RUN_EVIDENCE_SCHEMA_VERSION
                    || !root.path("workspace").isString() || !root.path("workspace").stringValue().equals(workspace)
                    || !root.path("sessionId").isString() || !root.path("sessionVersion").isIntegralNumber()
                    || !root.path("sessionVersion").canConvertToLong() || !root.path("runId").isString()
                    || !root.path("occurredAt").isString() || !root.path("terminalType").isString()
                    || !root.path("data").isObject() || !root.path("diffEntries").isArray()) {
                throw failure("Run evidence failed schema or workspace binding", null);
            }
            List<CodeWorkspaceDiffEntry> diffs = new ArrayList<>();
            for (JsonNode node : root.path("diffEntries")) {
                if (!node.isObject() || !fieldNames(node).equals(DIFF_FIELDS)) {
                    throw failure("Run Diff evidence is malformed", null);
                }
                diffs.add(
                        new CodeWorkspaceDiffEntry(requiredText(node, "path"), requiredText(node, "baselineDigest"),
                                requiredText(node, "currentDigest"), requiredInt(node, "additions"),
                                requiredInt(node, "deletions"), requiredString(node, "patchUri"),
                                requiredString(node, "patchDigest"), requiredLong(node, "patchBytes"),
                                requiredBoolean(node, "patchAvailable"), requiredString(node, "unavailableReasonCode"),
                                requiredString(node, "unavailableReason")));
            }
            CodeSessionRunEvidence.TerminalType.valueOf(root.path("terminalType").stringValue());
            Map<String, Object> data = jsonObject(root.path("data"));
            return new CodeSessionRunEvidence(SessionId.of(root.path("sessionId").stringValue()),
                    root.path("sessionVersion").longValue(), RunId.of(root.path("runId").stringValue()),
                    Instant.parse(root.path("occurredAt").stringValue()), terminalType(data), data, diffs);
        } catch (JacksonException | IOException | IllegalArgumentException cause) {
            throw failure("Could not read run evidence", cause);
        }
    }

    private Path recordFile(SessionId sessionId, RunId runId) {
        return records.resolve(sha256(sessionId.value()) + "-" + sha256(runId.value()) + ".json");
    }

    private static boolean sameEvidence(CodeSessionRunEvidence left, CodeSessionRunEvidence right) {
        return left.sessionId().equals(right.sessionId()) && left.sessionVersion() == right.sessionVersion()
                && left.runId().equals(right.runId()) && left.occurredAt().equals(right.occurredAt())
                && left.terminalType() == right.terminalType()
                && MAPPER.valueToTree(left.data()).equals(MAPPER.valueToTree(right.data()))
                && left.diffEntries().equals(right.diffEntries());
    }

    private <T> T withLock(LockedOperation<T> operation) {
        try {
            return OwnerPrivateStateFiles.withLock(lockFile,
                    "Run evidence lock", operation::run);
        } catch (IOException cause) {
            throw failure("Could not lock run evidence", cause);
        }
    }

    private static Map<String, Object> jsonObject(JsonNode node) {
        LinkedHashMap<String, Object> result = new LinkedHashMap<>();
        node
            .properties()
            .forEach(entry -> result.put(entry.getKey(), jsonValue(entry.getValue())));
        return Map.copyOf(result);
    }

    private static CodeSessionRunEvidence.TerminalType terminalType(Map<String, Object> data) {
        Object value = data.get("runtimeTermination");
        if (!(value instanceof String name)) {
            throw failure("Run evidence lacks Runtime termination", null);
        }
        RunTermination termination = RunTermination.valueOf(name);
        return termination == RunTermination.COMPLETED
                ? CodeSessionRunEvidence.TerminalType.COMPLETED
                : CodeSessionRunEvidence.TerminalType.FAILED;
    }

    private static Object jsonValue(JsonNode node) {
        if (node.isString()) {
            return node.stringValue();
        }
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        if (node.isIntegralNumber() && node.canConvertToLong()) {
            return node.longValue();
        }
        if (node.isIntegralNumber()) {
            throw failure("Run evidence integer is outside 64-bit range", null);
        }
        if (node.isObject()) {
            return jsonObject(node);
        }
        if (node.isArray()) {
            List<Object> result = new ArrayList<>();
            node.forEach(value -> result.add(jsonValue(value)));
            return List.copyOf(result);
        }
        throw failure("Run evidence contains unsupported JSON", null);
    }

    private static Set<String> fieldNames(JsonNode node) {
        HashSet<String> names = new HashSet<>();
        node
            .propertyStream()
            .forEach(entry -> names.add(entry.getKey()));
        return Set.copyOf(names);
    }

    private static String requiredText(JsonNode node, String field) {
        String value = requiredString(node, field);
        if (value.isBlank()) {
            throw failure(field + " must not be blank", null);
        }
        return value;
    }

    private static String requiredString(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isString()) {
            throw failure(field + " must be a string", null);
        }
        return value.stringValue();
    }

    private static int requiredInt(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isInt()) {
            throw failure(field + " must be an integer", null);
        }
        return value.intValue();
    }

    private static long requiredLong(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToLong()) {
            throw failure(field + " must be an integer", null);
        }
        return value.longValue();
    }

    private static boolean requiredBoolean(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isBoolean()) {
            throw failure(field + " must be boolean", null);
        }
        return value.booleanValue();
    }

    private static String sha256(String value) {
        return ExactTextDigests.sha256(value);
    }

    private static String deliveryOperationDigest(SessionId session, RunId run, String operationId) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String field : List.of("cfa.delivery-operation/2", session.value(), run.value(), operationId)) {
                ExactTextDigests.updateFramed(digest, field);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required", impossible);
        }
    }

    private static IllegalStateException failure(String message, Throwable cause) {
        return new IllegalStateException(message, cause);
    }

    private record ArtifactClaim(String uri, String stream, String toolCallId, String digest, long sizeBytes,
            boolean truncated) {
        private ArtifactClaim {
            if (uri == null || !uri.matches("artifact://[a-f0-9]{32}")) {
                throw new IllegalArgumentException("Invalid run artifact identity");
            }
            if (stream == null || !stream.equals("stdout") && !stream.equals("stderr") && !stream.equals("diff")) {
                throw new IllegalArgumentException("Invalid run artifact stream");
            }
            if (toolCallId == null || toolCallId.length() > 160 || (!stream.equals("diff") && toolCallId.isBlank())
                    || (stream.equals("diff") && !toolCallId.isEmpty())) {
                throw new IllegalArgumentException("Invalid run artifact Tool identity");
            }
            if (digest == null || !digest.matches("[a-f0-9]{64}")) {
                throw new IllegalArgumentException("Invalid run artifact digest");
            }
            if (sizeBytes < 0 || sizeBytes > MAX_ARTIFACT_BYTES) {
                throw new IllegalArgumentException("Run artifact exceeds its retained byte bound");
            }
        }

        private boolean sameContent(ArtifactClaim other) {
            return uri.equals(other.uri) && stream.equals(other.stream) && toolCallId.equals(other.toolCallId)
                    && digest.equals(other.digest) && sizeBytes == other.sizeBytes && truncated == other.truncated;
        }
    }

    @FunctionalInterface
    public interface ArtifactSource {
        CodeArtifactPage read(String uri, long offset, int maxBytes);
    }

    @FunctionalInterface
    private interface LockedOperation<T> {
        T run() throws IOException;
    }
}
