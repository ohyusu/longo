package io.github.ohyusu.longo.code.evidence;

import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Evidence-backed product outcome for one coding task.
 *
 * <p>{@link AgentResult#termination()} describes the generic Runtime loop. This type separately
 * decides whether a coding task has a current change, trustworthy validation, complete evidence,
 * and an acceptable execution posture.</p>
 *
 * @param status product-level task status
 * @param reasonCode stable product reason code
 * @param explanation operator-facing status explanation
 * @param runtimeResult underlying generic Runtime result
 * @param changes actual task-scoped workspace-tree changes since the workspace opened
 * @param verification validation bound to the current workspace tree
 * @param execution bounded facts from the command occurrences that actually happened
 * @param artifacts retained command-output evidence
 */
public record CodeRunOutcome(Status status, String reasonCode, String explanation, AgentResult runtimeResult,
        ChangeSet changes, VerificationReport verification, ExecutionEvidence execution,
        List<ArtifactEvidence> artifacts) {
    /**
     * Validates and freezes one product outcome.
     *
     * @param status product-level task status
     * @param reasonCode stable product reason code
     * @param explanation operator-facing status explanation
     * @param runtimeResult underlying generic Runtime result
     * @param changes actual task-scoped workspace-tree changes
     * @param verification validation bound to the current workspace tree
     * @param execution bounded command occurrence facts
     * @param artifacts retained command-output evidence
     */
    public CodeRunOutcome {
        status = Objects.requireNonNull(status, "status");
        reasonCode = requireText(reasonCode, "reasonCode");
        explanation = requireText(explanation, "explanation");
        runtimeResult = Objects.requireNonNull(runtimeResult, "runtimeResult");
        changes = Objects.requireNonNull(changes, "changes");
        verification = Objects.requireNonNull(verification, "verification");
        execution = Objects.requireNonNull(execution, "execution");
        artifacts = List.copyOf(Objects.requireNonNull(artifacts, "artifacts"));
        if (status == Status.COMPLETED
                && (runtimeResult.termination() != RunTermination.COMPLETED || !changes.present()
                || !verification.admitted())) {
            throw new IllegalArgumentException(
                    "COMPLETED requires a completed Runtime, a change, and admitted verification");
        }
        if (status == Status.ANSWERED
                && (runtimeResult.termination() != RunTermination.COMPLETED || changes.present()
                || verification.required() || verification.relation() != VerificationRelation.NONE
                || !verification.kind().equals("NONE") || !verification.commandDigest().isEmpty()
                || !verification.workspaceDigest().isEmpty() || verification.currentWorkspaceDigest().isEmpty()
                || !verification.scopePaths().isEmpty() || !verification.scopeComplete()
                || !verification.evidenceComplete())) {
            throw new IllegalArgumentException("ANSWERED requires a completed Runtime with complete no-change evidence");
        }
    }

    /**
     * Product-level disposition, distinct from the generic loop termination.
     */
    public enum Status {
        /**
         * A current change and its required verification evidence were admitted.
         */
        COMPLETED,
        /**
         * A final answer closed without claiming or producing a workspace delivery.
         */
        ANSWERED,
        /**
         * Useful work exists, but the coding task lacks required proof or did not finish.
         */
        PARTIAL,
        /**
         * An external operation or workspace recovery remains uncertain.
         */
        UNKNOWN,
        /**
         * The operator explicitly cancelled the run before it completed.
         */
        CANCELLED,
        /**
         * The task stopped without an admitted change.
         */
        FAILED
    }

    /**
     * Actual task-scoped workspace-tree delta between the opening baseline and the current tree.
     *
     * @param files current SHA-256, or {@code absent} for a deletion,
     *     by workspace-relative path
     * @param truncated whether additional changed paths could not be retained
     */
    public record ChangeSet(Map<String, String> files, boolean truncated) {
        /**
         * Validates and freezes the changed-file map.
         *
         * @param files current digest or deletion fact by workspace-relative path
         * @param truncated whether additional changed paths could not be retained
         */
        public ChangeSet {
            Map<String, String> validated = new LinkedHashMap<>();
            Objects
                .requireNonNull(files, "files")
                .forEach((path, digest) -> {
                    requireRelativePath(path, "change path");
                    if (!"absent".equals(digest) && !isSha256(digest)) {
                        throw new IllegalArgumentException("change digest must be lowercase SHA-256 or absent");
                    }
                    validated.put(path, digest);
                });
            files = Map.copyOf(validated);
        }

        /**
         * @return whether at least one change occurred or change evidence overflowed
         */
        public boolean present() {
            return truncated || !files.isEmpty();
        }
    }

    /**
     * Validation evidence and its relationship to the current workspace.
     *
     * @param required whether this coding task requires validation
     * @param relation relationship between the last accepted validation and current tree
     * @param kind accepted validation command class, or {@code NONE}
     * @param commandDigest digest of the accepted command occurrence, or empty
     * @param workspaceDigest tree digest bound to that occurrence, or empty
     * @param currentWorkspaceDigest currently observed tree digest, or empty when unavailable
     * @param scopePaths workspace-relative files or directories covered by validation
     * @param scopeComplete whether validation covers every changed path at required strength
     * @param evidenceComplete whether bounded change, command and tree evidence is complete
     * @param attempts bounded Java-observed validation-command occurrences
     */
    public record VerificationReport(boolean required, VerificationRelation relation, String kind, String commandDigest,
            String workspaceDigest, String currentWorkspaceDigest, List<String> scopePaths, boolean scopeComplete,
            boolean evidenceComplete, List<VerificationAttempt> attempts) {
        /**
         * Validates one verification report.
         *
         * @param required whether the task requires validation
         * @param relation relationship between accepted validation and the current tree
         * @param kind accepted validation command class
         * @param commandDigest digest of the accepted command occurrence
         * @param workspaceDigest tree digest bound to that occurrence
         * @param currentWorkspaceDigest currently observed tree digest
         * @param scopePaths workspace-relative paths covered by validation
         * @param scopeComplete whether validation covers every changed path
         * @param evidenceComplete whether bounded evidence is complete
         */
        public VerificationReport {
            relation = Objects.requireNonNull(relation, "relation");
            kind = requireText(kind, "kind");
            commandDigest = requireOptionalSha256(commandDigest, "commandDigest");
            workspaceDigest = requireOptionalSha256(workspaceDigest, "workspaceDigest");
            currentWorkspaceDigest = Objects.requireNonNull(currentWorkspaceDigest, "currentWorkspaceDigest");
            if (!currentWorkspaceDigest.isEmpty() && !isSha256(currentWorkspaceDigest)) {
                throw new IllegalArgumentException("currentWorkspaceDigest must be empty or lowercase SHA-256");
            }
            scopePaths = List.copyOf(Objects.requireNonNull(scopePaths, "scopePaths"));
            scopePaths.forEach(path -> requireRelativePath(path, "scope path"));
            attempts = List.copyOf(Objects.requireNonNull(attempts, "attempts"));
            if (attempts.size() > 16) {
                throw new IllegalArgumentException("verification attempts exceed the product bound");
            }
            if (relation == VerificationRelation.CURRENT
                    && (workspaceDigest.isEmpty() || commandDigest.isEmpty()
                    || !workspaceDigest.equals(currentWorkspaceDigest))) {
                throw new IllegalArgumentException(
                        "CURRENT verification must bind one command to the current workspace");
            }
        }

        /**
         * @return true only when required proof is current and evidence is complete
         */
        public boolean admitted() {
            return required && relation == VerificationRelation.CURRENT && scopeComplete && evidenceComplete;
        }
    }

    /**
     * One bounded, Java-observed validation-command occurrence for product review.
     * The digest remains the exact identity; {@code command} is only a bounded display preview.
     */
    public record VerificationAttempt(String toolCallId, String command, boolean commandTruncated,
            VerificationAttemptOutcome outcome, Integer exitCode, long durationMillis, String kind, String commandDigest,
            String reasonCode, String explanation, List<String> artifactUris) {
        /**
         * Validates one bounded occurrence without turning its display command into authority.
         */
        public VerificationAttempt {
            toolCallId = requireText(toolCallId, "toolCallId");
            command = requireText(command, "command");
            if (command.length() > 8_192) {
                throw new IllegalArgumentException("verification command preview exceeds 8192 characters");
            }
            outcome = Objects.requireNonNull(outcome, "outcome");
            if (durationMillis < 0) {
                throw new IllegalArgumentException("verification duration must be non-negative");
            }
            kind = requireText(kind, "kind");
            commandDigest = requireOptionalSha256(commandDigest, "commandDigest");
            reasonCode = requireText(reasonCode, "reasonCode");
            explanation = requireText(explanation, "explanation");
            if (explanation.length() > 1_024) {
                throw new IllegalArgumentException("verification explanation exceeds 1024 characters");
            }
            artifactUris = List.copyOf(Objects.requireNonNull(artifactUris, "artifactUris"));
            artifactUris.forEach(uri -> {
                if (!uri.startsWith("artifact://") || uri.length() > 512) {
                    throw new IllegalArgumentException("verification artifact URI is invalid");
                }
            });
        }
    }

    /**
     * Known product outcome of one validation-command occurrence.
     */
    public enum VerificationAttemptOutcome {
        PASSED,
        FAILED,
        NOT_ACCEPTED,
        UNKNOWN
    }

    /**
     * Relationship between validation evidence and the current workspace tree.
     */
    public enum VerificationRelation {
        /**
         * No recognized successful validation command exists.
         */
        NONE,
        /**
         * The last validation is bound to the current complete workspace tree.
         */
        CURRENT,
        /**
         * A later workspace mutation made the last validation obsolete.
         */
        STALE,
        /**
         * The relationship cannot be proven from bounded evidence.
         */
        UNKNOWN
    }

    /**
     * Bounded execution facts derived from actual command records, never from a static backend capability claim.
     *
     * @param workspaceAuthority Code-owned authority for this run
     * @param commandOccurrences exact bounded command occurrence facts
     * @param complete whether every retained command has execution evidence and the command list is complete
     */
    public record ExecutionEvidence(String workspaceAuthority, List<Map<String, Object>> commandOccurrences,
            boolean complete) {
        public ExecutionEvidence {
            workspaceAuthority = requireText(workspaceAuthority, "workspaceAuthority");
            if (!workspaceAuthority.equals("READ_ONLY") && !workspaceAuthority.equals("WORKSPACE_WRITE")) {
                throw new IllegalArgumentException("workspaceAuthority must be READ_ONLY or WORKSPACE_WRITE");
            }
            Objects.requireNonNull(commandOccurrences, "commandOccurrences");
            if (commandOccurrences.size() > 64) {
                throw new IllegalArgumentException("command occurrence evidence exceeds the product bound");
            }
            commandOccurrences = commandOccurrences.stream().map(Map::copyOf).toList();
            if (commandOccurrences.size() > 64) {
                throw new IllegalArgumentException("command occurrence evidence exceeds the product bound");
            }
        }
    }

    /**
     * Opaque retained command-output evidence.
     *
     * @param uri opaque {@code artifact://} reference
     * @param stream producing stream, such as {@code stdout} or {@code stderr}
     * @param toolCallId exact producing Tool call for command output; empty for run-level artifacts
     * @param digest SHA-256 of retained bytes
     * @param sizeBytes retained byte count
     * @param truncated whether the retained artifact itself exceeded its bound
     */
    public record ArtifactEvidence(String uri, String stream, String toolCallId, String digest, long sizeBytes,
            boolean truncated) {
        /**
         * Validates one opaque artifact reference.
         *
         * @param uri opaque artifact reference
         * @param stream producing command-output stream
         * @param toolCallId exact producing Tool call for command output; empty for run-level artifacts
         * @param digest SHA-256 of retained bytes
         * @param sizeBytes retained byte count
         * @param truncated whether the retained artifact exceeded its bound
         */
        public ArtifactEvidence {
            uri = requireText(uri, "uri");
            stream = requireText(stream, "stream");
            toolCallId = Objects.requireNonNull(toolCallId, "toolCallId");
            if (!uri.matches("artifact://[a-f0-9]{32}")) {
                throw new IllegalArgumentException("uri must contain one opaque artifact identity");
            }
            if (!stream.equals("stdout") && !stream.equals("stderr") && !stream.equals("diff")) {
                throw new IllegalArgumentException("stream must be stdout, stderr or diff");
            }
            if ((stream.equals("stdout") || stream.equals("stderr")) && toolCallId.isBlank()) {
                throw new IllegalArgumentException("command-output artifact must identify its Tool call");
            }
            if (toolCallId.length() > 160) {
                throw new IllegalArgumentException("toolCallId exceeds its bound");
            }
            if (!isSha256(digest)) {
                throw new IllegalArgumentException("digest must be lowercase SHA-256");
            }
            if (sizeBytes < 0) {
                throw new IllegalArgumentException("sizeBytes cannot be negative");
            }
        }
    }

    private static String requireText(String value, String name) {
        String text = Objects.requireNonNull(value, name);
        if (text.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return text;
    }

    private static String requireOptionalSha256(String value, String name) {
        String digest = Objects.requireNonNull(value, name);
        if (!digest.isEmpty() && !isSha256(digest)) {
            throw new IllegalArgumentException(name + " must be empty or lowercase SHA-256");
        }
        return digest;
    }

    private static boolean isSha256(String value) {
        return value != null && value.matches("[a-f0-9]{64}");
    }

    private static void requireRelativePath(String value, String name) {
        String path = requireText(value, name);
        try {
            Path parsed = Path.of(path);
            if (parsed.isAbsolute() || parsed.normalize().getNameCount() == 0 || parsed.normalize().startsWith("..")) {
                throw new IllegalArgumentException(name + " must be workspace-relative");
            }
        } catch (InvalidPathException invalid) {
            throw new IllegalArgumentException(name + " is invalid", invalid);
        }
    }
}
