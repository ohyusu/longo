package io.github.ohyusu.longo.producthost.delivery;

import java.util.function.Supplier;
import java.util.stream.Collectors;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.atomicCreate;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.privateDirectory;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.prospectiveRealPath;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidence;
import io.github.ohyusu.longo.appserver.store.WorkspaceChangeRevertService;
import io.github.ohyusu.longo.code.evidence.CodeDeliveryRecoveryState;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.code.workspace.WorkspaceEvidence;
import io.github.ohyusu.longo.code.workspace.WorkspacePaths;
import io.github.ohyusu.longo.code.workspace.WorkspaceTools;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.evidence.ProductDeliveryRecoveryStore;
import io.github.ohyusu.longo.producthost.evidence.ProductRunEvidenceStore;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Restores one exact outstanding task change set without delegating the
 * mutation to the model or using Git as a substitute for the task baseline.
 *
 * <p>The existing Code {@code apply_patch} transaction supplies its
 * crash-visible rollback-or-UNKNOWN journal. Product recovery evidence supplies
 * the exact pre-task/current compare-and-set facts. A receipt is published
 * before recovery evidence is retired so response loss is reconcilable.</p>
 */
public final class ProductWorkspaceRevertService implements WorkspaceChangeRevertService {
    private static final int MAX_FILES = 16;
    private static final int MAX_FILE_BYTES = 4 * 1_024 * 1_024;
    private static final ObjectMapper JSON = JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build();
    private static final Set<String> INTENT_FIELDS = Set.of("schemaVersion", "workspace", "operationId",
            "sessionId", "runId", "previewDigest", "state");
    private static final Set<String> RECEIPT_FIELDS = Set.of("schemaVersion", "workspace", "operationId",
            "sessionId", "runId", "previewDigest", "fileCount", "revertedAt");
    private static final ConcurrentHashMap<Path, ReentrantLock> LOCKS = new ConcurrentHashMap<>();
    private final Path workspace;
    private final WorkspacePaths paths;
    private final ProductRunEvidenceStore evidenceStore;
    private final ProductDeliveryRecoveryStore recoveryStore;
    private final Path root;
    private final Path receipts;
    private final Path operations;
    private final Path intents;
    private final ReentrantLock lock;

    /**
     * Exact retained task identity used by the Product inbox projection.
     */
    public record RevertedRun(SessionId sessionId, RunId runId) {}

    public ProductWorkspaceRevertService(Path workspace, Path stateDirectory, ProductRunEvidenceStore evidenceStore,
            ProductDeliveryRecoveryStore recoveryStore) {
        try {
            this.workspace = Objects.requireNonNull(workspace, "workspace").toRealPath();
            this.paths = WorkspacePaths.open(this.workspace);
            this.evidenceStore = Objects.requireNonNull(evidenceStore, "evidenceStore");
            this.recoveryStore = Objects.requireNonNull(recoveryStore, "recoveryStore");
            Path state = Objects.requireNonNull(stateDirectory, "stateDirectory").toAbsolutePath().normalize();
            if (prospectiveRealPath(state).startsWith(this.workspace)) {
                throw new IllegalArgumentException("Workspace revert state must remain outside the workspace");
            }
            this.root = privateDirectory(state
                        .resolve("workspace-revert-v1")
                        .resolve(sha256(this.workspace.toString())), "Workspace revert state");
            this.receipts = privateDirectory(root.resolve("receipts"), "Workspace revert receipts");
            this.operations = privateDirectory(root.resolve("operations"), "Workspace revert operations");
            this.intents = privateDirectory(root.resolve("intents"), "Original workspace restorations");
            this.lock = LOCKS.computeIfAbsent(root, ignored -> new ReentrantLock());
        } catch (IOException failure) {
            throw new IllegalStateException("Could not initialize workspace restoration", failure);
        }
    }

    @Override
    public AppProtocol.WorkspaceRevertPreviewResult preview(AppProtocol.WorkspaceRevertPreviewParams params) {
        Objects.requireNonNull(params, "params");
        return locked(() -> previewLocked(params));
    }

    @Override
    public AppProtocol.WorkspaceRevertResult apply(AppProtocol.WorkspaceRevertParams params) {
        Objects.requireNonNull(params, "params");
        return locked(() -> applyLocked(params));
    }

    @Override
    public AppProtocol.WorkspaceRevertResult reconcile(AppProtocol.WorkspaceRevertParams params) {
        Objects.requireNonNull(params, "params");
        return locked(() -> reconcileLocked(params));
    }

    public Set<RevertedRun> revertedRuns(Set<RevertedRun> candidates) {
        Set<RevertedRun> exact = Set.copyOf(Objects.requireNonNull(candidates, "candidates"));
        if (exact.size() > 100) {
            throw new IllegalArgumentException("At most 100 reverted runs may be projected");
        }
        return locked(() -> exact
            .stream()
            .filter(candidate -> readReceipt(candidate.sessionId().value(), candidate.runId().value()).isPresent())
            .collect(Collectors.toUnmodifiableSet()));
    }

    private AppProtocol.WorkspaceRevertPreviewResult previewLocked(AppProtocol.WorkspaceRevertPreviewParams params) {
        Optional<StoredReceipt> prior = readReceipt(params.sessionId(), params.runId());
        if (prior.isPresent()) return alreadyPreview(prior.orElseThrow().receipt());
        Optional<StoredIntent> intent = readIntent(params.sessionId(), params.runId());
        if (intent.isPresent() && intent.orElseThrow().state() == IntentState.ENTERED) {
            var original = intent.orElseThrow().params();
            return new AppProtocol.WorkspaceRevertPreviewResult(AppProtocol.WorkspaceRevertPreviewOutcome.RECOVERY_REQUIRED,
                    params.sessionId(), params.runId(), original.previewDigest(), List.of(original), List.of(), List.of(),
                    "workspace.revert-reconciliation-required", "Inspect the original restoration before any further attempt");
        }
        Optional<Prepared> prepared = prepare(params.sessionId(), params.runId());
        if (prepared.isEmpty()) {
            return unavailable(params, "workspace.revert-unavailable",
                    "No exact outstanding task change set is available to restore");
        }
        Prepared exact = prepared.orElseThrow();
        if (exact.refusal().isPresent()) return unavailable(params, "workspace.revert-unsafe", exact.refusal().orElseThrow());
        if (intent.isPresent() && !intent.orElseThrow().params().previewDigest().equals(exact.previewDigest())) {
            return unavailable(params, "workspace.revert-preview-stale", "The original restoration context changed");
        }
        if (!matches(exact.state().expectedFiles(), exact.state().expectedModes())) {
            return unavailable(params, "workspace.revert-stale",
                    "A reviewed path changed after this task settled; no files were overwritten");
        }
        try {
            validateCurrentTexts(exact.state());
        } catch (IOException | IllegalArgumentException unavailable) {
            return unavailable(params, "workspace.revert-unsafe", "At least one current file lacks bounded exact text");
        }
        return new AppProtocol.WorkspaceRevertPreviewResult(AppProtocol.WorkspaceRevertPreviewOutcome.READY,
                params.sessionId(), params.runId(), exact.previewDigest(),
                intent.map(value -> List.of(value.params())).orElseGet(List::of), exact.files(), List.of(), "", "");
    }

    private AppProtocol.WorkspaceRevertResult applyLocked(AppProtocol.WorkspaceRevertParams params) {
        Optional<StoredReceipt> prior = readReceipt(params.sessionId(), params.runId());
        if (prior.isPresent()) return originalReceipt(params, prior.orElseThrow());
        Optional<StoredIntent> intent = readIntent(params.sessionId(), params.runId());
        if (intent.isPresent() && !intent.orElseThrow().params().equals(params)) {
            return unsettled(params, AppProtocol.WorkspaceRevertOutcome.STALE, "workspace.revert-operation-conflict",
                    "Only the retained original restoration may be continued");
        }
        if (intent.isPresent() && intent.orElseThrow().state() == IntentState.ENTERED) {
            return unsettled(params, AppProtocol.WorkspaceRevertOutcome.UNKNOWN, "workspace.revert-reconciliation-required",
                    "The original restoration must be reconciled before a further attempt");
        }
        Optional<Prepared> prepared = prepare(params.sessionId(), params.runId());
        if (prepared.isEmpty() || !prepared.orElseThrow().previewDigest().equals(params.previewDigest())) {
            return unsettled(params, AppProtocol.WorkspaceRevertOutcome.STALE, "workspace.revert-preview-stale",
                    "The retained task change set no longer matches the confirmed preview");
        }
        Prepared exact = prepared.orElseThrow();
        if (exact.refusal().isPresent() || !matches(exact.state().expectedFiles(), exact.state().expectedModes())) {
            return unsettled(params, AppProtocol.WorkspaceRevertOutcome.STALE, "workspace.revert-path-drift",
                    "A reviewed path changed after confirmation; no files were overwritten");
        }
        try {
            validateCurrentTexts(exact.state());
        } catch (IOException | IllegalArgumentException unavailable) {
            return unsettled(params, AppProtocol.WorkspaceRevertOutcome.NOT_REVERTED, "workspace.revert-unsafe",
                    "Exact restoration input is unavailable; no workspace files were changed");
        }
        try {
            retainIntent(new StoredIntent(params, IntentState.ENTERED));
        } catch (RuntimeException unavailable) {
            return unsettled(params, AppProtocol.WorkspaceRevertOutcome.NOT_REVERTED, "workspace.revert-admission-unavailable",
                    "The original operation could not be durably admitted; no workspace files were changed");
        }
        ToolResult result;
        boolean recoveryUnknown;
        try (CodeWorkspace code = CodeWorkspace.builder(workspace).artifactDirectory(operations).build()) {
            ToolInvocation invocation = new ToolInvocation(RunId.of(params.runId()), TurnId.of("product-revert"),
                    ToolCallId.of(params.operationId()), "apply_patch",
                    ToolInput.json(CodeJson.write(Map.of("previewDigest", params.previewDigest()))), Map.of());
            result = WorkspaceTools.restoreCheckpoint(code, invocation,
                    new ToolExecutionContext(Instant.now().plusSeconds(30), () -> false), exact.state());
            recoveryUnknown = code.hasUnknownRecovery();
        } catch (RuntimeException | IOException failure) {
            return unsettled(params, AppProtocol.WorkspaceRevertOutcome.UNKNOWN, "workspace.revert-outcome-unknown",
                    "Restoration may have been dispatched; reconcile its current workspace state before continuing");
        }
        if (result.outcome() == ToolResult.Outcome.UNKNOWN || recoveryUnknown) {
            return unsettled(params, AppProtocol.WorkspaceRevertOutcome.UNKNOWN, "workspace.revert-outcome-unknown",
                    "Restoration could not prove rollback or completion; reconcile before continuing");
        }
        if (result.outcome() != ToolResult.Outcome.SUCCEEDED) {
            if (!matches(exact.state().expectedFiles(), exact.state().expectedModes())) {
                return unsettled(params, AppProtocol.WorkspaceRevertOutcome.UNKNOWN, "workspace.revert-state-unknown",
                        "The original task changes could not be proven after the refused restoration");
            }
            return rememberNotReverted(params, result.errorCode(),
                    "No complete restoration was accepted; the original task changes remain intact");
        }
        if (!matches(exact.state().originalFiles(), exact.state().originalModes())) {
            return unsettled(params, AppProtocol.WorkspaceRevertOutcome.UNKNOWN, "workspace.revert-verify-unknown",
                    "The restoration returned but its complete pre-task path state could not be proven");
        }
        return completeRestoration(params, exact);
    }

    private AppProtocol.WorkspaceRevertResult reconcileLocked(AppProtocol.WorkspaceRevertParams params) {
        Optional<StoredReceipt> prior = readReceipt(params.sessionId(), params.runId());
        if (prior.isPresent()) return originalReceipt(params, prior.orElseThrow());
        Optional<StoredIntent> intent = readIntent(params.sessionId(), params.runId());
        if (intent.isEmpty() || !intent.orElseThrow().params().equals(params)) {
            return unsettled(params, AppProtocol.WorkspaceRevertOutcome.STALE, "workspace.revert-operation-unavailable",
                    "No matching original restoration was admitted");
        }
        if (intent.orElseThrow().state() == IntentState.NOT_REVERTED) {
            return unsettled(params, AppProtocol.WorkspaceRevertOutcome.NOT_REVERTED, "workspace.revert-not-dispatched",
                    "The original attempt was already proven not to have completed");
        }
        Optional<Prepared> prepared = prepare(params.sessionId(), params.runId());
        if (prepared.isEmpty() || prepared.orElseThrow().refusal().isPresent()
                || !prepared.orElseThrow().previewDigest().equals(params.previewDigest())) {
            return unsettled(params, AppProtocol.WorkspaceRevertOutcome.STALE, "workspace.revert-preview-stale",
                    "The exact restoration evidence is no longer available");
        }
        Prepared exact = prepared.orElseThrow();
        // Recovery observes the retained intent and journal; it never rebuilds input for a new patch.
        try (CodeWorkspace recovered = CodeWorkspace.builder(workspace).artifactDirectory(operations).build()) {
            if (recovered.hasUnknownRecovery()) {
                return unsettled(params, AppProtocol.WorkspaceRevertOutcome.UNKNOWN, "workspace.revert-recovery-unknown",
                        "The original restoration journal still contains unresolved workspace state");
            }
        } catch (RuntimeException | IOException failure) {
            return unsettled(params, AppProtocol.WorkspaceRevertOutcome.UNKNOWN, "workspace.revert-recovery-unknown",
                    "The restoration journal could not prove a settled workspace state");
        }
        if (matches(exact.state().expectedFiles(), exact.state().expectedModes())) {
            return rememberNotReverted(params, "workspace.revert-not-dispatched", "The original task changes remain intact");
        }
        if (!matches(exact.state().originalFiles(), exact.state().originalModes())) {
            return unsettled(params, AppProtocol.WorkspaceRevertOutcome.UNKNOWN, "workspace.revert-state-unknown",
                    "Reviewed paths are neither wholly before nor wholly after restoration");
        }
        return completeRestoration(params, exact);
    }

    private AppProtocol.WorkspaceRevertResult originalReceipt(AppProtocol.WorkspaceRevertParams params, StoredReceipt stored) {
        if (!stored.previewDigest().equals(params.previewDigest()) || !stored.receipt().operationId().equals(params.operationId())) {
            return unsettled(params, AppProtocol.WorkspaceRevertOutcome.STALE, "workspace.revert-operation-conflict",
                    "The operation does not match the durable restoration receipt");
        }
        // The router retires any leftover checkpoint under the original Run's current Session head.
        return settled(params, AppProtocol.WorkspaceRevertOutcome.ALREADY_REVERTED, stored.receipt());
    }

    private AppProtocol.WorkspaceRevertResult rememberNotReverted(AppProtocol.WorkspaceRevertParams params,
            String code, String explanation) {
        try {
            retainIntent(new StoredIntent(params, IntentState.NOT_REVERTED));
        } catch (RuntimeException failure) {
            return unsettled(params, AppProtocol.WorkspaceRevertOutcome.UNKNOWN, "workspace.revert-settlement-unknown",
                    "The known workspace state could not be retained; reconcile the original operation");
        }
        return unsettled(params, AppProtocol.WorkspaceRevertOutcome.NOT_REVERTED, code, explanation);
    }

    private AppProtocol.WorkspaceRevertResult completeRestoration(AppProtocol.WorkspaceRevertParams params, Prepared exact) {
        AppProtocol.WorkspaceRevertReceipt receipt = new AppProtocol.WorkspaceRevertReceipt(params.operationId(),
                params.sessionId(), params.runId(), exact.files().size(), Instant.now().toString());
        try {
            writeReceipt(new StoredReceipt(receipt, params.previewDigest()));
            recoveryStore.clearIfMatches(SessionId.of(params.sessionId()), exact.state());
        } catch (RuntimeException failure) {
            return unsettled(params, AppProtocol.WorkspaceRevertOutcome.UNKNOWN, "workspace.revert-settlement-unknown",
                    "Restored files were proven, but durable settlement still needs reconciliation");
        }
        return settled(params, AppProtocol.WorkspaceRevertOutcome.REVERTED, receipt);
    }

    private Optional<Prepared> prepare(String sessionId, String runId) {
        Optional<CodeDeliveryRecoveryState> retained = recoveryStore.read(SessionId.of(sessionId));
        Optional<CodeSessionRunEvidence> run = evidenceStore.exactRun(SessionId.of(sessionId), RunId.of(runId));
        if (retained.isEmpty() || run.isEmpty()) {
            return Optional.empty();
        }
        CodeDeliveryRecoveryState state = retained.orElseThrow();
        CodeSessionRunEvidence evidence = run.orElseThrow();
        if (evidence.terminalType() != CodeSessionRunEvidence.TerminalType.COMPLETED
                || Boolean.TRUE.equals(evidence.data().get("changeEvidenceTruncated"))) {
            return Optional.empty();
        }
        Map<String, String> originals = new LinkedHashMap<>();
        Map<String, String> expected = new LinkedHashMap<>();
        for (CodeWorkspaceDiffEntry entry : evidence.diffEntries()) {
            originals.put(entry.path(), entry.baselineDigest());
            expected.put(entry.path(), entry.currentDigest());
        }
        if (!Map.copyOf(originals).equals(state.originalFiles()) || !Map
            .copyOf(expected)
            .equals(state.expectedFiles())) {
            return Optional.empty();
        }
        List<AppProtocol.WorkspaceRevertFile> files =
                state
            .originalFiles()
            .keySet()
            .stream()
            .sorted()
            .map(path -> {
                String before = state.originalFiles().get(path);
                String after = state.expectedFiles().get(path);
                AppProtocol.WorkspaceRevertFileStatus status = before.equals("absent")
                        ? AppProtocol.WorkspaceRevertFileStatus.ADDED
                        : after.equals("absent")
                        ? AppProtocol.WorkspaceRevertFileStatus.DELETED
                        : AppProtocol.WorkspaceRevertFileStatus.MODIFIED;
                return new AppProtocol.WorkspaceRevertFile(path, status);
            })
            .toList();
        if (!state.hasRestorationProof()) {
            return Optional.of(new Prepared(state, files, "",
                    Optional.of("The task cannot prove original file modes or creation of every added path")));
        }
        if (files.isEmpty() || files.size() > MAX_FILES) {
            return Optional.of(
                    new Prepared(state, files, "",
                            Optional.of("Safe restoration currently supports 1-16 changed files")));
        }
        try {
            for (String path : state.originalFiles().keySet()) {
                if (!state.originalFiles().get(path).equals("absent")) requireOriginalText(state, path);
            }
            String digest = previewDigest(sessionId, runId, state);
            return Optional.of(new Prepared(state, files, digest, Optional.empty()));
        } catch (IllegalArgumentException failure) {
            return Optional.of(
                    new Prepared(state, files, "",
                            Optional.of("At least one file lacks bounded exact content required for safe restoration")));
        }
    }

    private void validateCurrentTexts(CodeDeliveryRecoveryState state) throws IOException {
        for (String path : state.originalFiles().keySet()) {
            String expected = state.expectedFiles().get(path);
            if (!expected.equals("absent") && !state.originalFiles().get(path).equals("absent")) {
                requireCurrentText(path, expected);
            }
        }
    }

    private void requireOriginalText(CodeDeliveryRecoveryState state, String path) {
        String text = state.originalDisplayTexts().get(path);
        if (text == null || (!state.expectedFiles().get(path).equals("absent") && text.length() > 1_048_576)
                || !CodeDigests.sha256(text.getBytes(StandardCharsets.UTF_8)).equals(state.originalFiles().get(path))) {
            throw new IllegalArgumentException("Original text is unavailable: " + path);
        }
    }

    private void requireCurrentText(String path, String digest) throws IOException {
        Path file = paths.existingFile(path);
        byte[] bytes = readBounded(file);
        if (!CodeDigests.sha256(bytes).equals(digest)) {
            throw new IOException("Current file drifted");
        }
        String text = WorkspaceEvidence.strictDisplayText(bytes);
        if (text == null || text.length() > 1_048_576) {
            throw new IOException("Current text is unavailable");
        }
    }

    private boolean matches(Map<String, String> states, Map<String, String> modes) {
        for (Map.Entry<String, String> entry : states.entrySet()) {
            try {
                String mode = modes.get(entry.getKey());
                if (!currentState(entry.getKey()).equals(entry.getValue())) {
                    return false;
                }
                if (!mode.equals("absent") && !mode.equals("UNSUPPORTED")
                        && !java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(
                                paths.resolve(entry.getKey()), LinkOption.NOFOLLOW_LINKS)).equals(mode)) return false;
            } catch (IOException | IllegalArgumentException | UnsupportedOperationException failure) {
                return false;
            }
        }
        return true;
    }

    private String currentState(String path) throws IOException {
        Path target = paths.resolve(path);
        paths.rejectSymlinks(target);
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            return "absent";
        }
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            return "non-regular";
        }
        return CodeDigests.sha256(readBounded(target));
    }

    private static byte[] readBounded(Path file) throws IOException {
        if (Files.size(file) > MAX_FILE_BYTES) {
            throw new IOException("File exceeds restoration bound");
        }
        byte[] bytes = Files.readAllBytes(file);
        if (bytes.length > MAX_FILE_BYTES) {
            throw new IOException("File exceeds restoration bound");
        }
        return bytes;
    }

    static String previewDigest(String sessionId, String runId, CodeDeliveryRecoveryState state) {
        StringBuilder canonical = new StringBuilder("workspace-revert-v2\n")
            .append(sessionId)
            .append('\n')
            .append(runId)
            .append('\n')
            .append(state.expectedWorkspaceDigest())
            .append('\n');
        state
            .originalFiles()
            .keySet()
            .stream()
            .sorted()
            .forEach(path -> canonical
                .append(path)
                .append('\0')
                .append(state.originalFiles().get(path))
                .append('\0')
                .append(state.expectedFiles().get(path))
                .append('\0').append(state.originalModes().get(path))
                .append('\0').append(state.expectedModes().get(path))
                .append('\n'));
        return CodeDigests.sha256(canonical.toString());
    }

    private AppProtocol.WorkspaceRevertPreviewResult unavailable(AppProtocol.WorkspaceRevertPreviewParams params,
            String code, String explanation) {
        return new AppProtocol.WorkspaceRevertPreviewResult(AppProtocol.WorkspaceRevertPreviewOutcome.UNAVAILABLE,
                params.sessionId(), params.runId(), "", List.of(), List.of(), List.of(), code, explanation);
    }

    private AppProtocol.WorkspaceRevertPreviewResult alreadyPreview(AppProtocol.WorkspaceRevertReceipt receipt) {
        return new AppProtocol.WorkspaceRevertPreviewResult(AppProtocol.WorkspaceRevertPreviewOutcome.ALREADY_REVERTED,
                receipt.sessionId(), receipt.runId(), "", List.of(), List.of(), List.of(receipt), "", "");
    }

    private AppProtocol.WorkspaceRevertResult settled(AppProtocol.WorkspaceRevertParams params,
            AppProtocol.WorkspaceRevertOutcome outcome, AppProtocol.WorkspaceRevertReceipt receipt) {
        return new AppProtocol.WorkspaceRevertResult(outcome, params.operationId(), params.sessionId(), params.runId(),
                List.of(receipt), "", "");
    }

    private AppProtocol.WorkspaceRevertResult unsettled(AppProtocol.WorkspaceRevertParams params,
            AppProtocol.WorkspaceRevertOutcome outcome, String code, String explanation) {
        return new AppProtocol.WorkspaceRevertResult(outcome, params.operationId(), params.sessionId(), params.runId(),
                List.of(), code, explanation);
    }

    private Optional<StoredIntent> readIntent(String sessionId, String runId) {
        Path file = intentFile(sessionId, runId);
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
        try {
            JsonNode value = readRestorationDocument(file, INTENT_FIELDS, "Original restoration", sessionId, runId);
            var params = new AppProtocol.WorkspaceRevertParams(value.path("operationId").stringValue(),
                    sessionId, runId, value.path("previewDigest").stringValue());
            return Optional.of(new StoredIntent(params, IntentState.valueOf(value.path("state").stringValue())));
        } catch (RuntimeException | IOException failure) {
            throw new IllegalStateException("Could not read the original restoration", failure);
        }
    }

    private void retainIntent(StoredIntent next) {
        var params = next.params();
        Optional<StoredIntent> prior = readIntent(params.sessionId(), params.runId());
        if (prior.isPresent() && !prior.orElseThrow().params().equals(params)) {
            throw new IllegalStateException("Original restoration identity conflicts");
        }
        if (prior.equals(Optional.of(next))) return;
        byte[] bytes = (CodeJson.write(Map.of("schemaVersion", 1, "workspace", workspace.toString(),
                "operationId", params.operationId(), "sessionId", params.sessionId(), "runId", params.runId(),
                "previewDigest", params.previewDigest(), "state", next.state().name())) + "\n").getBytes(StandardCharsets.UTF_8);
        try {
            Path target = intentFile(params.sessionId(), params.runId());
            if (prior.isPresent()) {
                io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.atomicReplace(
                        target, "Original restoration", output -> output.write(bytes));
            } else {
                atomicCreate(target, "Original restoration", output -> output.write(bytes));
            }
        } catch (IOException failure) {
            throw new IllegalStateException("Could not retain the original restoration", failure);
        }
    }

    private Path intentFile(String sessionId, String runId) {
        return intents.resolve(sha256(sessionId + '\0' + runId) + ".json");
    }

    private enum IntentState { ENTERED, NOT_REVERTED }
    private record StoredIntent(AppProtocol.WorkspaceRevertParams params, IntentState state) {}

    private Optional<StoredReceipt> readReceipt(String sessionId, String runId) {
        Path file = receiptFile(sessionId, runId);
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        try {
            JsonNode root = readRestorationDocument(file, RECEIPT_FIELDS, "Workspace restoration receipt", sessionId, runId);
            JsonNode fileCount = root.get("fileCount");
            if (!fileCount.isIntegralNumber() || !fileCount.canConvertToInt()) {
                throw new IOException("Invalid restoration file count");
            }
            AppProtocol.WorkspaceRevertReceipt receipt = new AppProtocol.WorkspaceRevertReceipt(root
                        .path("operationId")
                        .stringValue(), sessionId, runId, fileCount.intValue(),
                    root.path("revertedAt").stringValue());
            String previewDigest = root.path("previewDigest").stringValue();
            if (!previewDigest.matches("[a-f0-9]{64}")) {
                throw new IOException("Invalid receipt digest");
            }
            return Optional.of(new StoredReceipt(receipt, previewDigest));
        } catch (RuntimeException | IOException failure) {
            throw new IllegalStateException("Could not read workspace restoration receipt", failure);
        }
    }

    private JsonNode readRestorationDocument(Path file, Set<String> fields, String label, String sessionId,
            String runId) throws IOException {
        io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.requirePrivateRegularFile(file, label);
        byte[] bytes;
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(8_193);
        }
        if (bytes.length > 8_192) {
            throw new IOException(label + " exceeds its byte limit");
        }
        JsonNode root = JSON.readTree(bytes);
        if (root == null || !root.isObject() || !Set.copyOf(root.propertyNames()).equals(fields)
                || !root.path("schemaVersion").isInt() || root.path("schemaVersion").intValue() != 1
                || !workspace.toString().equals(root.path("workspace").stringValue())
                || !sessionId.equals(root.path("sessionId").stringValue())
                || !runId.equals(root.path("runId").stringValue())) {
            throw new IOException("Invalid " + label);
        }
        return root;
    }

    private void writeReceipt(StoredReceipt stored) {
        Path target = receiptFile(stored.receipt().sessionId(), stored.receipt().runId());
        Optional<StoredReceipt> prior = readReceipt(stored.receipt().sessionId(), stored.receipt().runId());
        if (prior.isPresent()) {
            if (!prior.orElseThrow().equals(stored)) {
                throw new IllegalStateException("Restoration receipt conflicts");
            }
            return;
        }
        try {
            ObjectNode root = JSON.createObjectNode();
            root.put("schemaVersion", 1);
            root.put("workspace", workspace.toString());
            root.put("operationId", stored.receipt().operationId());
            root.put("sessionId", stored.receipt().sessionId());
            root.put("runId", stored.receipt().runId());
            root.put("fileCount", stored.receipt().fileCount());
            root.put("revertedAt", stored.receipt().revertedAt());
            root.put("previewDigest", stored.previewDigest());
            byte[] bytes = (JSON.writeValueAsString(root) + "\n").getBytes(StandardCharsets.UTF_8);
            atomicCreate(target, "Workspace restoration receipt", output -> output.write(bytes));
        } catch (IOException failure) {
            throw new IllegalStateException("Could not publish workspace restoration receipt", failure);
        }
    }

    private Path receiptFile(String sessionId, String runId) {
        return receipts.resolve(sha256(sessionId + '\0' + runId) + ".json");
    }

    private <T> T locked(Supplier<T> operation) {
        lock.lock();
        try {
            return operation.get();
        } finally {
            lock.unlock();
        }
    }

    private static String sha256(String value) {
        return CodeDigests.sha256(value);
    }

    private record Prepared(CodeDeliveryRecoveryState state, List<AppProtocol.WorkspaceRevertFile> files,
            String previewDigest, Optional<String> refusal) {}

    private record StoredReceipt(AppProtocol.WorkspaceRevertReceipt receipt, String previewDigest) {}
}
