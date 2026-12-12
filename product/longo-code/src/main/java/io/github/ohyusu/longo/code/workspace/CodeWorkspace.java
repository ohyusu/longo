package io.github.ohyusu.longo.code.workspace;

import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.context.WorkspaceEnvironmentContextContributor;
import io.github.ohyusu.longo.code.context.RepositoryInstructionsContextContributor;
import io.github.ohyusu.longo.code.context.RepositoryInstructionsScopeProjector;
import io.github.ohyusu.longo.code.execution.FaultInjector;
import io.github.ohyusu.longo.code.execution.CommandTool;
import io.github.ohyusu.longo.code.CodeVerificationGuidance;
import io.github.ohyusu.longo.code.execution.CommandRunner;
import io.github.ohyusu.longo.code.execution.OciResourceLimits;
import io.github.ohyusu.longo.code.evidence.CodeArtifactPage;
import io.github.ohyusu.longo.code.evidence.CodeDeliveryRecoveryState;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import io.github.ohyusu.longo.code.evidence.CodeUnifiedPatch;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.harness.context.ContextContributor;
import io.github.ohyusu.longo.harness.context.ContextProjector;
import io.github.ohyusu.longo.code.workspace.ArtifactStore.FileArtifactStore;
import io.github.ohyusu.longo.code.workspace.ArtifactStore.ArtifactKind;
import io.github.ohyusu.longo.code.workspace.ArtifactStore.ArtifactProvenance;
import io.github.ohyusu.longo.code.workspace.ArtifactStore.ArtifactRef;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A bounded set of workspace tools for a local coding agent.
 *
 * <p>The workspace is a product boundary, not a Runtime concept. All
 * model-supplied filesystem-tool paths are relative to {@link #root()},
 * symbolic links are rejected, and writes require content preconditions.
 * Command working directories, environments, time and output are bounded. The
 * default host-process runner is explicitly unconfined. Product hosts can select
 * the platform-native local sandbox via {@link Builder#isolateCommandsLocally()}
 * or the fixed digest-pinned OCI command boundary via
 * {@link Builder#isolateCommandsInContainer(Path, String, String)} or its
 * fixed-workspace-path overload. Path checks
 * alone do not replace OS isolation against a hostile process that concurrently
 * rewrites directory entries.
 * Direct Git publication commands are rejected as a guardrail, not as a
 * security boundary. Hosts retain responsibility for sandboxing, tool policy
 * and approval.</p>
 */
public final class CodeWorkspace implements AutoCloseable {
    private static final int MAX_DIFF_TEXT_FILE_BYTES = 512 * 1_024;
    private static final int MAX_DIFF_LINES = 50_000;
    /**
     * Capability required by {@code read_file}, {@code read_files}, {@code list_files} and {@code search_files}.
     */
    public static final String READ_CAPABILITY = "workspace.read";
    /**
     * Capability required by {@code edit_file}, {@code write_file} and {@code apply_patch}.
     */
    public static final String WRITE_CAPABILITY = "workspace.write";
    /**
     * Capability required by {@code run_command}.
     */
    public static final String COMMAND_CAPABILITY = "workspace.command";
    private static final Set<String> DEFAULT_ENVIRONMENT = Set.of("JAVA_HOME", "LANG", "LC_ALL", "PATH");
    private static final Duration DEFAULT_ARTIFACT_RETENTION = Duration.ofDays(7);
    private final WorkspacePaths paths;
    private final Path artifactDirectory;
    private final Path executionHome;
    private final Path executionTemporaryDirectory;
    private final Path executionControlDirectory;
    private final boolean shellEnabled;
    private final Set<String> environmentVariables;
    private final Duration maximumCommandDuration;
    private final RepositoryInstructionsContextContributor repositoryInstructions;
    private final WorkspaceEnvironmentContextContributor executionEnvironment;
    private final WorkspaceEvidence evidence;
    private final WorkspaceMutationEvidence mutationEvidence = new WorkspaceMutationEvidence();
    private final FileArtifactStore artifacts;
    private final PatchJournal patchJournal;
    private volatile List<PatchJournal.RecoveryReport> recovery;
    private final boolean readOnly;
    private final CommandRunner commandRunner;
    private final FaultInjector faults;
    private final DeliveryRecoveryCheckpoint deliveryRecoveryCheckpoint;
    private volatile WorkspaceEvidence.ProductSnapshot latestDeliveryCheckpointSnapshot;
    private final CodeEditingProtocol editingProtocol;
    private final List<Tool> tools;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean mutationAdmissionClosed = new AtomicBoolean();
    private final Object mutationLock = new Object();
    // Guarded by mutationLock. A timeout or a missing dispatch receipt does not
    // prove that an external command can no longer mutate this workspace.
    private boolean commandSettlementUnconfirmed;

    private CodeWorkspace(Builder builder) throws IOException {
        this.paths = WorkspacePaths.open(builder.root);
        this.faults = builder.faults;
        this.deliveryRecoveryCheckpoint = builder.deliveryRecoveryCheckpoint;
        this.editingProtocol = builder.editingProtocol;
        this.shellEnabled = builder.shellEnabled;
        this.environmentVariables = Set.copyOf(builder.environmentVariables);
        this.maximumCommandDuration = builder.maximumCommandDuration;
        // Reopening a proof is a pure admission check. Do it before creating any
        // artifacts, capturing project instructions, or recovering the workspace.
        CommandRunner preparedRunner = builder.commandBoundary == CommandBoundary.PREPARED_OCI
                ? openPreparedRunner(builder, paths) : null;
        this.artifactDirectory = prepareArtifactDirectory(builder.artifactDirectory);
        this.repositoryInstructions = RepositoryInstructionsContextContributor.capture(paths, artifactDirectory);
        this.executionHome = privateDirectory(artifactDirectory.resolve("execution-home"));
        this.executionTemporaryDirectory = privateDirectory(artifactDirectory.resolve("execution-tmp"));
        this.executionControlDirectory = privateDirectory(artifactDirectory.resolve("execution-control"));
        this.readOnly = builder.readOnly;
        if (builder.recoverableExecution && builder.artifactDirectory == null) {
            throw new IOException("Recoverable execution requires a persistent host-owned artifact directory");
        }
        WorkspaceEvidence restoredEvidence = null;
        if (builder.recoverableExecution
                && (builder.restoringExecution
                || Files.exists(artifactDirectory.resolve("workspace-evidence.initialized"), LinkOption.NOFOLLOW_LINKS)
                || Files.exists(artifactDirectory.resolve("workspace-evidence.checkpoint"), LinkOption.NOFOLLOW_LINKS))) {
            // Corrupt or missing Prepared evidence must fail before even an OCI
            // setup probe can dispatch against this workspace.
            restoredEvidence = WorkspaceEvidenceCheckpoint.open(paths, artifactDirectory, faults,
                    builder.restoringExecution);
        }
        CommandRunner selectedRunner = switch (builder.commandBoundary) {
            case UNCONFINED -> builder.commandsDisabled ? CommandRunner.disabled() : CommandRunner.unconfinedHost();
            case LOCAL_SANDBOX -> CommandRunner.localSandbox(paths.root(), executionHome, executionTemporaryDirectory,
                    executionControlDirectory);
            case OCI -> CommandRunner.oci(builder.containerRuntime, builder.containerImage, builder.containerPlatform,
                    builder.containerWorkspacePath, paths.root(), executionHome, executionTemporaryDirectory,
                    executionControlDirectory, builder.containerResources);
            case PREPARED_OCI -> Objects.requireNonNull(preparedRunner);
        };
        this.commandRunner = builder.commandsDisabled ? selectedRunner.withoutDispatch() : selectedRunner;
        if (builder.recoverableExecution) {
            commandRunner.requireRecoverableExecutionDomain();
            commandRunner.recoverExecutionDomains();
        }
        this.executionEnvironment = WorkspaceEnvironmentContextContributor.capture(paths.root(), environmentVariables,
                commandRunner.configuredEvidence(), shellEnabled);
        this.artifacts = new FileArtifactStore(artifactDirectory, Clock.systemUTC(), builder.artifactRetention, faults);
        this.patchJournal = new PatchJournal(paths, artifacts, artifactDirectory, faults);
        // Validate the original durable baseline before patch recovery can write.
        if (builder.recoverableExecution && restoredEvidence == null) {
            restoredEvidence = WorkspaceEvidenceCheckpoint.open(paths, artifactDirectory, faults, false);
        }
        this.recovery = patchJournal.recover();
        this.evidence = restoredEvidence == null
                ? WorkspaceEvidence.capture(paths, artifactDirectory, faults)
                : restoredEvidence;
        this.evidence.patchRecovery(recovery);
        List<Tool> configuredTools = new ArrayList<>();
        configuredTools.add(WorkspaceTools.readFile(this));
        configuredTools.add(WorkspaceTools.readFiles(this));
        configuredTools.add(WorkspaceTools.listFiles(this));
        configuredTools.add(WorkspaceTools.searchFiles(this));
        if (editingProtocol == CodeEditingProtocol.LARK_APPLY_PATCH) {
            configuredTools.add(WorkspaceTools.canonicalApplyPatch(this));
        } else {
            configuredTools.add(WorkspaceTools.editFile(this));
            configuredTools.add(WorkspaceTools.writeFile(this));
            configuredTools.add(WorkspaceTools.applyPatch(this));
        }
        configuredTools.add(CommandTool.create(this, builder.verificationGuidance));
        this.tools = List.copyOf(configuredTools);
    }

    /**
     * Opens a workspace with shell mode disabled and a private temporary
     * artifact directory.
     *
     * @param root existing workspace directory
     * @return a bounded coding workspace
     * @throws IOException when the workspace cannot be resolved
     */
    public static CodeWorkspace open(Path root) throws IOException {
        return builder(root).build();
    }

    /**
     * Starts configuration for an existing workspace.
     *
     * @param root existing workspace directory
     * @return workspace builder
     */
    public static Builder builder(Path root) {
        return new Builder(root);
    }

    /**
     * @return canonical workspace root
     */
    public Path root() {
        return paths.root();
    }

    /**
     * Returns the directory containing bounded command-output artifacts.
     * The directory is intentionally not deleted on close so evidence remains
     * inspectable by the host.
     *
     * @return canonical artifact directory
     */
    public Path artifactDirectory() {
        return artifactDirectory;
    }

    /**
     * Returns the model-facing tools in stable order. The batch read tool is
     * intentionally Product Code-owned and does bounded internal parallelism.
     *
     * @return immutable tool list
     */
    public List<Tool> tools() {
        return tools;
    }

    /**
     * Binds complete-replacement evidence to the exact requests seen by this model.
     * Rebinding a model already bound to this workspace is idempotent. Custom model
     * candidates must also use this binding; direct tool use without a model request
     * cannot authorize replacement of an existing file.
     *
     * @param model original logical model entry, outside physical-attempt decorators
     * @return transparent model binding retaining optional model-attempt evidence
     */
    public AgentModel bindModel(AgentModel model) {
        requireOpen();
        return mutationEvidence.bind(model);
    }

    /**
     * Returns the exact Provider-evidenced editing protocol frozen into this
     * workspace's Tool catalog.
     *
     * @return one task-scoped editing protocol
     */
    public CodeEditingProtocol editingProtocol() {
        return editingProtocol;
    }

    /**
     * Returns the immutable, bounded snapshot of workspace repository instructions
     * captured when this task workspace opened. The source labels raw
     * content untrusted and ephemeral; hosts should bind it through Runtime
     * context rather than promote repository content into Agent instructions.
     *
     * @return task-scoped repository instruction context
     */
    public ContextContributor repositoryInstructionsContextSource() {
        requireOpen();
        return repositoryInstructions;
    }

    /**
     * Returns the task-scoped projection that adds nested repository instructions only after a
     * completed workspace Tool touches the corresponding subtree.
     *
     * @return scoped repository instruction projection
     */
    public ContextProjector repositoryInstructionsContextProjector() {
        requireOpen();
        return new RepositoryInstructionsScopeProjector(repositoryInstructions);
    }

    /**
     * Returns a bounded snapshot of non-secret Host and command-environment
     * facts. It is model context only: it neither grants authority nor claims
     * that a command or toolchain will succeed.
     *
     * @return task-scoped execution-environment context
     */
    public ContextContributor executionEnvironmentContextSource() {
        requireOpen();
        return executionEnvironment;
    }

    /**
     * Returns the workspace and Git baseline captured before tool execution.
     *
     * @return JSON evidence
     */
    public String baselineJson() {
        return evidence.baselineJson();
    }

    /**
     * Returns a point-in-time evidence snapshot including changed paths,
     * commands, their bounded artifacts and the remaining Git state.
     *
     * @return JSON evidence
     */
    public String evidenceJson() {
        requireOpen();
        return evidence.snapshotJson(paths);
    }

    /**
     * Reads a bounded page from one opaque command-output artifact. The store
     * resolves only the random artifact identity, revalidates metadata, expiry,
     * file identity, complete size and SHA-256, and never accepts a host path.
     *
     * @param uri opaque {@code artifact://} identity
     * @param offset zero-based retained-byte offset
     * @param maxBytes maximum returned bytes in {@code [1, 1048576]}
     * @return one immutable verified page
     * @throws IllegalArgumentException for an invalid, missing, expired,
     *     corrupted or out-of-range artifact
     */
    public CodeArtifactPage readArtifact(String uri, long offset, int maxBytes) {
        if (offset < 0) {
            throw new IllegalArgumentException("Artifact offset must be non-negative");
        }
        if (maxBytes < 1 || maxBytes > 1_048_576) {
            throw new IllegalArgumentException("maxBytes must be in [1, 1048576]");
        }
        try {
            ArtifactStore.ArtifactMetadata metadata = artifacts.resolve(uri);
            long total = metadata.ref().sizeBytes();
            if (offset > total) {
                throw new IllegalArgumentException("Artifact offset is out of bounds");
            }
            int length = Math.toIntExact(Math.min(maxBytes, total - offset));
            ArtifactStore.ArtifactContent content =
                    artifacts.read(metadata.ref(), new ArtifactStore.ArtifactRange(offset, length));
            return new CodeArtifactPage(uri, metadata.digest(), total, offset, content.bytes(), content.endOfArtifact());
        } catch (IOException failure) {
            throw new IllegalArgumentException("Could not read artifact", failure);
        }
    }

    /**
     * Prevents future tool calls without deleting evidence artifacts. An
     * already-running call remains governed by its Runtime cancellation and
     * deadline; closing the workspace is not a process-kill operation.
     */
    @Override
    public void close() {
        mutationAdmissionClosed.set(true);
        closed.set(true);
        mutationEvidence.clear();
    }

    /**
     * Stops new mutations while retaining the workspace for already-admitted
     * operations, their recovery checkpoints and terminal Product assessment.
     */
    public void stopMutationAdmission() {
        mutationAdmissionClosed.set(true);
    }

    /**
     * Waits for admitted mutations to leave their settlement section and proves
     * that no command reported an unresolved dispatch or process tree.
     *
     * <p>The Host must stop mutation admission first. Failure retains ownership:
     * an elapsed cleanup deadline is never authority to release a workspace lease.</p>
     *
     * <p>For unconfined and local-sandbox commands, process settlement covers the
     * root and descendants observed by {@code ProcessHandle}, plus output capture.
     * A rapidly reparented background process with redirected output can escape
     * that observation. Filesystem confinement does not prove an empty execution
     * domain; stronger guarantees require a backend that verifies domain cleanup.</p>
     */
    public void awaitMutationSettlement() {
        synchronized (mutationLock) {
            if (!mutationAdmissionClosed.get()) {
                throw new IllegalStateException("Workspace mutation admission is still open");
            }
            if (commandSettlementUnconfirmed) {
                throw new IllegalStateException(
                        "Workspace command settlement is unconfirmed; workspace ownership must be retained");
            }
        }
    }

    /**
     * Called inside the mutation section immediately before crossing command dispatch.
     */
    public void commandDispatchStarted() {
        synchronized (mutationLock) {
            commandSettlementUnconfirmed = true;
        }
    }

    /**
     * Called only when dispatch was rejected or the exact command tree has exited.
     */
    public void commandSettlementConfirmed() {
        synchronized (mutationLock) {
            commandSettlementUnconfirmed = false;
        }
    }

    /**
     * Mutation tools check this while holding {@link #mutationLock()}.
     */
    public void requireMutationOpen() {
        synchronized (mutationLock) {
            requireOpen();
            if (mutationAdmissionClosed.get()) {
                throw new IllegalStateException("Code workspace no longer admits mutations");
            }
            if (commandSettlementUnconfirmed) {
                throw new IllegalStateException("Workspace command settlement is unconfirmed; mutations remain blocked");
            }
        }
    }

    public WorkspacePaths paths() {
        return paths;
    }

    public WorkspaceEvidence evidence() {
        return evidence;
    }

    WorkspaceMutationEvidence mutationEvidence() {
        return mutationEvidence;
    }

    public WorkspaceEvidence.ProductSnapshot productSnapshot() {
        requireOpen();
        return evidence.productSnapshot(paths);
    }

    /**
     * Returns a terminal snapshot after any admitted workspace mutation has left
     * its Product-owned settlement section.
     *
     * <p>Runtime cancellation may complete before an interrupted write tool has
     * terminated its process tree, captured output, recorded the exact command
     * occurrence and published restart-safe recovery evidence. Terminal Product
     * projection must wait for that bounded settlement path; otherwise it can
     * permanently report changed files without the operation that caused them.
     * Active reads continue to use {@link #productSnapshot()} and delivery
     * checkpoints so UI inspection never becomes a second execution barrier.</p>
     *
     * @return one post-settlement workspace and execution-evidence snapshot
     */
    public WorkspaceEvidence.ProductSnapshot settledProductSnapshot() {
        synchronized (mutationLock) {
            return productSnapshot();
        }
    }

    /**
     * Returns the last complete workspace snapshot whose delivery checkpoint
     * crossed the Host durability barrier.
     *
     * <p>This lets a Product surface present live changes without walking the
     * workspace a second time after every settled write. Absence means no
     * durable write checkpoint has been published for this task.</p>
     */
    public Optional<WorkspaceEvidence.ProductSnapshot> latestDeliveryCheckpointSnapshot() {
        requireOpen();
        return Optional.ofNullable(latestDeliveryCheckpointSnapshot);
    }

    public WorkspaceEvidence.TreeSnapshot openingTreeSnapshot() {
        requireOpen();
        return evidence.openingTreeSnapshot();
    }

    public Map<String, String> openingFileStates(Iterable<String> paths) {
        requireOpen();
        return evidence.openingFileStates(paths);
    }

    /**
     * Returns a bounded subset of exact opening UTF-8 texts suitable for a
     * later cumulative Diff. Binary, unsafe, oversized and over-budget files
     * remain digest-only evidence.
     */
    public Map<String, String> openingDisplayTexts(Iterable<String> requestedPaths) {
        requireOpen();
        Objects.requireNonNull(requestedPaths, "requestedPaths");
        List<String> ordered = new ArrayList<>();
        requestedPaths.forEach(ordered::add);
        ordered.sort(String::compareTo);
        LinkedHashMap<String, String> result = new LinkedHashMap<>();
        int totalBytes = 0;
        for (String path : ordered) {
            Optional<String> text = evidence.openingText(path);
            if (text.isEmpty()) {
                continue;
            }
            int bytes = text.orElseThrow().getBytes(StandardCharsets.UTF_8).length;
            if (bytes > CodeDeliveryRecoveryState.MAX_DISPLAY_TEXT_BYTES - totalBytes) {
                continue;
            }
            totalBytes += bytes;
            result.put(path, text.orElseThrow());
        }
        return Map.copyOf(result);
    }

    public List<CodeWorkspaceDiffEntry> workspaceDiff(CodeRunOutcome.ChangeSet changes,
            Map<String, String> baselineDigests, String runId) {
        return workspaceDiff(changes, baselineDigests, Map.of(), runId);
    }

    public List<CodeWorkspaceDiffEntry> workspaceDiff(CodeRunOutcome.ChangeSet changes,
            Map<String, String> baselineDigests, Map<String, String> baselineDisplayTexts, String runId) {
        requireOpen();
        Objects.requireNonNull(changes, "changes");
        Objects.requireNonNull(baselineDigests, "baselineDigests");
        Objects.requireNonNull(baselineDisplayTexts, "baselineDisplayTexts");
        Objects.requireNonNull(runId, "runId");
        List<CodeWorkspaceDiffEntry> result = new ArrayList<>();
        changes
            .files()
            .entrySet()
            .stream()
            .sorted(Map.Entry.comparingByKey())
            .forEach(entry -> result.add(
                    diffEntry(entry.getKey(), baselineDigests.getOrDefault(entry.getKey(), "absent"), entry.getValue(),
                            baselineDisplayTexts, runId)));
        return List.copyOf(result);
    }

    private CodeWorkspaceDiffEntry diffEntry(String path, String baselineDigest, String currentDigest,
            Map<String, String> baselineDisplayTexts, String runId) {
        Optional<String> before;
        if (baselineDigest.equals("absent")) {
            before = Optional.of("");
        } else if (openingFileStates(List.of(path)).get(path).equals(baselineDigest)) {
            before = evidence.openingText(path);
        } else {
            String retained = baselineDisplayTexts.get(path);
            before = retained != null
                    && CodeDigests.sha256(retained.getBytes(StandardCharsets.UTF_8)).equals(baselineDigest)
                    ? Optional.of(retained)
                    : Optional.empty();
        }
        if (before.isEmpty()) {
            return unavailableDiff(path, baselineDigest, currentDigest, CodeWorkspaceDiffEntry.OPENING_CONTENT_UNAVAILABLE,
                    "Original file is binary, unsafe, exceeds the patch bound or was not retained");
        }
        Optional<String> after = currentText(path, currentDigest);
        if (after.isEmpty()) {
            return unavailableDiff(path, baselineDigest, currentDigest, CodeWorkspaceDiffEntry.CURRENT_CONTENT_UNAVAILABLE,
                    "Current file drifted, is binary, unsafe or exceeds the patch bound");
        }
        List<String> original = CodeUnifiedPatch.lines(before.orElseThrow());
        List<String> revised = CodeUnifiedPatch.lines(after.orElseThrow());
        if (original.size() > MAX_DIFF_LINES || revised.size() > MAX_DIFF_LINES) {
            return unavailableDiff(path, baselineDigest, currentDigest, CodeWorkspaceDiffEntry.LINE_BUDGET_EXCEEDED,
                    "File exceeds the bounded line-diff budget");
        }
        try {
            Optional<CodeUnifiedPatch> formatted = CodeUnifiedPatch.between(path, original, revised,
                    !baselineDigest.equals("absent"), !currentDigest.equals("absent"));
            if (formatted.isEmpty()) {
                return unavailableDiff(path, baselineDigest, currentDigest, CodeWorkspaceDiffEntry.DIFF_UNAVAILABLE,
                        "File existence changed without a text hunk; exact content digests remain available");
            }
            CodeUnifiedPatch patch = formatted.orElseThrow();
            byte[] bytes = patch.text().getBytes(StandardCharsets.UTF_8);
            String sourceDigest = CodeDigests.sha256(path + '\0' + baselineDigest + '\0' + currentDigest);
            ArtifactRef artifact = artifacts.put(ArtifactKind.DIFF_PATCH,
                    new ArtifactProvenance("workspace.diff", runId, "terminal", "workspace-diff", sourceDigest,
                            sourceDigest), bytes);
            return new CodeWorkspaceDiffEntry(path, baselineDigest, currentDigest, patch.additions(), patch.deletions(),
                    artifact.uri(), artifact.digest(), artifact.sizeBytes(), true, "", "");
        } catch (IOException | RuntimeException failure) {
            return unavailableDiff(path, baselineDigest, currentDigest, CodeWorkspaceDiffEntry.ARTIFACT_RETENTION_FAILED,
                    "Authoritative patch artifact could not be retained");
        }
    }

    private Optional<String> currentText(String path, String expectedDigest) {
        if (expectedDigest.equals("absent")) {
            return Files.exists(paths.resolve(path)) ? Optional.empty() : Optional.of("");
        }
        try {
            Path file = paths.existingFile(path);
            if (Files.size(file) > MAX_DIFF_TEXT_FILE_BYTES) {
                return Optional.empty();
            }
            byte[] bytes = Files.readAllBytes(file);
            if (!CodeDigests.sha256(bytes).equals(expectedDigest)) {
                return Optional.empty();
            }
            return Optional.ofNullable(WorkspaceEvidence.strictDisplayText(bytes));
        } catch (IOException | IllegalArgumentException failure) {
            return Optional.empty();
        }
    }

    private static CodeWorkspaceDiffEntry unavailableDiff(String path, String baselineDigest, String currentDigest,
            String reasonCode, String reason) {
        return new CodeWorkspaceDiffEntry(path, baselineDigest, currentDigest, -1, -1, "", "", 0, false, reasonCode, reason);
    }

    /** Preserve the oldest known mode and never infer ownership from a missing inventory entry. */
    public CodeDeliveryRecoveryState recoveryState(WorkspaceEvidence.ProductSnapshot snapshot,
            Map<String, String> originals, Map<String, String> expected, Map<String, String> texts,
            CodeDeliveryRecoveryState opening) {
        Map<String, String> before = new java.util.LinkedHashMap<>();
        Map<String, String> after = new java.util.LinkedHashMap<>();
        for (String path : originals.keySet()) {
            if (opening != null && opening.originalFiles().containsKey(path)) {
                String retained = opening.originalModes().get(path);
                if (retained != null) before.put(path, retained);
            } else if (originals.get(path).equals("absent")) {
                if (evidence.created(path, expected.get(path))) before.put(path, "absent");
            } else {
                retainMode(before, path, openingTreeSnapshot());
            }
            if (expected.get(path).equals("absent")) after.put(path, "absent");
            else retainMode(after, path, snapshot.currentTree());
        }
        return new CodeDeliveryRecoveryState(originals, expected, texts, snapshot.currentTree().digest(), before, after);
    }

    private static void retainMode(Map<String, String> modes, String path, WorkspaceEvidence.TreeSnapshot tree) {
        var metadata = tree.fileMetadata().get(path);
        if (metadata != null && metadata.kind() == WorkspaceEvidence.FileKind.REGULAR_FILE) {
            modes.put(path, metadata.posixPermissions());
        }
    }

    /**
     * Publishes the exact current change set before a settled write effect is
     * acknowledged to Runtime. The callback is a synchronous durability
     * barrier: returning from it means the host has made the state restart
     * safe; throwing means the tool outcome must stop as UNKNOWN.
     */
    public void checkpointDeliveryRecovery() {
        if (deliveryRecoveryCheckpoint == null) {
            return;
        }
        WorkspaceEvidence.ProductSnapshot snapshot = productSnapshot();
        if (snapshot.changedFilesTruncated() || !snapshot.currentTree().complete()) {
            throw new IllegalStateException("Complete workspace state is unavailable for the delivery checkpoint");
        }
        Map<String, String> originals = openingFileStates(snapshot.changedFiles().keySet());
        Optional<CodeDeliveryRecoveryState> state = snapshot.changedFiles().isEmpty()
                ? Optional.empty()
                : Optional.of(
                        recoveryState(snapshot, originals, snapshot.changedFiles(), openingDisplayTexts(originals.keySet()), null));
        deliveryRecoveryCheckpoint.publish(state);
        // Publish the read model only after the owner-private checkpoint has
        // succeeded. A failed durability barrier must never appear as a
        // settled live change in the Product surface.
        latestDeliveryCheckpointSnapshot = snapshot;
    }

    public String projectBuildSystem() {
        return evidence.projectBuildSystem();
    }

    public boolean shellEnabled() {
        return shellEnabled;
    }

    public Set<String> environmentVariables() {
        return environmentVariables;
    }

    public Duration maximumCommandDuration() {
        return maximumCommandDuration;
    }

    public Path executionHome() {
        return executionHome;
    }

    public Path executionTemporaryDirectory() {
        return executionTemporaryDirectory;
    }

    public FileArtifactStore artifacts() {
        return artifacts;
    }

    public PatchJournal patchJournal() {
        return patchJournal;
    }

    public FaultInjector faults() {
        return faults;
    }

    public CommandRunner commandRunner() {
        return commandRunner;
    }

    public boolean readOnly() {
        return readOnly;
    }

    public boolean hasUnknownRecovery() {
        List<PatchJournal.RecoveryReport> latest = patchJournal.recover();
        if (!latest.isEmpty()) {
            Map<String, PatchJournal.RecoveryReport> merged = new LinkedHashMap<>();
            recovery.forEach(report -> merged.put(report.operationId(), report));
            latest.forEach(report -> merged.put(report.operationId(), report));
            recovery = List.copyOf(merged.values());
            evidence.patchRecovery(recovery);
        }
        return recovery
            .stream()
            .anyMatch(report -> report.state().equals("UNKNOWN"));
    }

    public Object mutationLock() {
        return mutationLock;
    }

    public boolean isArtifactPath(Path path) {
        return artifactDirectory.startsWith(paths.root())
                && path.toAbsolutePath().normalize().startsWith(artifactDirectory);
    }

    public void requireOpen() {
        if (closed.get()) {
            throw new IllegalStateException("Code workspace is closed");
        }
    }

    /**
     * Prepares the exact private execution directories before the Product owner
     * retains their recovery location and any backend setup may dispatch.
     */
    public static Path prepareExecutionDirectory(Path configured) throws IOException {
        Path directory = prepareArtifactDirectory(configured);
        privateDirectory(directory.resolve("execution-home"));
        privateDirectory(directory.resolve("execution-tmp"));
        privateDirectory(directory.resolve("execution-control"));
        return directory;
    }

    private static CommandRunner openPreparedRunner(Builder builder, WorkspacePaths paths) throws IOException {
        var configured = builder.preparedContainerConfiguration;
        Path artifacts = builder.artifactDirectory;
        if (artifacts == null || !Files.isDirectory(artifacts, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Prepared command mechanism requires its existing artifact directory");
        }
        Path canonical = artifacts.toRealPath();
        if (!configured.workspace().equals(paths.root())
                || !configured.executionHome().equals(canonical.resolve("execution-home"))
                || !configured.executionTemporaryDirectory().equals(canonical.resolve("execution-tmp"))
                || !configured.executionControlDirectory().equals(canonical.resolve("execution-control"))) {
            throw new IOException("Prepared command mechanism belongs to a different workspace or artifact directory");
        }
        return CommandRunner.openPreparedOci(configured, builder.preparedContainerReceipt);
    }

    private static Path prepareArtifactDirectory(Path configured) throws IOException {
        Path directory;
        boolean privateTemporaryDirectory = configured == null;
        if (configured == null) {
            directory = Files.createTempDirectory("longo-code-");
        } else {
            directory = configured.toAbsolutePath().normalize();
            Files.createDirectories(directory);
        }
        if (Files.isSymbolicLink(directory)) {
            throw new IllegalArgumentException("Artifact directory must not be a symbolic link");
        }
        Path canonical = directory.toRealPath();
        if (privateTemporaryDirectory) {
            try {
                Files.setPosixFilePermissions(canonical,
                        Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                                PosixFilePermission.OWNER_EXECUTE));
            } catch (UnsupportedOperationException ignored) {
                // POSIX permissions are unavailable on this filesystem.
            }
        }
        return canonical;
    }

    private static Path privateDirectory(Path directory) throws IOException {
        Files.createDirectories(directory);
        try {
            Files.setPosixFilePermissions(directory,
                    Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                            PosixFilePermission.OWNER_EXECUTE));
        } catch (UnsupportedOperationException ignored) {
            // The host must provide an equivalent boundary on non-POSIX systems.
        }
        return directory.toRealPath();
    }

    /**
     * Minimal configuration; resource limits remain safe product defaults.
     */
    public static final class Builder {
        private final Path root;
        private Path artifactDirectory;
        private boolean shellEnabled;
        private Duration maximumCommandDuration = Duration.ofMinutes(10);
        private Duration artifactRetention = DEFAULT_ARTIFACT_RETENTION;
        private boolean readOnly;
        private boolean commandsDisabled;
        private boolean recoverableExecution;
        private boolean restoringExecution;
        private CommandBoundary commandBoundary = CommandBoundary.UNCONFINED;
        private OciResourceLimits containerResources = OciResourceLimits.defaults();
        private Path containerRuntime;
        private String containerImage;
        private String containerPlatform;
        private String containerWorkspacePath = "/workspace";
        private CommandRunner.OciConfiguration preparedContainerConfiguration;
        private byte[] preparedContainerReceipt;
        private FaultInjector faults = FaultInjector.NONE;
        private DeliveryRecoveryCheckpoint deliveryRecoveryCheckpoint;
        private CodeVerificationGuidance verificationGuidance = CodeVerificationGuidance.PRODUCT_SCOPE;
        private CodeEditingProtocol editingProtocol = CodeEditingProtocol.COMPATIBLE_JSON;
        private final Set<String> environmentVariables = new LinkedHashSet<>(DEFAULT_ENVIRONMENT);

        private Builder(Path root) {
            this.root = Objects.requireNonNull(root, "root");
        }

        /**
         * Stores retained command evidence in the supplied directory.
         *
         * @param value host-owned artifact directory
         * @return this builder
         */
        public Builder artifactDirectory(Path value) {
            this.artifactDirectory = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * Requires persistent workspace evidence and an OCI execution domain.
         * The Host must reuse this task's private artifact directory on recovery
         * and hold exclusive workspace authority before construction.
         */
        public Builder recoverableExecution() {
            return recoverableExecution(false);
        }

        /**
         * When restoring is true, missing persistent evidence is a recovery
         * failure. Only the Host may choose false for a new, undispatched task.
         */
        public Builder recoverableExecution(boolean restoring) {
            this.recoverableExecution = true;
            this.restoringExecution = restoring;
            return this;
        }

        /**
         * Enables explicit {@code shell} command requests. Argument-vector
         * execution remains the default and should be preferred.
         *
         * @return this builder
         */
        public Builder enableShell() {
            this.shellEnabled = true;
            return this;
        }

        /**
         * Allows one inherited environment variable. Model requests cannot
         * supply environment values, and values are never returned in tool
         * results or evidence.
         *
         * @param name exact environment variable name
         * @return this builder
         */
        public Builder allowEnvironmentVariable(String name) {
            if (!Objects.requireNonNull(name, "name").matches("[A-Za-z_][A-Za-z0-9_]*")) {
                throw new IllegalArgumentException("Invalid environment variable name: " + name);
            }
            environmentVariables.add(name);
            return this;
        }

        /**
         * Removes all inherited environment variables. {@code TERM=dumb} and
         * {@code NO_COLOR=1} remain deterministic command settings.
         *
         * @return this builder
         */
        public Builder clearEnvironment() {
            environmentVariables.clear();
            return this;
        }

        /**
         * Freezes the Product-owned verification guidance exposed by command Tool metadata.
         *
         * @param value exact guidance arm
         * @return this builder
         */
        public Builder verificationGuidance(CodeVerificationGuidance value) {
            this.verificationGuidance = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * Freezes the Provider-evidenced editing protocol before Tool
         * declarations are constructed. Unknown endpoints must retain the
         * compatible JSON default.
         *
         * @param value exact task-scoped protocol
         * @return this builder
         */
        public Builder editingProtocol(CodeEditingProtocol value) {
            this.editingProtocol = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * Installs a synchronous host durability barrier for settled workspace
         * write effects. The callback receives the exact net change relative
         * to this workspace opening, or an empty value when no net change
         * remains. It must return only after restart-safe publication.
         *
         * <p>A callback failure occurs after an effect may have happened. The
         * patch or command tool therefore reports an UNKNOWN outcome and stops
         * automatic model continuation.</p>
         *
         * @param value trusted host checkpoint publisher
         * @return this builder
         */
        public Builder deliveryRecoveryCheckpoint(DeliveryRecoveryCheckpoint value) {
            this.deliveryRecoveryCheckpoint = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * Selects the READ_ONLY profile: read and search remain available while
         * patch and command calls fail before dispatch.
         *
         * @return this builder
         */
        public Builder readOnly() {
            this.readOnly = true;
            return this;
        }

        /**
         * Rejects command dispatch while preserving any explicitly configured execution
         * boundary and its recovery obligations. With no configured boundary, no command
         * runtime is required and persistent execution-domain recovery remains unavailable.
         * File-edit authority is unchanged; the Host must enforce the task's tool policy.
         *
         * @return this builder
         */
        public Builder disableCommands() {
            this.commandsDisabled = true;
            return this;
        }

        /**
         * Runs model-requested commands in the platform-native local sandbox. The workspace and
         * Product-owned execution directories are writable, repository control metadata is
         * protected, network is denied, and descendants inherit the boundary. Workspace construction
         * checks the platform launcher and execution directories. On Linux it also checks protected
         * repository metadata paths for symbolic links. The launcher establishes isolation at command
         * dispatch. If host policy denies sandbox setup, the command fails before the requested program runs.
         *
         * @return this builder
         */
        public Builder isolateCommandsLocally() {
            selectCommandBoundary(CommandBoundary.LOCAL_SANDBOX);
            return this;
        }

        /**
         * Runs every model-requested command in one fresh, digest-pinned OCI
         * container with no network, a read-only root filesystem, dropped
         * capabilities, bounded CPU/memory/PIDs, and only the workspace plus
         * private execution directories mounted writable. The configured
         * executable must be an absolute {@code docker} or {@code podman}
         * client path outside the workspace. This selects the UNATTENDED
         * execution profile; each effect can still require host approval.
         *
         * <p>The image must already exist locally. Dispatch uses
         * {@code --pull=never}; image acquisition is a separate trusted host
         * operation.</p>
         *
         * <p>For credential isolation and deterministic execution, this boundary
         * forwards only safe locale variables ({@code LANG} and {@code LC_ALL})
         * from the inherited command environment. Provider keys and other
         * caller-allowed environment variables remain in the host process.
         * Fixed {@code GIT_OPTIONAL_LOCKS=0} and
         * {@code GIT_TERMINAL_PROMPT=0} values keep read-only Git inspection
         * non-interactive and avoid optional index refreshes.</p>
         *
         * @param runtimeExecutable absolute trusted Docker or Podman client
         * @param imageDigestReference OCI image reference ending in
         *     {@code @sha256:<64 lowercase hex characters>}
         * @param platform explicit Linux OCI platform, such as
         *     {@code linux/amd64}
         * @return this builder
         */
        public Builder isolateCommandsInContainer(Path runtimeExecutable, String imageDigestReference, String platform) {
            return isolateCommandsInContainer(runtimeExecutable, imageDigestReference, platform, "/workspace");
        }

        /**
         * Runs model-requested commands in the fixed OCI boundary while
         * mapping the host workspace to one reviewed container path. The
         * target is restricted to {@code /workspace} or {@code /testbed}; the
         * latter lets an evaluator-prepared checkout retain the task image's
         * expected working-directory identity. The selected path enters the
         * backend fingerprint and cannot be supplied by the model.
         *
         * @param runtimeExecutable absolute trusted Docker or Podman client
         * @param imageDigestReference digest-pinned OCI image reference
         * @param platform explicit Linux OCI platform
         * @param containerWorkspacePath {@code /workspace} or {@code /testbed}
         * @return this builder
         */
        public Builder isolateCommandsInContainer(Path runtimeExecutable, String imageDigestReference, String platform,
                String containerWorkspacePath) {
            selectCommandBoundary(CommandBoundary.OCI);
            this.containerRuntime = Objects.requireNonNull(runtimeExecutable, "runtimeExecutable");
            this.containerImage = Objects.requireNonNull(imageDigestReference, "imageDigestReference");
            this.containerPlatform = Objects.requireNonNull(platform, "platform");
            this.containerWorkspacePath = Objects.requireNonNull(containerWorkspacePath, "containerWorkspacePath");
            return this;
        }

        /**
         * Uses the same bounded resource profile for every OCI command occurrence.
         */
        public Builder isolateCommandsInContainer(Path runtimeExecutable, String imageDigestReference, String platform,
                String containerWorkspacePath, OciResourceLimits resources) {
            isolateCommandsInContainer(runtimeExecutable, imageDigestReference, platform, containerWorkspacePath);
            this.containerResources = Objects.requireNonNull(resources, "resources");
            return this;
        }

        /**
         * Reopens the exact OCI mechanism already prepared by the resource owner.
         * The configuration must bind this workspace and the supplied artifact
         * directory's {@code execution-home}, {@code execution-tmp} and
         * {@code execution-control} directories. Opening the mechanism performs
         * no setup or probe; explicit {@link #recoverableExecution()} still
         * performs its existing recovery step.
         *
         * <p>Workspace construction itself retains evidence and recovers patches.
         * The caller must hold the complete workspace authority during both the
         * original preparation and construction; this is not a read-only entry.</p>
         *
         * @param configuration original prepared target configuration
         * @param originalSetup original successful setup receipt
         * @return this builder
         * @hidden
         */
        public Builder preparedContainerCommands(CommandRunner.OciConfiguration configuration, byte[] originalSetup) {
            Objects.requireNonNull(configuration, "configuration");
            Objects.requireNonNull(originalSetup, "originalSetup");
            if (originalSetup.length == 0 || originalSetup.length > 65_536) {
                throw new IllegalArgumentException("Prepared command receipt exceeds its bound or is empty");
            }
            selectCommandBoundary(CommandBoundary.PREPARED_OCI);
            this.preparedContainerConfiguration = configuration;
            this.preparedContainerReceipt = originalSetup.clone();
            return this;
        }

        private void selectCommandBoundary(CommandBoundary value) {
            if (commandBoundary != CommandBoundary.UNCONFINED && commandBoundary != value) {
                throw new IllegalStateException("Command isolation boundary was already selected: " + commandBoundary);
            }
            commandBoundary = value;
        }

        /**
         * Caps model-requested command timeouts.
         *
         * @param value positive duration up to one hour
         * @return this builder
         */
        public Builder maximumCommandDuration(Duration value) {
            Objects.requireNonNull(value, "value");
            if (value.isZero() || value.isNegative() || value.compareTo(Duration.ofHours(1)) > 0) {
                throw new IllegalArgumentException("maximumCommandDuration must be in (PT0S, PT1H]");
            }
            this.maximumCommandDuration = value;
            return this;
        }

        public Builder faultInjector(FaultInjector value) {
            this.faults = Objects.requireNonNull(value, "value");
            return this;
        }

        Builder artifactRetention(Duration value) {
            Objects.requireNonNull(value, "value");
            if (value.isNegative() || value.isZero()) {
                throw new IllegalArgumentException("artifactRetention must be positive");
            }
            this.artifactRetention = value;
            return this;
        }

        /**
         * Resolves paths, captures the initial baseline and creates the tools.
         *
         * @return configured coding workspace
         * @throws IOException when paths or baseline cannot be initialized
         */
        public CodeWorkspace build() throws IOException {
            if (commandBoundary == CommandBoundary.PREPARED_OCI && artifactDirectory == null) {
                throw new IOException("Prepared commands require the original host-owned artifact directory");
            }
            return new CodeWorkspace(this);
        }
    }

    private enum CommandBoundary {
        UNCONFINED,
        LOCAL_SANDBOX,
        OCI,
        PREPARED_OCI
    }

    /**
     * Trusted Host callback used as the durability barrier after a settled
     * workspace write effect and before Runtime may continue the tool loop.
     */
    @FunctionalInterface
    public interface DeliveryRecoveryCheckpoint {
        /**
         * Publishes exact task-local recovery state, or clears it when the
         * workspace again matches this task's opening tree.
         *
         * @param state exact task-local outstanding state
         */
        void publish(Optional<CodeDeliveryRecoveryState> state);
    }
}
