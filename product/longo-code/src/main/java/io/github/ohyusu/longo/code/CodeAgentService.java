package io.github.ohyusu.longo.code;

import java.math.BigDecimal;
import io.github.ohyusu.longo.code.workspace.WorkspaceEvidence;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.code.evidence.CodeArtifactPage;
import io.github.ohyusu.longo.code.evidence.CodeDeliveryRecoveryState;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome.ArtifactEvidence;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome.ChangeSet;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome.ExecutionEvidence;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome.Status;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome.VerificationRelation;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome.VerificationReport;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome.VerificationAttempt;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome.VerificationAttemptOutcome;
import io.github.ohyusu.longo.code.workspace.WorkspaceEvidence.ProductSnapshot;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One-shot headless product boundary for an evidence-backed coding task.
 *
 * <p>The caller owns the supplied Runner and Workspace. One service instance admits exactly one
 * logical run so cumulative workspace evidence cannot accidentally satisfy a later task. Create a
 * new workspace/service pair for another task.</p>
 */
public final class CodeAgentService {
    private final AgentRunner runner;
    private final CodeWorkspace workspace;
    private final Agent agent;
    private final boolean workspaceChangesAllowed;
    private final CodeDeliveryRecoveryState recoveryInput;
    private volatile CodeDeliveryRecoveryState recoveryOutput;
    private volatile List<CodeWorkspaceDiffEntry> workspaceDiff = List.of();
    private volatile WorkspaceDiffSnapshot liveWorkspaceDiff;
    private volatile WorkspaceDiffSnapshot terminalWorkspaceDiff;
    private volatile String activeRunId;
    private final AtomicBoolean started = new AtomicBoolean();
    private final Object admissionLock = new Object();
    private boolean admissionClosed;
    private CodeAgentRun admittedRun;

    /**
     * Creates a service using the Runtime's conservative budget.
     *
     * @param runner host-configured generic Runtime runner
     * @param model tool-capable model binding
     * @param workspace one bounded coding workspace
     */
    public CodeAgentService(AgentRunner runner, AgentModel model, CodeWorkspace workspace) {
        this(runner, model, workspace, CodeVerificationGuidance.PRODUCT_SCOPE);
    }

    public CodeAgentService(AgentRunner runner, AgentModel model, CodeWorkspace workspace,
            CodeVerificationGuidance verificationGuidance) {
        this(runner, model, workspace, verificationGuidance, true);
    }

    /** Records the Host's task mode alongside the physical workspace's editing capability. */
    public CodeAgentService(AgentRunner runner, AgentModel model, CodeWorkspace workspace,
            CodeVerificationGuidance verificationGuidance, boolean workspaceChangesAllowed) {
        this(runner, model, workspace, null, verificationGuidance, workspaceChangesAllowed);
    }

    private CodeAgentService(AgentRunner runner, AgentModel model, CodeWorkspace workspace,
            CodeDeliveryRecoveryState recoveryInput, CodeVerificationGuidance verificationGuidance, boolean workspaceChangesAllowed) {
        this.runner = Objects.requireNonNull(runner, "runner");
        this.workspace = Objects.requireNonNull(workspace, "workspace");
        this.recoveryInput = recoveryInput;
        this.workspaceChangesAllowed = workspaceChangesAllowed && !workspace.readOnly();
        if (recoveryInput != null) {
            requireExactRecoveryBaseline(workspace, recoveryInput);
        }
        this.agent = CodeAgent.create(Objects.requireNonNull(model, "model"), workspace,
                Objects.requireNonNull(verificationGuidance, "verificationGuidance"));
    }

    /**
     * Creates a one-shot service that may prove or repair one exact prior partial delivery.
     *
     * <p>Admission fails before model or tool execution when the opening workspace differs from
     * the persisted state. The recovery state is trusted Host evidence, never prompt metadata.</p>
     *
     * @param runner host-configured generic Runtime runner
     * @param model tool-capable model binding
     * @param workspace freshly opened bounded workspace
     * @param recovery exact state published by the prior partial delivery
     * @return an integrity-bound delivery-recovery service
     */
    public static CodeAgentService forDeliveryRecovery(AgentRunner runner, AgentModel model, CodeWorkspace workspace,
            CodeDeliveryRecoveryState recovery) {
        return forDeliveryRecovery(runner, model, workspace, recovery, CodeVerificationGuidance.PRODUCT_SCOPE);
    }

    public static CodeAgentService forDeliveryRecovery(AgentRunner runner, AgentModel model, CodeWorkspace workspace,
            CodeDeliveryRecoveryState recovery, CodeVerificationGuidance verificationGuidance) {
        return new CodeAgentService(runner, model, workspace, Objects.requireNonNull(recovery, "recovery"),
                Objects.requireNonNull(verificationGuidance, "verificationGuidance"), false);
    }

    /**
     * Validates the exact opening workspace before a Host constructs a Provider handle.
     *
     * <p>{@link #forDeliveryRecovery(AgentRunner, AgentModel, CodeWorkspace,
     * CodeDeliveryRecoveryState)} repeats this check so direct callers cannot bypass it.</p>
     *
     * @param workspace freshly opened bounded workspace
     * @param recovery exact state published by the prior partial delivery
     * @throws IllegalStateException when any opening workspace fact drifted
     */
    public static void requireDeliveryRecoveryWorkspace(CodeWorkspace workspace, CodeDeliveryRecoveryState recovery) {
        requireExactRecoveryBaseline(Objects.requireNonNull(workspace, "workspace"),
                Objects.requireNonNull(recovery, "recovery"));
    }

    /**
     * Starts the single coding task and preserves its live Runtime surface.
     *
     * @param request unprivileged task input
     * @return live controls/events plus an authoritative product outcome
     * @throws IllegalStateException when this service already admitted a task
     */
    public CodeAgentRun start(AgentRequest request) {
        synchronized (admissionLock) {
            Objects.requireNonNull(request, "request");
            if (admissionClosed) {
                throw new IllegalStateException("CodeAgentService no longer admits tasks");
            }
            if (!started.compareAndSet(false, true)) {
                throw new IllegalStateException("CodeAgentService admits exactly one coding task");
            }
            try {
                String changeInputId = workspaceChangesAllowed ? CodeVerificationFinalizationGate.requestedChangeInput(request) : null;
                AgentRunHandle handle = runner.start(agent, CodeVerificationFinalizationGate.bindDeliveryInput(request, changeInputId));
                activeRunId = handle.id().value();
                // A Runtime result can already be complete while an interrupted
                // command still owns its settlement section. Never wait for that
                // section while holding admission or on the Runtime completion thread.
                CompletionStage<CodeRunOutcome> outcome = handle.result().thenApplyAsync(result -> assess(result, changeInputId));
                admittedRun = new CodeAgentRun(handle, outcome);
                return admittedRun;
            } catch (RuntimeException notAdmitted) {
                started.set(false);
                throw notAdmitted;
            }
        }
    }

    /**
     * Atomically prevents later starts and returns any admitted run to its
     * resource owner. This also covers callers using the headless service
     * directly instead of a Product Host's start wrapper.
     */
    public Optional<CodeAgentRun> stopAdmission() {
        synchronized (admissionLock) {
            admissionClosed = true;
            return Optional.ofNullable(admittedRun);
        }
    }

    /**
     * Starts the single coding task and derives a product outcome asynchronously.
     *
     * @param request unprivileged task input
     * @return terminal evidence-backed product outcome
     * @throws IllegalStateException when this service already admitted a task
     */
    public CompletionStage<CodeRunOutcome> runAsync(AgentRequest request) {
        return start(request).outcome();
    }

    /**
     * Runs the single coding task synchronously.
     *
     * @param request unprivileged task input
     * @return terminal evidence-backed product outcome
     */
    public CodeRunOutcome run(AgentRequest request) {
        return runAsync(request).toCompletableFuture().join();
    }

    /**
     * Returns exact outstanding-change evidence after the product outcome has been assessed.
     *
     * <p>An empty result means no complete, bounded outstanding change can be recovered. Hosts
     * should retain prior persisted state when the terminal outcome is UNKNOWN.</p>
     *
     * @return a restart-safe recovery state when complete outstanding changes remain
     */
    public Optional<CodeDeliveryRecoveryState> deliveryRecoveryState() {
        return Optional.ofNullable(recoveryOutput);
    }

    /**
     * Reads one bounded, digest-verified page from an advertised artifact.
     * Artifact content remains readable after Runtime completion and workspace
     * close until its configured retention expires.
     *
     * @param uri opaque {@code artifact://} identity
     * @param offset zero-based retained-byte offset
     * @param maxBytes maximum returned bytes in {@code [1, 1048576]}
     * @return integrity-bound artifact page
     */
    public CodeArtifactPage readArtifact(String uri, long offset, int maxBytes) {
        return workspace.readArtifact(uri, offset, maxBytes);
    }

    /**
     * Returns Java-authoritative terminal changed-file and patch-artifact facts.
     *
     * @return immutable terminal diff entries, empty before terminal assessment
     */
    public List<CodeWorkspaceDiffEntry> workspaceDiff() {
        return workspaceDiff;
    }

    /**
     * Returns one Java-authoritative, internally consistent workspace Diff
     * snapshot for the active or terminal task.
     *
     * <p>During execution this preferentially reuses the workspace snapshot
     * that already crossed the Product Host's delivery-checkpoint durability
     * barrier. The browser never computes change identity or walks the
     * workspace. Repeated reads of the same workspace digest reuse the same
     * patch artifacts.</p>
     *
     * @return immutable current change and patch facts
     */
    public synchronized WorkspaceDiffSnapshot workspaceDiffSnapshot() {
        WorkspaceDiffSnapshot terminal = terminalWorkspaceDiff;
        if (terminal != null) {
            return terminal;
        }
        String runId = activeRunId;
        if (runId == null) {
            throw new IllegalStateException("Workspace Diff is unavailable before task admission");
        }
        ProductSnapshot snapshot = workspace.latestDeliveryCheckpointSnapshot().orElseGet(workspace::productSnapshot);
        return captureWorkspaceDiff(snapshot, runId, !snapshot.currentTree().complete());
    }

    private CodeRunOutcome assess(AgentResult runtime, String changeInputId) {
        ProductSnapshot snapshot;
        WorkspaceDiffSnapshot diffSnapshot;
        synchronized (this) {
            snapshot = workspace.settledProductSnapshot();
            diffSnapshot = captureWorkspaceDiff(snapshot, runtime.runId().value(), false);
            terminalWorkspaceDiff = diffSnapshot;
        }
        boolean readOnly = workspace.readOnly();
        ChangeSet changes = diffSnapshot.changes();
        List<CodeWorkspaceDiffEntry> exactDiff = diffSnapshot.entries();
        workspaceDiff = exactDiff;
        boolean changeEvidenceComplete = !snapshot.changedFilesTruncated() && snapshot.currentTree().complete();
        boolean evidenceComplete = changeEvidenceComplete && !snapshot.commandsTruncated();
        boolean observedChanges = !changes.files().isEmpty() || snapshot.unlistedChangeObserved();
        boolean unresolvedUnknown = hasUnresolvedUnknown(snapshot);
        VerificationRelation relation = relation(snapshot.verificationRelation());
        if (unresolvedUnknown) {
            relation = VerificationRelation.UNKNOWN;
        }
        boolean noChangedDelivery = !changes.present();
        boolean scopeComplete = readOnly || noChangedDelivery
                ? noChangedDelivery && evidenceComplete
                : !snapshot.changedFilesTruncated()
                && CodeDeliveryEvidence.validationCoversChanges(snapshot.verifiedKind(), snapshot.verifiedScopePaths(),
                        changes.files().keySet());
        VerificationReport verification = new VerificationReport(!readOnly && !noChangedDelivery,
                (readOnly || noChangedDelivery) && !unresolvedUnknown ? VerificationRelation.NONE : relation,
                readOnly || noChangedDelivery ? "NONE" : snapshot.verifiedKind(),
                readOnly || noChangedDelivery ? "" : snapshot.verifiedCommandDigest(),
                readOnly || noChangedDelivery ? "" : snapshot.verifiedWorkspaceDigest(), snapshot
                    .currentTree()
                    .digest(), readOnly || noChangedDelivery ? List.of() : snapshot.verifiedScopePaths(), scopeComplete,
                evidenceComplete && !unresolvedUnknown, verificationAttempts(snapshot.commands()));
        ExecutionEvidence execution = executionEvidence(snapshot);
        List<ArtifactEvidence> artifacts = new ArrayList<>(artifacts(snapshot.commands()));
        exactDiff
            .stream()
            .filter(CodeWorkspaceDiffEntry::patchAvailable)
            .map(entry -> new ArtifactEvidence(entry.patchUri(), "diff", "", entry.patchDigest(), entry.patchBytes(),
                    false))
            .forEach(artifacts::add);
        artifacts = List.copyOf(artifacts);

        Status status;
        String reasonCode;
        String explanation;
        if (unknownDeliveryOutcome(runtime.termination(), observedChanges) || unresolvedUnknown) {
            status = Status.UNKNOWN;
            reasonCode = "code.operation-outcome-unknown";
            explanation = "At least one external operation or recovery outcome is unresolved";
            if (runtime.termination() == RunTermination.MODEL_OUTCOME_UNKNOWN && !unresolvedUnknown) {
                explanation = changeEvidenceComplete
                        ? "The model request outcome is unknown. The workspace comparison found no file changes."
                        : "The model request outcome is unknown. The workspace comparison is incomplete.";
                if (!execution.complete()) {
                    explanation += " Command execution evidence is incomplete.";
                } else if (execution.commandOccurrences().isEmpty()) {
                    explanation += " No workspace command dispatch was recorded.";
                }
            }
        } else if (runtime.termination() == RunTermination.COMPLETED && observedChanges && verification.admitted()) {
            status = Status.COMPLETED;
            reasonCode = "code.completed";
            explanation = "The current change is bound to complete validation evidence";
        } else if (runtime.termination() == RunTermination.COMPLETED && !changes.present()
                && verification.scopeComplete() && verification.evidenceComplete()) {
            status = Status.ANSWERED;
            if (CodeVerificationFinalizationGate.currentChangeInput(runtime.messages(), changeInputId)) {
                reasonCode = "code.requested-change-not-observed";
                explanation = "No workspace change was observed for the requested implementation. Determining whether "
                        + "the requested behavior already existed requires evidence specific to this task.";
            } else {
                reasonCode = "code.answered";
                explanation = "The final response completed with complete evidence that no workspace change was made";
            }
        } else if (runtime.termination() == RunTermination.COMPLETED) {
            status = Status.PARTIAL;
            reasonCode = observedChanges ? "code.verification-required" : "code.answer-evidence-incomplete";
            explanation = observedChanges
                    ? "The Runtime completed, but current validation evidence is missing or stale"
                    : "The Runtime completed, but complete no-change workspace evidence is unavailable";
        } else if (runtime.termination() == RunTermination.CANCELLED) {
            status = Status.CANCELLED;
            reasonCode = "code.runtime-cancelled";
            explanation = "The operator cancelled the Runtime before the coding task completed";
        } else if (observedChanges) {
            status = Status.PARTIAL;
            reasonCode = "code.runtime-incomplete-with-changes";
            explanation = "The Runtime stopped after making a workspace change";
        } else {
            status = Status.FAILED;
            reasonCode = "code.runtime-incomplete";
            explanation = changeEvidenceComplete ? "The Runtime stopped without an observed workspace change"
                    : "The Runtime stopped with an incomplete workspace comparison";
        }
        CodeRunOutcome outcome =
                new CodeRunOutcome(status, reasonCode, explanation, runtime, changes, verification, execution, artifacts);
        recoveryOutput = recoveryState(snapshot, changes).orElse(null);
        return outcome;
    }

    private WorkspaceDiffSnapshot captureWorkspaceDiff(ProductSnapshot snapshot, String runId,
            boolean additionallyTruncated) {
        Map<String, String> mergedFiles = CodeDeliveryEvidence.mergedChanges(workspace, snapshot, recoveryInput);
        ChangeSet changes = new ChangeSet(mergedFiles, snapshot.changedFilesTruncated());
        boolean truncated = changes.truncated() || additionallyTruncated;
        WorkspaceDiffSnapshot cached = liveWorkspaceDiff;
        if (cached != null && cached.workspaceDigest().equals(snapshot.currentTree().digest())
                && cached.changes().equals(changes) && cached.truncated() == truncated) {
            return cached;
        }
        Map<String, String> diffBaselines = new LinkedHashMap<>(workspace.openingFileStates(changes.files().keySet()));
        if (recoveryInput != null) {
            recoveryInput
                .originalFiles()
                .forEach((path, digest) -> {
                    if (changes.files().containsKey(path)) {
                        diffBaselines.put(path, digest);
                    }
                });
        }
        List<CodeWorkspaceDiffEntry> entries = workspace.workspaceDiff(changes, Map.copyOf(diffBaselines),
                recoveryInput == null ? Map.of() : recoveryInput.originalDisplayTexts(), runId);
        WorkspaceDiffSnapshot captured =
                new WorkspaceDiffSnapshot(snapshot.currentTree().digest(), changes, entries, truncated);
        liveWorkspaceDiff = captured;
        return captured;
    }

    /**
     * One immutable Diff page source. The workspace digest is an internal
     * snapshot identity; clients receive only bounded changed-file facts.
     */
    public record WorkspaceDiffSnapshot(String workspaceDigest, ChangeSet changes, List<CodeWorkspaceDiffEntry> entries,
            boolean truncated) {
        public WorkspaceDiffSnapshot {
            Objects.requireNonNull(workspaceDigest, "workspaceDigest");
            Objects.requireNonNull(changes, "changes");
            entries = List.copyOf(entries);
            if (!workspaceDigest.matches("[a-f0-9]{64}")) {
                throw new IllegalArgumentException("workspaceDigest must be lowercase SHA-256");
            }
            Map<String, String> exact = new LinkedHashMap<>();
            for (CodeWorkspaceDiffEntry entry : entries) {
                if (exact.put(entry.path(), entry.currentDigest()) != null) {
                    throw new IllegalArgumentException("Workspace Diff paths must be unique");
                }
            }
            if (!exact.equals(changes.files())) {
                throw new IllegalArgumentException("Workspace Diff entries must exactly match the change set");
            }
            if (changes.truncated() && !truncated) {
                throw new IllegalArgumentException("A truncated change set requires a truncated Diff snapshot");
            }
        }
    }

    private Optional<CodeDeliveryRecoveryState> recoveryState(ProductSnapshot snapshot, ChangeSet changes) {
        if (changes.truncated() || !snapshot.currentTree().complete() || !changes.present()) {
            return Optional.empty();
        }
        LinkedHashMap<String, String> originals =
                recoveryInput == null ? new LinkedHashMap<>() : new LinkedHashMap<>(recoveryInput.originalFiles());
        workspace.openingFileStates(changes.files().keySet()).forEach(originals::putIfAbsent);
        originals.keySet().retainAll(changes.files().keySet());
        Map<String, String> originalTexts = CodeDeliveryRecoveryState.mergeDisplayTexts(recoveryInput == null
                ? Map.of()
                : recoveryInput.originalDisplayTexts(), workspace.openingDisplayTexts(changes.files().keySet()),
                originals);
        return Optional.of(
                workspace.recoveryState(snapshot, originals, changes.files(), originalTexts, recoveryInput));
    }

    /** Returns whether a stopped delivery can still be projected from the live workspace. */
    public static boolean matchesDeliveryRecoveryWorkspace(CodeWorkspace workspace, CodeDeliveryRecoveryState recovery) {
        WorkspaceEvidence.TreeSnapshot opening = workspace.openingTreeSnapshot();
        return opening.complete() && opening.digest().equals(recovery.expectedWorkspaceDigest())
                && workspace.openingFileStates(recovery.expectedFiles().keySet()).equals(recovery.expectedFiles());
    }

    private static void requireExactRecoveryBaseline(CodeWorkspace workspace, CodeDeliveryRecoveryState recovery) {
        if (!matchesDeliveryRecoveryWorkspace(workspace, recovery)) {
            throw new IllegalStateException(
                    "Delivery recovery refused because the workspace drifted from its exact partial-delivery state");
        }
        if (workspace.readOnly()) {
            throw new IllegalStateException("Delivery recovery requires a writable workspace run");
        }
    }

    private ExecutionEvidence executionEvidence(ProductSnapshot snapshot) {
        List<Map<String, Object>> occurrences = new ArrayList<>();
        boolean complete = !snapshot.commandsTruncated();
        for (Map<String, Object> command : snapshot.commands()) {
            Object settlement = command.get("settlement");
            if (settlement instanceof Map<?, ?> settlementFacts
                    && String.valueOf(settlementFacts.get("dispatchStatus")).equals("NOT_DISPATCHED")) {
                continue;
            }
            Object facts = command.get("execution");
            if (!(facts instanceof Map<?, ?> executionFacts)) {
                complete = false;
                continue;
            }
            Map<String, Object> occurrence = new LinkedHashMap<>();
            occurrence.put("toolCallId", String.valueOf(command.getOrDefault("toolCallId", "")));
            occurrence.put("commandDigest", String.valueOf(command.getOrDefault("commandDigest", "")));
            executionFacts.forEach((key, value) -> occurrence.put(String.valueOf(key), value));
            // Only the command observation can establish the root process exit code.
            occurrence.remove("exitCode");
            if (settlement instanceof Map<?, ?> settlementFacts) {
                occurrence.put("settlement", Map.copyOf(settlementFacts));
                if ("DISPATCHED".equals(settlementFacts.get("dispatchStatus"))
                        && Boolean.TRUE.equals(settlementFacts.get("rootExited"))) {
                    Integer exitCode = integer(command.get("exitCode"));
                    if (exitCode != null && exitCode != -1) {
                        occurrence.put("exitCode", exitCode);
                    }
                }
            } else {
                complete = false;
            }
            occurrences.add(Map.copyOf(occurrence));
        }
        return new ExecutionEvidence(workspace.readOnly() ? "READ_ONLY" : "WORKSPACE_WRITE", occurrences, complete);
    }

    private static boolean unknownDeliveryOutcome(RunTermination termination, boolean observedChanges) {
        if (termination == RunTermination.TOOL_OUTCOME_UNKNOWN || termination == RunTermination.HOST_FAILURE) {
            return true;
        }
        // A lost Provider response can leave billing or conversation progress
        // unknown without making an already observed workspace mutation
        // unknown. Preserve that causal distinction: a known change is a
        // recoverable partial delivery, while a no-change turn remains UNKNOWN.
        return termination == RunTermination.MODEL_OUTCOME_UNKNOWN && !observedChanges;
    }

    private static VerificationRelation relation(String value) {
        try {
            return VerificationRelation.valueOf(value);
        } catch (IllegalArgumentException invalid) {
            return VerificationRelation.UNKNOWN;
        }
    }

    private static boolean hasUnresolvedUnknown(ProductSnapshot snapshot) {
        for (Map<String, Object> recovery : snapshot.patchRecovery()) {
            if ("UNKNOWN".equals(String.valueOf(recovery.get("state")))) {
                return true;
            }
        }
        for (Map<String, Object> command : snapshot.commands()) {
            Object value = command.get("settlement");
            if (!(value instanceof Map<?, ?> settlement)) {
                continue;
            }
            String stage = String.valueOf(settlement.get("stage"));
            String dispatch = String.valueOf(settlement.get("dispatchStatus"));
            String process = String.valueOf(settlement.get("processStatus"));
            if (stage.equals("UNKNOWN_AFTER_DISPATCH") || stage.equals("DISPATCH_OUTCOME_UNKNOWN")
                    || dispatch.equals("UNKNOWN") || process.equals("TERMINATION_UNPROVEN")) {
                return true;
            }
        }
        return false;
    }

    private static List<ArtifactEvidence> artifacts(List<Map<String, Object>> commands) {
        Map<String, ArtifactEvidence> found = new LinkedHashMap<>();
        for (Map<String, Object> command : commands) {
            String toolCallId = string(command.get("toolCallId"));
            collectArtifact(found, "stdout", toolCallId, command.get("stdout"));
            collectArtifact(found, "stderr", toolCallId, command.get("stderr"));
        }
        return List.copyOf(new ArrayList<>(found.values()));
    }

    private static List<VerificationAttempt> verificationAttempts(List<Map<String, Object>> commands) {
        List<VerificationAttempt> attempts = new ArrayList<>();
        for (Map<String, Object> command : commands) {
            if (!(command.get("verification") instanceof Map<?, ?> verification)
                    || !Boolean.TRUE.equals(verification.get("candidate"))) {
                continue;
            }
            String toolCallId = string(command.get("toolCallId"));
            String displayCommand = string(command.get("command"));
            if (toolCallId.isBlank() || displayCommand.isBlank()) {
                continue;
            }
            Integer exitCode = integer(command.get("exitCode"));
            VerificationAttemptOutcome outcome = commandOutcome(command, verification, exitCode);
            List<String> artifactUris = new ArrayList<>();
            collectArtifactUri(artifactUris, command.get("stdout"));
            collectArtifactUri(artifactUris, command.get("stderr"));
            attempts.add(
                    new VerificationAttempt(toolCallId, displayCommand,
                            Boolean.TRUE.equals(command.get("commandTruncated")), outcome, exitCode,
                            number(command.get("durationMillis")), string(verification.get("kind")),
                            string(command.get("commandDigest")), string(verification.get("reasonCode")),
                            string(verification.get("explanation")), artifactUris));
        }
        int start = Math.max(0, attempts.size() - 16);
        return List.copyOf(attempts.subList(start, attempts.size()));
    }

    private static VerificationAttemptOutcome commandOutcome(Map<String, Object> command, Map<?, ?> verification,
            Integer exitCode) {
        if (commandSettlementUnknown(command)) {
            return VerificationAttemptOutcome.UNKNOWN;
        }
        if (Boolean.TRUE.equals(verification.get("accepted"))) {
            return VerificationAttemptOutcome.PASSED;
        }
        if (Boolean.FALSE.equals(command.get("started")) || command.containsKey("failure")
                || exitCode != null && exitCode != 0) {
            return VerificationAttemptOutcome.FAILED;
        }
        return VerificationAttemptOutcome.NOT_ACCEPTED;
    }

    private static boolean commandSettlementUnknown(Map<String, Object> command) {
        if (!(command.get("settlement") instanceof Map<?, ?> settlement)) {
            return false;
        }
        String stage = string(settlement.get("stage"));
        String dispatch = string(settlement.get("dispatchStatus"));
        String process = string(settlement.get("processStatus"));
        return stage.equals("UNKNOWN_AFTER_DISPATCH") || stage.equals("DISPATCH_OUTCOME_UNKNOWN")
                || dispatch.equals("UNKNOWN") || process.equals("TERMINATION_UNPROVEN");
    }

    private static void collectArtifactUri(List<String> found, Object value) {
        if (!(value instanceof Map<?, ?> output)) {
            return;
        }
        String uri = string(output.get("artifact"));
        if (uri.startsWith("artifact://") && !found.contains(uri)) {
            found.add(uri);
        }
    }

    private static Integer integer(Object value) {
        if (!(value instanceof Number number)) {
            return null;
        }
        try {
            return new BigDecimal(number.toString()).intValueExact();
        } catch (ArithmeticException invalid) {
            return null;
        }
    }

    private static String string(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static void collectArtifact(Map<String, ArtifactEvidence> found, String stream, String toolCallId,
            Object value) {
        if (!(value instanceof Map<?, ?> output)) {
            return;
        }
        Object artifactValue = output.get("artifact");
        String uri = artifactValue == null ? "" : String.valueOf(artifactValue);
        if (!uri.startsWith("artifact://")) {
            return;
        }
        Object digestValue = output.get("artifactDigest");
        String digest = digestValue == null ? "" : String.valueOf(digestValue);
        long size = number(output.get("artifactSizeBytes"));
        boolean truncated = Boolean.TRUE.equals(output.get("artifactTruncated"));
        found.putIfAbsent(uri, new ArtifactEvidence(uri, stream, toolCallId, digest, size, truncated));
    }

    private static long number(Object value) {
        if (value == null) {
            return 0L;
        }
        if (!(value instanceof Number number) || number instanceof Float || number instanceof Double
                || number instanceof BigDecimal) {
            throw new IllegalArgumentException("Artifact size must be an exact integer");
        }
        try {
            return new BigDecimal(number.toString()).longValueExact();
        } catch (ArithmeticException invalid) {
            throw new IllegalArgumentException("Artifact size is outside the 64-bit integer range", invalid);
        }
    }
}
