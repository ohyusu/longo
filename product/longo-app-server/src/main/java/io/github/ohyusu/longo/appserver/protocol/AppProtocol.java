package io.github.ohyusu.longo.appserver.protocol;

import java.time.format.DateTimeParseException;
import static io.github.ohyusu.longo.appserver.protocol.AppSessionProtocol.*;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits.*;
import java.util.HashSet;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolValues.text;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolValues.optionalText;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolValues.terminalOutput;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolValues.terminalDimensions;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolValues.optionalDecimal;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolValues.instant;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolValues.displayText;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolValues.content;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolValues.taskBriefText;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolValues.taskBriefItems;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolValues.gitDeliveryFiles;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolValues.gitOperationId;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolValues.gitOid;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolValues.optionalGitOid;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolValues.gitBranchRef;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolValues.sha256;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolValues.optionalSha256;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolValues.secureExternalUrl;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolValues.positiveSafeInteger;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolValues.productArtifactKind;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolValues.stringMap;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolValues.relativePath;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolValues.hasUnsafeDisplayCharacters;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolValues.jsonObject;

/**
 * Version-two first-party client protocol records.
 *
 * <p>These wire records are deliberately separate from Runtime and Code domain
 * types. They are the Java source used to generate the committed JSON Schema
 * and TypeScript declarations; clients must not mirror them by hand.</p>
 */
public final class AppProtocol {
    public static final String AUTOMATIC_RECOVERY_CONTROL_METADATA = "compileflow.product.recovery.automatic-control";
    /**
     * Exact alpha protocol version; mixed versions fail during initialize.
     */
    public static final String VERSION = "2";

    /** A run/start request selected the unavailable native Windows local command sandbox. */
    public static final int WINDOWS_LOCAL_SANDBOX_UNAVAILABLE_RPC_CODE = -32005;

    private AppProtocol() {
    }

    /**
     * Validates and freezes one protocol JSON object using the protocol's bounded value rules.
     *
     * @param value candidate JSON object
     * @param name field name used in validation failures
     */
    public static Map<String, Object> boundedJsonObject(Map<String, Object> value, String name) {
        return jsonObject(value, name);
    }

    /**
     * Closed version-one error vocabulary emitted in JSON-RPC error data.
     */
    public enum AppErrorReason {
        /**
         * Input bytes are not strict JSON.
         */
        PARSE_ERROR("protocol.parse-error"),
        /**
         * Request envelope, identity or method syntax is invalid.
         */
        INVALID_REQUEST("protocol.invalid-request"),
        /**
         * One JSONL frame exceeds the protocol byte budget.
         */
        FRAME_TOO_LARGE("protocol.frame-too-large"),
        /**
         * Method parameters are missing, unknown or invalid.
         */
        INVALID_PARAMS("protocol.invalid-params"),
        /**
         * Method is not legal in the current process lifecycle.
         */
        INVALID_STATE("protocol.invalid-state"),
        /**
         * Runtime could not safely expose a private failure detail.
         */
        INTERNAL_ERROR("protocol.internal-error"),
        /**
         * Duplicate request is known but its response bytes were evicted.
         */
        DUPLICATE_NOT_REPLAYABLE("protocol.duplicate-not-replayable"),
        /**
         * A non-initialize method arrived before initialization.
         */
        NOT_INITIALIZED("protocol.not-initialized"),
        /**
         * Protocol version does not register the requested method.
         */
        METHOD_NOT_FOUND("protocol.method-not-found"),
        /**
         * Client and Runtime protocol versions differ.
         */
        VERSION_MISMATCH("protocol.version-mismatch"),
        /**
         * Approval identity is not pending in this process.
         */
        APPROVAL_NOT_FOUND("protocol.approval-not-found"),
        /**
         * Client did not negotiate the requested optional capability.
         */
        CAPABILITY_NOT_NEGOTIATED("protocol.capability-not-negotiated"),
        /**
         * Artifact identity was not advertised by the owning active or terminal run.
         */
        ARTIFACT_NOT_FOUND("protocol.artifact-not-found"),
        /**
         * Product ingress artifact identity is absent or expired.
         */
        PRODUCT_ARTIFACT_NOT_FOUND("protocol.product-artifact-not-found"),
        /**
         * Run identity is not owned by this process.
         */
        RUN_NOT_FOUND("protocol.run-not-found"),
        /**
         * Retained Session input identity is absent or no longer visible.
         */
        SESSION_INPUT_NOT_FOUND("protocol.session-input-not-found"),
        /**
         * One client input identity was reused for different canonical content.
         */
        SESSION_INPUT_ID_REUSED("protocol.session-input-id-reused"),
        /**
         * One task input identity was reused for another Session or prompt.
         */
        TASK_INPUT_ID_REUSED("protocol.task-input-id-reused"),
        /**
         * The process reached its bounded Run lifetime.
         */
        RUN_CAPACITY("protocol.run-capacity"),
        /**
         * Bounded request-identity ledger has no remaining capacity.
         */
        REQUEST_CAPACITY("protocol.request-capacity"),
        /**
         * Request identity was reused for different canonical content.
         */
        REQUEST_ID_REUSED("protocol.request-id-reused");
        private final String code;

        AppErrorReason(String code) {
            this.code = code;
        }

        /**
         * @return stable lower-case wire reason code
         */
        public String code() {
            return code;
        }

        /**
         * @return stable lower-case wire reason code
         */
        @Override
        public String toString() {
            return code;
        }
    }

    /**
     * Client features offered during initialization.
     */
    public record ClientCapabilities(boolean assistantDeltas, boolean approvalRequests, boolean questionRequests,
            boolean artifactRanges, boolean workspaceDiffPages) {}

    /**
     * How one exact model consumes its advertised context window.
     */
    public enum ProductContextWindowMode {
        UNKNOWN,
        SHARED,
        INDEPENDENT
    }

    /**
     * Effective prompt-cache contract of the configured request adapter.
     */
    public enum ProductPromptCacheMode {
        UNKNOWN,
        NONE,
        AUTOMATIC_PREFIX,
        EXPLICIT_BREAKPOINTS,
        KEYED_PREFIX
    }

    public enum ProductInputModality {
        TEXT,
        IMAGE
    }

    /**
     * Whether published rates are exact or the maximum of a time schedule.
     */
    public enum ProductPricingMode {
        UNKNOWN,
        FIXED,
        SCHEDULED_MAXIMUM
    }

    /**
     * Provider-neutral capabilities for one complete Host-issued model profile.
     */
    public record ProductModelCapabilities(long contextWindowTokens, ProductContextWindowMode contextWindowMode,
            ProductPromptCacheMode promptCacheMode, List<ProductInputModality> inputModalities) {
        public ProductModelCapabilities {
            if (contextWindowTokens < 0 || contextWindowTokens > 100_000_000L) {
                throw new IllegalArgumentException("contextWindowTokens must be in [0, 100000000]");
            }
            contextWindowMode = Objects.requireNonNull(contextWindowMode, "contextWindowMode");
            promptCacheMode = Objects.requireNonNull(promptCacheMode, "promptCacheMode");
            inputModalities = List.copyOf(Objects.requireNonNull(inputModalities, "inputModalities"));
            if (inputModalities.isEmpty() || inputModalities.size() > ProductInputModality.values().length
                    || inputModalities.stream().distinct().count() != inputModalities.size()
                    || !inputModalities.contains(ProductInputModality.TEXT)) {
                throw new IllegalArgumentException("model input modalities must be distinct and include TEXT");
            }
            if ((contextWindowTokens == 0) != (contextWindowMode == ProductContextWindowMode.UNKNOWN)) {
                throw new IllegalArgumentException(
                        "unknown context windows require zero tokens and known windows require a mode");
            }
        }

        public ProductModelCapabilities(long contextWindowTokens, ProductContextWindowMode contextWindowMode,
                ProductPromptCacheMode promptCacheMode) {
            this(contextWindowTokens, contextWindowMode, promptCacheMode, List.of(ProductInputModality.TEXT));
        }
    }

    /**
     * Revisioned rates for one exact Provider/model endpoint binding.
     */
    public record ProductModelPricing(boolean available, String currency, String inputPerMillion,
            String cacheReadPerMillion, String cacheWritePerMillion, String outputPerMillion, String catalogRevision,
            String source, ProductPricingMode rateMode) {
        public ProductModelPricing {
            currency = optionalText(currency, "currency", 8);
            inputPerMillion = optionalDecimal(inputPerMillion, "inputPerMillion");
            cacheReadPerMillion = optionalDecimal(cacheReadPerMillion, "cacheReadPerMillion");
            cacheWritePerMillion = optionalDecimal(cacheWritePerMillion, "cacheWritePerMillion");
            outputPerMillion = optionalDecimal(outputPerMillion, "outputPerMillion");
            catalogRevision = optionalText(catalogRevision, "catalogRevision", 96);
            source = optionalText(source, "source", 2_048);
            rateMode = Objects.requireNonNull(rateMode, "rateMode");
            AppProtocolValues.modelPricing(available, currency, inputPerMillion, cacheReadPerMillion,
                    cacheWritePerMillion, outputPerMillion, catalogRevision, source, rateMode);
        }

        public static ProductModelPricing unavailable() {
            return new ProductModelPricing(false, "", "", "", "", "", "", "", ProductPricingMode.UNKNOWN);
        }
    }

    /**
     * One Host-issued execution profile offered for a new root Session. The opaque
     * identity includes its output budget mode. {@code maxOutputTokens} is the local
     * ceiling for explicit request overrides; a Provider-managed default may omit the
     * wire limit and must not be inferred from this display value.
     */
    public record ProductModelProfileOption(String profileId, String provider, String model, String reasoningEffort,
            int maxOutputTokens, ProductModelCapabilities capabilities, ProductModelPricing pricing) {
        public ProductModelProfileOption {
            profileId = text(profileId, "profileId", 160);
            provider = displayText(provider, "provider", 64, false);
            model = displayText(model, "model", 256, false);
            reasoningEffort = displayText(reasoningEffort, "reasoningEffort", 64, true);
            if (maxOutputTokens < 1 || maxOutputTokens > 1_000_000) {
                throw new IllegalArgumentException("maxOutputTokens must be in [1, 1000000]");
            }
            capabilities = Objects.requireNonNull(capabilities, "capabilities");
            pricing = Objects.requireNonNull(pricing, "pricing");
        }
    }

    /**
     * Java-Host-authoritative identity shown by first-party Product surfaces.
     */
    public record ProductHostInfo(boolean available, String workspaceName, String workspacePath, boolean repository,
            String repositoryRoot, String branch, boolean dirtyKnown, boolean dirty, String provider, String model,
            String reasoningEffort, String defaultModelProfileId, List<ProductModelProfileOption> modelProfiles) {
        /**
         * Validates a display-safe local Product identity without granting authority.
         */
        public ProductHostInfo {
            workspaceName = displayText(workspaceName, "workspaceName", 512, !available);
            workspacePath = displayText(workspacePath, "workspacePath", 8_192, !available);
            repositoryRoot = displayText(repositoryRoot, "repositoryRoot", 8_192, !repository);
            branch = displayText(branch, "branch", 512, true);
            provider = displayText(provider, "provider", 64, !available);
            model = displayText(model, "model", 256, !available);
            reasoningEffort = displayText(reasoningEffort, "reasoningEffort", 64, true);
            defaultModelProfileId = optionalText(defaultModelProfileId, "defaultModelProfileId", 160);
            modelProfiles = List.copyOf(Objects.requireNonNull(modelProfiles, "modelProfiles"));
            AppProtocolValues.hostInfo(available, workspaceName, workspacePath, repository, repositoryRoot, branch,
                    dirtyKnown, dirty, provider, model, reasoningEffort, defaultModelProfileId, modelProfiles);
        }

        /**
         * @return neutral identity for generic App Server fixtures and embedders
         */
        public static ProductHostInfo unavailable() {
            return new ProductHostInfo(false, "", "", false, "", "", false, false, "", "", "", "", List.of());
        }
    }

    /**
     * Product-facing outcome of one explicit, read-only Provider check.
     */
    public enum ProviderConnectionStatus {
        READY,
        UNAUTHENTICATED,
        PERMISSION_DENIED,
        MODEL_UNAVAILABLE,
        PROVIDER_UNAVAILABLE,
        UNREACHABLE,
        INVALID_RESPONSE
    }

    /**
     * Empty request for an explicit Provider status refresh.
     */
    public record ProviderStatusParams() {}

    /**
     * Java-Host-authoritative Provider reachability and model-availability facts.
     * No credential, response body or model-generated content crosses this boundary.
     */
    public record ProviderStatusResult(String provider, String model, ProviderConnectionStatus status, String checkedAt) {
        public ProviderStatusResult {
            provider = displayText(provider, "provider", 64, false);
            model = displayText(model, "model", 256, false);
            status = Objects.requireNonNull(status, "status");
            checkedAt = instant(checkedAt, "checkedAt");
        }
    }

    /**
     * Initialization request; it must be the first accepted frame.
     */
    public record InitializeParams(String protocolVersion, String clientVersion, ClientCapabilities capabilities) {
        /**
         * Validates bounded version and capability facts.
         *
         * @param protocolVersion exact requested protocol version
         * @param clientVersion bounded client implementation version
         * @param capabilities client-offered features
         */
        public InitializeParams {
            protocolVersion = text(protocolVersion, "protocolVersion", 32);
            clientVersion = text(clientVersion, "clientVersion", 128);
            capabilities = Objects.requireNonNull(capabilities, "capabilities");
        }
    }

    /**
     * Server features and hard wire budgets.
     */
    public record RuntimeCapabilities(boolean assistantDeltas, boolean approvalRequests, boolean questionRequests,
            boolean planRuns, boolean artifactRanges, boolean workspaceDiffPages, boolean projectCatalog,
            boolean sessionList, boolean sessionRename, boolean sessionArchive, boolean sessionDelete,
            boolean sessionLineage, boolean sessionFork, boolean sessionModelProfileFork, boolean sessionHistoricalFork,
            boolean sessionRecovery, boolean deliveryRecovery, boolean sessionTranscript, boolean sessionInputs,
            boolean sessionRunEvidence, boolean productState, boolean taskBrief, boolean gitDelivery,
            boolean workspaceChangeRevert, boolean productArtifacts, boolean workspaceReferences,
            boolean workspaceFilePreview, boolean agentSkills, boolean providerStatus, boolean managedWorktrees,
            boolean interactiveTerminals, boolean steer, boolean followUp, boolean parallelRuns, int maxFrameBytes,
            int maxArtifactPageBytes, int maxDiffEntries, int maxProjectListEntries, int maxProjectSessionEntries,
            int maxSessionListEntries, int maxSessionLineageEntries, int maxSessionTranscriptItems,
            int maxSessionRunEvidenceItems, int maxProductArtifactBytes, int maxProductArtifactChunkBytes,
            int maxProductArtifactPageBytes, int maxProductArtifactContextBytes, int maxWorkspaceReferenceResults,
            int maxWorkspacePreviewBytes, int maxWorkspacePreviewLines, int maxGitDeliveryFiles, int maxSkillResults,
            int maxActiveSkills, int maxSkillContextBytes, int maxActiveRuns, int maxProcessRuns,
            int maxTerminalSessions, int maxTerminalReadCharacters, int maxTerminalWriteCharacters,
            int maxTerminalRetainedCharacters) {
        /**
         * Validates positive immutable server limits.
         *
         * @param assistantDeltas whether delta projection is supported
         * @param approvalRequests whether exact-call approval is supported
         * @param artifactRanges whether ranged artifact reads are supported
         * @param workspaceDiffPages whether paged workspace diffs are supported
         * @param projectCatalog whether the bounded multi-project task directory is supported
         * @param sessionList whether project-scoped session discovery is supported
         * @param sessionRename whether user-owned Session titles can be persisted
         * @param sessionArchive whether Sessions can move reversibly between active and archived collections
         * @param sessionDelete whether settled Sessions can be permanently deleted
         * @param sessionLineage whether parent-closed Session families are supported
         * @param sessionFork whether atomic session snapshot branching is supported
         * @param sessionModelProfileFork whether a branch may use the Host's current profile
         * @param sessionHistoricalFork whether a branch may select a committed historical version
         * @param sessionRecovery whether incomplete Sessions can create recovery branches
         * @param deliveryRecovery whether verified evidence for a partial delivery can be recovered
         * @param sessionTranscript whether sanitized snapshot transcript reads are supported
         * @param sessionInputs whether restart-safe retained inputs are supported
         * @param sessionRunEvidence whether restart-safe terminal run evidence reads are supported
         * @param productState whether Host-persisted UI preferences and drafts are supported
         * @param taskBrief whether Java-authoritative task briefs are supported
         * @param gitDelivery whether Product-owned exact Git handoff is supported
         * @param workspaceChangeRevert whether exact retained workspace changes can be restored
         * @param productArtifacts whether Product-owned user artifact ingress is supported
         * @param workspaceReferences whether Java-authoritative workspace reference search is supported
         * @param workspaceFilePreview whether integrity-bound workspace file preview is supported
         * @param agentSkills whether Java-authoritative Agent Skill discovery and activation is supported
         * @param steer whether active-run steering is supported
         * @param followUp whether active-run follow-up is supported
         * @param parallelRuns whether independent Sessions may run concurrently
         * @param maxFrameBytes maximum encoded frame size
         * @param maxArtifactPageBytes maximum decoded artifact page size
         * @param maxDiffEntries maximum entries in one diff page
         * @param maxProjectListEntries maximum projects in the navigation directory
         * @param maxProjectSessionEntries maximum task previews retained per project
         * @param maxSessionListEntries maximum session summaries in one result
         * @param maxSessionLineageEntries maximum summaries in one Session family result
         * @param maxSessionTranscriptItems maximum visible items in one transcript page
         * @param maxSessionRunEvidenceItems maximum terminal run evidence records in one page
         * @param maxProductArtifactBytes maximum retained bytes in one Product artifact
         * @param maxProductArtifactChunkBytes maximum decoded upload chunk bytes
         * @param maxProductArtifactPageBytes maximum decoded Product artifact page bytes
         * @param maxProductArtifactContextBytes maximum aggregate artifact bytes in one text Step
         * @param maxWorkspaceReferenceResults maximum candidates in one reference search
         * @param maxWorkspacePreviewBytes maximum UTF-8 bytes in one file preview
         * @param maxWorkspacePreviewLines maximum lines in one file preview
         * @param maxGitDeliveryFiles maximum exact changed paths in one Git handoff
         * @param maxSkillResults maximum candidates in one Skill catalog search
         * @param maxActiveSkills maximum explicit Skills in one Product prompt
         * @param maxSkillContextBytes maximum aggregate activated Skill instruction bytes
         * @param maxActiveRuns maximum concurrently active tasks
         * @param maxProcessRuns maximum tasks admitted in one process lifetime
         */
        public RuntimeCapabilities {
            if (maxFrameBytes < 1 || maxArtifactPageBytes < 1 || maxDiffEntries < 1 || maxProjectListEntries < 1
                    || maxProjectSessionEntries < 1 || maxSessionListEntries < 1 || maxSessionLineageEntries < 1
                    || maxSessionTranscriptItems < 1 || maxSessionRunEvidenceItems < 1 || maxProductArtifactBytes < 1
                    || maxProductArtifactChunkBytes < 1 || maxProductArtifactPageBytes < 1
                    || maxProductArtifactContextBytes < 1 || maxWorkspaceReferenceResults < 1
                    || maxWorkspacePreviewBytes < 1 || maxWorkspacePreviewLines < 1 || maxGitDeliveryFiles < 1
                    || maxSkillResults < 1 || maxActiveSkills < 1 || maxSkillContextBytes < 1 || maxActiveRuns < 1
                    || maxProcessRuns < maxActiveRuns || maxTerminalSessions < 1 || maxTerminalReadCharacters < 1
                    || maxTerminalWriteCharacters < 1 || maxTerminalRetainedCharacters < maxTerminalReadCharacters
                    || parallelRuns != (maxActiveRuns > 1)) {
                throw new IllegalArgumentException("Runtime capability limits must be positive");
            }
        }
    }

    public record ManagedWorktreeCreateParams(String sessionId) {
        public ManagedWorktreeCreateParams {
            sessionId = text(sessionId, "sessionId", 160);
        }
    }

    public record ManagedWorktreeCreateResult(String sessionId, String workspacePath, String repositoryRoot,
            String baseBranch, String baseCommit, boolean sourceDirty) {
        public ManagedWorktreeCreateResult {
            sessionId = text(sessionId, "sessionId", 160);
            workspacePath = displayText(workspacePath, "workspacePath", 8_192, false);
            repositoryRoot = displayText(repositoryRoot, "repositoryRoot", 8_192, false);
            baseBranch = displayText(baseBranch, "baseBranch", 512, true);
            baseCommit = text(baseCommit, "baseCommit", 64);
            if (!baseCommit.matches("[0-9a-f]{40,64}")) {
                throw new IllegalArgumentException("baseCommit must be a full hexadecimal object identity");
            }
        }
    }

    public enum TerminalStatus {
        RUNNING,
        EXITED
    }

    public record TerminalListParams(String sessionId) {
        public TerminalListParams {
            sessionId = text(sessionId, "sessionId", 160);
        }
    }

    public record TerminalSnapshot(String terminalId, String sessionId, String title, TerminalStatus status,
            long outputCursor, int exitCode) {
        public TerminalSnapshot {
            terminalId = text(terminalId, "terminalId", 160);
            sessionId = text(sessionId, "sessionId", 160);
            title = displayText(title, "title", 160, false);
            status = Objects.requireNonNull(status, "status");
            if (outputCursor < 0 || (status == TerminalStatus.RUNNING && exitCode != -1)
                    || (status == TerminalStatus.EXITED && exitCode < 0)) {
                throw new IllegalArgumentException("terminal lifecycle facts are inconsistent");
            }
        }
    }

    public record TerminalListResult(List<TerminalSnapshot> terminals) {
        public TerminalListResult {
            terminals = List.copyOf(Objects.requireNonNull(terminals, "terminals"));
            if (terminals.size() > MAX_TERMINAL_SESSIONS) {
                throw new IllegalArgumentException("terminal list exceeds the Host session bound");
            }
        }
    }

    public record TerminalOpenParams(String sessionId, int columns, int rows) {
        public TerminalOpenParams {
            sessionId = text(sessionId, "sessionId", 160);
            terminalDimensions(columns, rows);
        }
    }

    public record TerminalOpenResult(TerminalSnapshot terminal, String output, long nextCursor, boolean truncated) {
        public TerminalOpenResult {
            terminal = Objects.requireNonNull(terminal, "terminal");
            output = terminalOutput(output, "output");
            if (nextCursor < output.length() || nextCursor > terminal.outputCursor()
                    || truncated != (nextCursor > output.length())) {
                throw new IllegalArgumentException("terminal open cursor is inconsistent");
            }
        }
    }

    public record TerminalReadParams(String terminalId, long cursor, int maxCharacters) {
        public TerminalReadParams {
            terminalId = text(terminalId, "terminalId", 160);
            if (cursor < 0 || maxCharacters < 1 || maxCharacters > MAX_TERMINAL_READ_CHARACTERS) {
                throw new IllegalArgumentException("terminal read bounds are invalid");
            }
        }
    }

    public record TerminalReadResult(TerminalSnapshot terminal, String output, long nextCursor, boolean truncated) {
        public TerminalReadResult {
            terminal = Objects.requireNonNull(terminal, "terminal");
            output = terminalOutput(output, "output");
            if (nextCursor < 0 || nextCursor > terminal.outputCursor()) {
                throw new IllegalArgumentException("terminal read cursor is inconsistent");
            }
        }
    }

    public record TerminalWriteParams(String terminalId, String input) {
        public TerminalWriteParams {
            terminalId = text(terminalId, "terminalId", 160);
            input = Objects.requireNonNull(input, "input");
            if (input.isEmpty() || input.length() > MAX_TERMINAL_WRITE_CHARACTERS) {
                throw new IllegalArgumentException("terminal input is empty or oversized");
            }
        }
    }

    public record TerminalWriteResult(String terminalId, boolean accepted) {
        public TerminalWriteResult {
            terminalId = text(terminalId, "terminalId", 160);
        }
    }

    public record TerminalResizeParams(String terminalId, int columns, int rows) {
        public TerminalResizeParams {
            terminalId = text(terminalId, "terminalId", 160);
            terminalDimensions(columns, rows);
        }
    }

    public record TerminalResizeResult(String terminalId, int columns, int rows, boolean accepted) {
        public TerminalResizeResult {
            terminalId = text(terminalId, "terminalId", 160);
            terminalDimensions(columns, rows);
        }
    }

    public record TerminalCloseParams(String terminalId) {
        public TerminalCloseParams {
            terminalId = text(terminalId, "terminalId", 160);
        }
    }

    public record TerminalCloseResult(String terminalId, boolean closed) {
        public TerminalCloseResult {
            terminalId = text(terminalId, "terminalId", 160);
        }
    }

    /**
     * Immutable model-profile choice for a newly published branch.
     */
    public enum SessionForkModelProfile {
        /**
         * Copy the source Session's exact provider/model semantics.
         */
        INHERIT,
        /**
         * Bind the product Host's current provider/model semantics.
         */
        CURRENT
    }

    /**
     * Shape of the latest committed entry in a persisted Session.
     */
    public enum SessionCompletion {
        /**
         * A visible assistant answer completed the committed history.
         */
        COMPLETED,
        /**
         * The committed history ended before a visible assistant answer.
         */
        INCOMPLETE
    }

    /**
     * Physical checkout in which one Session's tools and terminals execute.
     */
    public enum ExecutionEnvironmentKind {
        LOCAL,
        WORKTREE
    }

    /**
     * Java-authoritative next action for a persisted Session.
     */
    public enum SessionContinuation {
        /**
         * The next run must use ordinary NORMAL admission.
         */
        NORMAL,
        /**
         * A fresh Host-issued package can be consumed once with RECOVERY.
         */
        RECOVERY,
        /**
         * The incomplete boundary must first be preserved with session/recover.
         */
        RECOVERY_REQUIRED
    }

    /**
     * Explicit client intent required for every run admission.
     */
    public enum RunIntent {
        /**
         * New Session or continuation from a completed assistant boundary.
         */
        NORMAL,
        /**
         * One attempt from a fresh Host-issued recovery branch.
         */
        RECOVERY,
        /**
         * One explicit attempt to prove or repair an exact partial delivery.
         */
        DELIVERY_RECOVERY
    }

    /**
     * User-selected approval posture for one exact run.
     *
     * <p>This controls approval prompts for local effects without changing the
     * task's execution semantics.</p>
     */
    public enum RunApprovalPolicy {
        /**
         * Ask before every workspace mutation and command.
         */
        REQUEST_APPROVAL,
        /**
         * Automatically approve structurally confined workspace edits and ask
         * before commands or other detected-risk mutations.
         */
        AUTO_REVIEW,
        /**
         * Never prompt; execute with the Host's already-configured authority.
         */
        FULL_ACCESS
    }

    public enum RunCollaborationMode {
        DEFAULT,
        PLAN
    }

    /**
     * User-facing disposition of the latest terminal task in a persisted
     * Session. This projects existing Session/Run truth; it is not a new task
     * authority.
     */
    public enum ProductTaskOutcome {
        UNAVAILABLE,
        ANSWERED,
        CHANGES_READY,
        CHANGES_NEED_VERIFICATION,
        CHANGES_VERIFICATION_FAILED,
        DELIVERED,
        REVERTED,
        INCOMPLETE,
        UNKNOWN,
        CANCELLED,
        FAILED
    }

    /**
     * Java-authoritative disposition of one stable task submission identity.
     */
    public enum RunStartOutcome {
        /**
         * This request admitted and started a fresh Runtime run.
         */
        STARTED,
        /**
         * The exact USER identity was already committed to this Session.
         */
        ALREADY_COMMITTED
    }

    /**
     * Bounded request for the host's newest project-scoped sessions.
     */
    public record SessionListParams(int limit, boolean archived, String cursor) {
        public SessionListParams(int limit) {
            this(limit, false, "");
        }

        public SessionListParams(int limit, boolean archived) {
            this(limit, archived, "");
        }

        /**
         * @param limit maximum summaries requested
         * @param archived whether the archived rather than active collection is requested
         */
        public SessionListParams {
            if (limit < 1 || limit > MAX_SESSION_LIST_ENTRIES) {
                throw new IllegalArgumentException("limit must be in [1, 100]");
            }
            cursor = Objects.requireNonNull(cursor, "cursor");
            if (cursor.length() > MAX_SESSION_LIST_CURSOR_CHARACTERS
                    || !cursor.isEmpty() && !cursor.matches("[A-Za-z0-9_-]+")) {
                throw new IllegalArgumentException("cursor must be an empty or bounded opaque token");
            }
        }
    }

    /**
     * Bounded read of local projects and their newest persisted tasks.
     */
    public record ProjectListParams(int projectLimit, int sessionLimit) {
        public ProjectListParams {
            if (projectLimit < 1 || projectLimit > MAX_PROJECT_LIST_ENTRIES) {
                throw new IllegalArgumentException("projectLimit must be in [1, 32]");
            }
            if (sessionLimit < 1 || sessionLimit > MAX_PROJECT_SESSION_ENTRIES) {
                throw new IllegalArgumentException("sessionLimit must be in [1, 12]");
            }
        }
    }

    /**
     * Bounded query across the Java-owned local project task directory.
     */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_ABSENT)
    public record ProjectTaskSearchParams(String query, int limit, boolean archived, Optional<String> workspacePath) {
        public ProjectTaskSearchParams(String query, int limit, boolean archived) {
            this(query, limit, archived, Optional.empty());
        }

        public ProjectTaskSearchParams {
            query = text(query, "query", 160);
            workspacePath.ifPresent(path -> {
                if (!path.equals(displayText(path, "workspacePath", 4_096, false))) {
                    throw new IllegalArgumentException("workspacePath must be exact");
                }
            });
            if (limit < 1 || limit > MAX_SESSION_LIST_ENTRIES) {
                throw new IllegalArgumentException("limit must be in [1, 100]");
            }
        }
    }

    /**
     * Reversible active/archive collection transition for one exact Session.
     */
    public record SessionArchiveParams(String sessionId, boolean archived) {
        /**
         * Validates the exact Session identity.
         */
        public SessionArchiveParams {
            sessionId = text(sessionId, "sessionId", 160);
        }
    }

    /**
     * Exact accepted collection state, or a missing stale Session identity.
     */
    public record SessionArchiveResult(boolean found, String sessionId, boolean archived) {
        /**
         * Validates the returned exact Session identity.
         */
        public SessionArchiveResult {
            sessionId = text(sessionId, "sessionId", 160);
        }
    }

    /**
     * Irreversible deletion request for one exact settled Session.
     */
    public record SessionDeleteParams(String sessionId) {
        public SessionDeleteParams {
            sessionId = text(sessionId, "sessionId", 160);
        }
    }

    /**
     * Exact deletion outcome, including local secondary-cleanup settlement.
     */
    public record SessionDeleteResult(boolean deleted, String sessionId, boolean cleanupPending) {
        public SessionDeleteResult {
            sessionId = text(sessionId, "sessionId", 160);
        }
    }

    /**
     * User-owned title update for one exact persisted Session.
     */
    public record SessionRenameParams(String sessionId, String title) {
        /**
         * Validates bounded identity and untrusted one-line title input.
         */
        public SessionRenameParams {
            sessionId = text(sessionId, "sessionId", 160);
            title = content(title, "title", 512);
        }
    }

    /**
     * Exact accepted title, or a missing stale Session identity.
     */
    public record SessionRenameResult(boolean renamed, String sessionId, String title) {
        /**
         * Validates the rename identity and accepted display-safe title.
         */
        public SessionRenameResult {
            sessionId = text(sessionId, "sessionId", 160);
            title = displayText(title, "title", 160, !renamed);
            if (!renamed && !title.isEmpty()) {
                throw new IllegalArgumentException("A missing Session cannot return an accepted title");
            }
        }
    }

    /**
     * Bounded request for an exact Session's parent-closed family.
     */
    public record SessionLineageParams(String sessionId, int limit) {
        /**
         * @param sessionId exact project Session identity to locate
         * @param limit maximum parent-closed summaries requested
         */
        public SessionLineageParams {
            sessionId = text(sessionId, "sessionId", 160);
            if (limit < 1 || limit > MAX_SESSION_LINEAGE_ENTRIES) {
                throw new IllegalArgumentException("limit must be in [1, 512]");
            }
        }
    }

    /**
     * One human-recognizable persisted session row.
     */
    public record SessionSummary(String sessionId, String title, String updatedAt, long messageCount, String provider,
            String model, String reasoningEffort, int maxOutputTokens, SessionCompletion completion,
            SessionContinuation continuation, String forkedFromSessionId, long forkedFromVersion,
            ProductTaskOutcome taskOutcome, ExecutionEnvironmentKind executionEnvironment) {
        /**
         * @param sessionId persisted opaque conversation identity
         * @param title bounded first-task title
         * @param updatedAt last committed data modification time
         * @param messageCount committed journal-entry count
         * @param provider Session-bound Provider identity
         * @param model Session-bound model identity
         * @param reasoningEffort optional Provider reasoning mode
         * @param maxOutputTokens Session-bound ceiling for explicit output-token requests, not an automatic wire limit
         * @param completion shape of the latest committed entry
         * @param continuation exact next admission action
         * @param forkedFromSessionId parent identity, or empty for a root session
         * @param forkedFromVersion exact copied parent version, or zero for a root
         * @param taskOutcome latest retained product disposition
         */
        public SessionSummary {
            sessionId = text(sessionId, "sessionId", 160);
            title = text(title, "title", 160);
            if (title
                .codePoints()
                .anyMatch(value -> (value >= Character.MIN_SURROGATE && value <= Character.MAX_SURROGATE)
                        || Character.isISOControl(value) || Character.getType(value) == Character.FORMAT)) {
                throw new IllegalArgumentException("title must not contain control or format characters");
            }
            updatedAt = text(updatedAt, "updatedAt", 128);
            try {
                Instant.parse(updatedAt);
            } catch (DateTimeParseException invalid) {
                throw new IllegalArgumentException("updatedAt must be an ISO-8601 instant", invalid);
            }
            if (messageCount < 1) {
                throw new IllegalArgumentException("messageCount must be positive");
            }
            provider = displayText(provider, "provider", 64, false);
            model = displayText(model, "model", 256, false);
            reasoningEffort = displayText(reasoningEffort, "reasoningEffort", 64, true);
            if (maxOutputTokens < 1 || maxOutputTokens > 1_000_000) {
                throw new IllegalArgumentException("maxOutputTokens must be in [1, 1000000]");
            }
            completion = Objects.requireNonNull(completion, "completion");
            continuation = Objects.requireNonNull(continuation, "continuation");
            taskOutcome = Objects.requireNonNull(taskOutcome, "taskOutcome");
            executionEnvironment = Objects.requireNonNull(executionEnvironment, "executionEnvironment");
            if ((completion == SessionCompletion.COMPLETED) != (continuation == SessionContinuation.NORMAL)) {
                throw new IllegalArgumentException(
                        "completed Sessions require NORMAL continuation; incomplete Sessions require recovery");
            }
            forkedFromSessionId = optionalText(forkedFromSessionId, "forkedFromSessionId", 160);
            if (forkedFromSessionId.isEmpty()) {
                if (forkedFromVersion != 0) {
                    throw new IllegalArgumentException("root sessions must have forkedFromVersion zero");
                }
            } else if (forkedFromSessionId.equals(sessionId) || forkedFromVersion < 1
                    || forkedFromVersion > messageCount) {
                throw new IllegalArgumentException("session fork lineage is inconsistent");
            }
        }
    }

    /**
     * One local project and a bounded newest-first preview of its tasks.
     */
    public record ProjectSummary(String workspacePath, String name, String updatedAt, List<SessionSummary> sessions) {
        public ProjectSummary {
            workspacePath = text(workspacePath, "workspacePath", 4_096);
            name = text(name, "name", 256);
            updatedAt = text(updatedAt, "updatedAt", 128);
            try {
                Instant.parse(updatedAt);
            } catch (DateTimeParseException invalid) {
                throw new IllegalArgumentException("updatedAt must be an ISO-8601 instant", invalid);
            }
            sessions = List.copyOf(Objects.requireNonNull(sessions, "sessions"));
            if (sessions.size() > MAX_PROJECT_SESSION_ENTRIES || sessions.stream().anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException("project sessions exceed their bounded preview");
            }
            Instant previous = null;
            HashSet<String> identities = new HashSet<>();
            for (SessionSummary session : sessions) {
                if (!identities.add(session.sessionId())) {
                    throw new IllegalArgumentException("project sessions must have unique identities");
                }
                Instant current = Instant.parse(session.updatedAt());
                if (previous != null && current.isAfter(previous)) {
                    throw new IllegalArgumentException("project sessions must be newest-first");
                }
                previous = current;
            }
        }
    }

    /**
     * Request to branch one committed session under a fresh identity.
     */
    public record SessionForkParams(String sourceSessionId, String targetSessionId, long sourceVersion,
            SessionForkModelProfile modelProfile) {
        /**
         * @param sourceSessionId existing committed session identity
         * @param targetSessionId fresh identity to publish atomically
         * @param sourceVersion {@code -1} for latest, otherwise exact committed version
         * @param modelProfile immutable model-profile choice for the branch
         */
        public SessionForkParams {
            sourceSessionId = text(sourceSessionId, "sourceSessionId", 160);
            targetSessionId = text(targetSessionId, "targetSessionId", 160);
            if (sourceSessionId.equals(targetSessionId)) {
                throw new IllegalArgumentException("source and target sessions must differ");
            }
            if (sourceVersion != -1 && (sourceVersion < 1 || sourceVersion > 9_007_199_254_740_991L)) {
                throw new IllegalArgumentException("sourceVersion must be -1 or a positive safe integer");
            }
            modelProfile = Objects.requireNonNull(modelProfile, "modelProfile");
        }
    }

    /**
     * Exact lineage returned only after the target package is published.
     */
    public record SessionForkResult(String sourceSessionId, String targetSessionId, long sourceVersion, String provider,
            String model, String reasoningEffort, int maxOutputTokens, String createdAt) {
        /**
         * @param sourceSessionId copied source identity
         * @param targetSessionId newly published branch identity
         * @param sourceVersion exact committed source snapshot copied
         * @param provider immutable target Provider identity
         * @param model immutable target model identity
         * @param reasoningEffort immutable target reasoning mode, or empty
         * @param maxOutputTokens target profile ceiling for explicit output-token requests, not an automatic wire limit
         * @param createdAt branch publication time
         */
        public SessionForkResult {
            sourceSessionId = text(sourceSessionId, "sourceSessionId", 160);
            targetSessionId = text(targetSessionId, "targetSessionId", 160);
            if (sourceSessionId.equals(targetSessionId) || sourceVersion < 1) {
                throw new IllegalArgumentException("session fork result is inconsistent");
            }
            provider = displayText(provider, "provider", 64, false);
            model = displayText(model, "model", 256, false);
            reasoningEffort = displayText(reasoningEffort, "reasoningEffort", 64, true);
            if (maxOutputTokens < 1 || maxOutputTokens > 1_000_000) {
                throw new IllegalArgumentException("maxOutputTokens must be in [1, 1000000]");
            }
            createdAt = text(createdAt, "createdAt", 128);
            try {
                Instant.parse(createdAt);
            } catch (DateTimeParseException invalid) {
                throw new IllegalArgumentException("createdAt must be an ISO-8601 instant", invalid);
            }
        }
    }

    /**
     * Request to preserve an incomplete tip in a fresh recovery branch.
     */
    public record SessionRecoverParams(String sourceSessionId, String targetSessionId,
            SessionForkModelProfile modelProfile) {
        /**
         * Validates distinct bounded identities and an explicit profile.
         */
        public SessionRecoverParams {
            sourceSessionId = text(sourceSessionId, "sourceSessionId", 160);
            targetSessionId = text(targetSessionId, "targetSessionId", 160);
            if (sourceSessionId.equals(targetSessionId)) {
                throw new IllegalArgumentException("source and target sessions must differ");
            }
            modelProfile = Objects.requireNonNull(modelProfile, "modelProfile");
        }
    }

    /**
     * Roles admitted to the user-visible Session transcript projection.
     */
    public enum SessionTranscriptRole {
        /**
         * Committed user prompt.
         */
        USER,
        /**
         * Committed assistant message, optionally proposing bounded Tool identities.
         */
        ASSISTANT,
        /**
         * Committed Tool settlement correlated to one prior Tool identity.
         */
        TOOL
    }

    /**
     * One bounded Tool identity and canonical input safe for historical timeline reconstruction.
     */
    public record SessionTranscriptToolCall(String toolCallId, String toolName, String argumentsJson,
            boolean argumentsTruncated) {
        /**
         * Validates identity, display-safe name and bounded canonical arguments.
         */
        public SessionTranscriptToolCall {
            toolCallId = text(toolCallId, "toolCallId", 160);
            toolName = displayText(toolName, "toolName", 128, false);
            argumentsJson = Objects.requireNonNull(argumentsJson, "argumentsJson");
            if (argumentsJson.getBytes(StandardCharsets.UTF_8).length > MAX_SESSION_TRANSCRIPT_TOOL_ARGUMENT_BYTES
                    || argumentsTruncated && !argumentsJson.isEmpty()) {
                throw new IllegalArgumentException(
                        "Tool arguments exceed their bound or have an invalid truncation shape");
            }
        }
    }

    /**
     * One Java-issued structured reference safe for USER transcript display.
     */
    public record SessionTranscriptPromptReference(String type, String label) {
        public SessionTranscriptPromptReference {
            type = displayText(type, "type", 64, false);
            label = displayText(label, "label", 512, false);
        }
    }

    /**
     * One Java-issued attachment fact safe for USER transcript display.
     */
    public record SessionTranscriptPromptAttachment(String kind, String label, String mediaType, long bytes) {
        public SessionTranscriptPromptAttachment {
            kind = displayText(kind, "kind", 64, false);
            label = displayText(label, "label", 512, false);
            mediaType = AppProtocolValues.mediaType(mediaType);
            if (bytes < 1 || bytes > MAX_PRODUCT_ARTIFACT_BYTES) {
                throw new IllegalArgumentException("bytes are outside the Product artifact bound");
            }
        }
    }

    /**
     * Backward-page request over one immutable Session snapshot.
     */
    public record SessionTranscriptParams(String sessionId, long snapshotVersion, long beforeSequence, int maxItems) {
        /**
         * Validates an initial or snapshot-bound backward cursor.
         */
        public SessionTranscriptParams {
            sessionId = text(sessionId, "sessionId", 160);
            if (snapshotVersion == -1) {
                if (beforeSequence != 0) {
                    throw new IllegalArgumentException("an unbound transcript request must use beforeSequence zero");
                }
            } else {
                if (snapshotVersion < 0 || snapshotVersion == Long.MAX_VALUE || beforeSequence < 1
                        || beforeSequence > snapshotVersion + 1) {
                    throw new IllegalArgumentException("bound transcript cursor is outside its snapshot");
                }
            }
            if (maxItems < 1 || maxItems > MAX_SESSION_TRANSCRIPT_ITEMS) {
                throw new IllegalArgumentException("maxItems must be in [1, 512]");
            }
        }
    }

    /**
     * One sanitized, committed item safe for first-party transcript rendering.
     */
    public record SessionTranscriptItem(long sequence, String runId, String messageId, SessionTranscriptRole role,
            String content, boolean contentTruncated, boolean unsafeCharactersReplaced,
            List<SessionTranscriptPromptReference> promptReferences,
            List<SessionTranscriptPromptAttachment> promptAttachments, boolean structuredInputTruncated,
            List<SessionTranscriptToolCall> toolCalls, boolean toolCallsTruncated, String inResponseTo, String toolName,
            String toolOutcome, String toolErrorCode, String createdAt) {
        /**
         * Validates one bounded visible item.
         */
        public SessionTranscriptItem {
            if (sequence < 1) {
                throw new IllegalArgumentException("sequence must be positive");
            }
            runId = text(runId, "runId", 160);
            messageId = text(messageId, "messageId", 160);
            role = Objects.requireNonNull(role, "role");
            content = AppProtocolValues.content(content, "content", 32_768);
            if (content.getBytes(StandardCharsets.UTF_8).length > MAX_SESSION_TRANSCRIPT_ITEM_BYTES
                    || hasUnsafeDisplayCharacters(content)) {
                throw new IllegalArgumentException("content exceeds its UTF-8 bound or is unsafe to display");
            }
            promptReferences = List.copyOf(Objects.requireNonNull(promptReferences, "promptReferences"));
            promptAttachments = List.copyOf(Objects.requireNonNull(promptAttachments, "promptAttachments"));
            if (promptReferences.size() > 256 || promptAttachments.size() > 32
                    || promptReferences.stream().anyMatch(Objects::isNull)
                    || promptAttachments.stream().anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException("structured USER display exceeds its item bound");
            }
            toolCalls = List.copyOf(Objects.requireNonNull(toolCalls, "toolCalls"));
            if (toolCalls.size() > MAX_SESSION_TRANSCRIPT_TOOL_CALLS_PER_ITEM
                    || toolCalls.stream().anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException("toolCalls exceeds its bounded item count");
            }
            inResponseTo = optionalText(inResponseTo, "inResponseTo", 160);
            toolName = displayText(toolName, "toolName", 128, true);
            toolOutcome = displayText(toolOutcome, "toolOutcome", 64, true);
            toolErrorCode = displayText(toolErrorCode, "toolErrorCode", 128, true);
            if (role == SessionTranscriptRole.USER
                    && (content.isEmpty() || !toolCalls.isEmpty() || toolCallsTruncated || !inResponseTo.isEmpty()
                    || !toolName.isEmpty() || !toolOutcome.isEmpty() || !toolErrorCode.isEmpty())
                    || role == SessionTranscriptRole.ASSISTANT
                    && (!promptReferences.isEmpty() || !promptAttachments.isEmpty() || structuredInputTruncated
                    || !inResponseTo.isEmpty() || !toolName.isEmpty() || !toolOutcome.isEmpty()
                    || !toolErrorCode.isEmpty() || toolCalls.isEmpty() && content.isEmpty())
                    || role == SessionTranscriptRole.TOOL
                    && (!promptReferences.isEmpty() || !promptAttachments.isEmpty() || structuredInputTruncated
                    || !content.isEmpty() || !toolCalls.isEmpty() || toolCallsTruncated || inResponseTo.isEmpty()
                    || toolName.isEmpty() || toolOutcome.isEmpty())) {
                throw new IllegalArgumentException("transcript item has an invalid role-dependent shape");
            }
            createdAt = text(createdAt, "createdAt", 128);
            try {
                Instant.parse(createdAt);
            } catch (DateTimeParseException invalid) {
                throw new IllegalArgumentException("createdAt must be an ISO-8601 instant", invalid);
            }
        }

        @Override
        public String toString() {
            return "SessionTranscriptItem[sequence=" + sequence + ", runId=" + runId + ", messageId=" + messageId
                    + ", role=" + role + ", contentBytes=" + content.getBytes(StandardCharsets.UTF_8).length
                    + ", contentTruncated=" + contentTruncated + ", toolCalls=" + toolCalls.size() + ", toolResult="
                    + !inResponseTo.isEmpty() + ']';
        }
    }

    /**
     * Newest-window transcript result bound to one immutable Session version.
     */
    public record SessionTranscriptResult(String sessionId, boolean found, long snapshotVersion, long beforeSequence,
            List<SessionTranscriptItem> items, boolean hasMore, long nextBeforeSequence) {
        /**
         * Validates missing and found result shapes plus backward pagination.
         */
        public SessionTranscriptResult {
            sessionId = text(sessionId, "sessionId", 160);
            items = List.copyOf(Objects.requireNonNull(items, "items"));
            if (items.size() > MAX_SESSION_TRANSCRIPT_ITEMS) {
                throw new IllegalArgumentException("items must contain at most 512 entries");
            }
            if (!found) {
                if (snapshotVersion != 0 || beforeSequence != 0 || !items.isEmpty() || hasMore
                        || nextBeforeSequence != 0) {
                    throw new IllegalArgumentException("a missing transcript result must be empty");
                }
            } else {
                if (snapshotVersion < 0 || snapshotVersion == Long.MAX_VALUE || beforeSequence < 1
                        || beforeSequence > snapshotVersion + 1) {
                    throw new IllegalArgumentException("transcript result cursor is outside its snapshot");
                }
                long previous = 0;
                int contentBytes = 0;
                int toolCalls = 0;
                HashSet<String> identities = new HashSet<>();
                for (SessionTranscriptItem item : items) {
                    Objects.requireNonNull(item, "items item");
                    if (item.sequence() <= previous || item.sequence() >= beforeSequence
                            || !identities.add(item.messageId())) {
                        throw new IllegalArgumentException("transcript items must be unique and ascending");
                    }
                    contentBytes = Math.addExact(contentBytes, item.content().getBytes(StandardCharsets.UTF_8).length);
                    for (SessionTranscriptToolCall call : item.toolCalls()) {
                        contentBytes = Math.addExact(contentBytes,
                                call.argumentsJson().getBytes(StandardCharsets.UTF_8).length);
                    }
                    toolCalls = Math.addExact(toolCalls, item.toolCalls().size());
                    if (contentBytes > MAX_SESSION_TRANSCRIPT_PAGE_BYTES) {
                        throw new IllegalArgumentException("transcript result exceeds its content byte bound");
                    }
                    if (toolCalls > MAX_SESSION_TRANSCRIPT_TOOL_CALLS_PER_PAGE) {
                        throw new IllegalArgumentException("transcript result exceeds its Tool identity bound");
                    }
                    previous = item.sequence();
                }
                if (hasMore) {
                    if (items.isEmpty() || nextBeforeSequence != items.get(0).sequence()) {
                        throw new IllegalArgumentException("continued transcript result has an invalid cursor");
                    }
                } else if (nextBeforeSequence != 0) {
                    throw new IllegalArgumentException("complete transcript result must use cursor zero");
                }
            }
        }
    }

    /**
     * Opens one Product task with a bounded recent Timeline and its
     * interaction-critical Java-authoritative projections.
     */
    public record SessionOpenParams(String sessionId, int maxTranscriptItems, int maxEvidenceItems) {
        /**
         * Validates one exact task identity and the two independently bounded windows.
         */
        public SessionOpenParams {
            sessionId = text(sessionId, "sessionId", 160);
            if (maxTranscriptItems < 1 || maxTranscriptItems > MAX_SESSION_TRANSCRIPT_ITEMS) {
                throw new IllegalArgumentException("maxTranscriptItems must be in [1, 512]");
            }
            if (maxEvidenceItems < 1 || maxEvidenceItems > MAX_SESSION_RUN_EVIDENCE_ITEMS) {
                throw new IllegalArgumentException("maxEvidenceItems must be in [1, 128]");
            }
        }
    }

    /**
     * One bounded first-screen Product read model. Transcript and terminal
     * evidence share the exact immutable Session snapshot; independently
     * revisioned Brief and Input facts retain their own authoritative identity.
     */
    public record SessionOpenResult(String sessionId, SessionTranscriptResult transcript, SessionInputListResult inputs,
            TaskBriefReadResult brief, TaskCriterionEvidenceResult criterionEvidence,
            SessionRunEvidenceResult evidence) {
        /**
         * Rejects mixed-task or mixed-snapshot aggregates at the protocol boundary.
         */
        public SessionOpenResult {
            sessionId = text(sessionId, "sessionId", 160);
            transcript = Objects.requireNonNull(transcript, "transcript");
            inputs = Objects.requireNonNull(inputs, "inputs");
            brief = Objects.requireNonNull(brief, "brief");
            criterionEvidence = Objects.requireNonNull(criterionEvidence, "criterionEvidence");
            evidence = Objects.requireNonNull(evidence, "evidence");
            if (!sessionId.equals(transcript.sessionId()) || !sessionId.equals(inputs.sessionId())
                    || !sessionId.equals(brief.sessionId()) || !sessionId.equals(criterionEvidence.sessionId())
                    || !sessionId.equals(evidence.sessionId())) {
                throw new IllegalArgumentException("Session open projections must share one Session identity");
            }
            if (criterionEvidence.briefRevision() != brief.revision()
                    || !criterionEvidence
                .criteria()
                .stream()
                .map(TaskCriterionEvidence::criterionId)
                .toList()
                .equals(brief.successCriteria().stream().map(TaskBriefItem::id).toList())) {
                throw new IllegalArgumentException("Criterion evidence must match the exact task brief revision");
            }
            if (transcript.found() != evidence.found()
                    || transcript.found() && transcript.snapshotVersion() != evidence.snapshotVersion()) {
                throw new IllegalArgumentException("Session open evidence must match the transcript snapshot");
            }
        }
    }

    /**
     * Request for all actionable retained inputs of one exact Session.
     */
    public record SessionInputListParams(String sessionId) {
        /**
         * Validates the exact Session identity.
         */
        public SessionInputListParams {
            sessionId = text(sessionId, "sessionId", 160);
        }
    }

    /**
     * Retained-input placement selected against one target run.
     */
    public enum SessionInputPlacement {
        /**
         * Apply at the next safe boundary of the target run.
         */
        STEERING,
        /**
         * Apply after the target run's current candidate answer.
         */
        FOLLOW_UP
    }

    /**
     * Actionable or unsettled lifecycle projected from the Harness inbox.
     */
    public enum SessionInputStatus {
        /**
         * Accepted and waiting for a run-boundary claim.
         */
        PENDING,
        /**
         * Claimed but not yet proven in the Session journal.
         */
        CLAIMED,
        /**
         * Awaiting exact Session reconciliation after a terminal boundary.
         */
        RECONCILING,
        /**
         * Retained follow-up paused when its target run stopped.
         */
        PAUSED,
        /**
         * Run-specific steering proven not to have been applied.
         */
        NOT_APPLIED,
        /**
         * Exact input is committed in the append-only Session journal.
         */
        CONSUMED,
        /**
         * User explicitly discarded the editable retained input.
         */
        DISCARDED
    }

    /**
     * One display-safe retained-input projection with optimistic revision.
     */
    public record SessionInputItem(String inputId, String targetRunId, SessionInputPlacement placement,
            SessionInputStatus status, long revision, String preview, boolean previewTruncated,
            boolean unsafeCharactersReplaced, String createdAt, String updatedAt) {
        /**
         * Validates bounded identity, content, revision and time facts.
         */
        public SessionInputItem {
            inputId = text(inputId, "inputId", 160);
            targetRunId = text(targetRunId, "targetRunId", 160);
            placement = Objects.requireNonNull(placement, "placement");
            status = Objects.requireNonNull(status, "status");
            if (revision < 1 || revision > 9_007_199_254_740_991L) {
                throw new IllegalArgumentException("revision must be a positive safe integer");
            }
            preview = AppProtocolValues.content(preview, "preview", 4_096);
            if (preview.isEmpty() || hasUnsafeDisplayCharacters(preview)) {
                throw new IllegalArgumentException("preview must be non-empty and safe to display");
            }
            createdAt = instant(createdAt, "createdAt");
            updatedAt = instant(updatedAt, "updatedAt");
            if (Instant.parse(updatedAt).isBefore(Instant.parse(createdAt))) {
                throw new IllegalArgumentException("updatedAt cannot precede createdAt");
            }
        }

        @Override
        public String toString() {
            return "SessionInputItem[inputId=" + inputId + ", targetRunId=" + targetRunId + ", placement=" + placement
                    + ", status=" + status + ", revision=" + revision + ", previewChars=" + preview.length()
                    + ", previewTruncated=" + previewTruncated + ']';
        }
    }

    /**
     * Immutable actionable-input snapshot for one Session.
     */
    public record SessionInputListResult(String sessionId, List<SessionInputItem> items) {
        /**
         * Validates bounded unique FIFO input facts.
         */
        public SessionInputListResult {
            sessionId = text(sessionId, "sessionId", 160);
            items = List.copyOf(Objects.requireNonNull(items, "items"));
            if (items.size() > MAX_SESSION_INPUT_ITEMS || items.stream().anyMatch(Objects::isNull)
                    || items.stream().map(SessionInputItem::inputId).distinct().count() != items.size()) {
                throw new IllegalArgumentException("Session input result is too large or ambiguous");
            }
        }
    }

    /**
     * Request for one exact retained Product prompt.
     */
    public record SessionInputReadParams(String sessionId, String inputId) {
        /**
         * Validates exact Session and input identities.
         */
        public SessionInputReadParams {
            sessionId = text(sessionId, "sessionId", 160);
            inputId = text(inputId, "inputId", 160);
        }
    }

    /**
     * Exact structured prompt snapshot for a retained input.
     */
    public record SessionInputReadResult(String sessionId, String inputId, boolean structurePreserved,
            ProductPromptSubmission prompt) {
        /**
         * Validates identity and the editor-independent prompt document.
         */
        public SessionInputReadResult {
            sessionId = text(sessionId, "sessionId", 160);
            inputId = text(inputId, "inputId", 160);
            prompt = Objects.requireNonNull(prompt, "prompt");
        }

        @Override
        public String toString() {
            return "SessionInputReadResult[sessionId=" + sessionId + ", inputId=" + inputId + ", structurePreserved="
                    + structurePreserved + ", promptParts=" + prompt.parts().size() + ", attachments="
                    + prompt.attachments().size() + ']';
        }
    }

    /**
     * Optimistic structured-content replacement for one retained input.
     */
    public record SessionInputReplaceParams(String sessionId, String inputId, long expectedRevision,
            ProductPromptSubmission prompt) {
        /**
         * Validates exact identity, safe revision and replacement prompt.
         */
        public SessionInputReplaceParams {
            sessionId = text(sessionId, "sessionId", 160);
            inputId = text(inputId, "inputId", 160);
            expectedRevision = positiveSafeInteger(expectedRevision, "expectedRevision");
            prompt = Objects.requireNonNull(prompt, "prompt");
        }

        @Override
        public String toString() {
            return "SessionInputReplaceParams[sessionId=" + sessionId + ", inputId=" + inputId + ", expectedRevision="
                    + expectedRevision + ", promptParts=" + prompt.parts().size() + ", attachments="
                    + prompt.attachments().size() + ']';
        }
    }

    /**
     * Optimistic discard or placement mutation for one retained input.
     */
    public record SessionInputMutationParams(String sessionId, String inputId, long expectedRevision) {
        /**
         * Validates exact identity and safe optimistic revision.
         */
        public SessionInputMutationParams {
            sessionId = text(sessionId, "sessionId", 160);
            inputId = text(inputId, "inputId", 160);
            expectedRevision = positiveSafeInteger(expectedRevision, "expectedRevision");
        }
    }

    /**
     * Closed authoritative outcome for an optimistic input mutation.
     */
    public enum SessionInputMutationOutcome {
        /**
         * Mutation committed before the claim boundary.
         */
        APPLIED,
        /**
         * Exact identity no longer exists.
         */
        NOT_FOUND,
        /**
         * Client revision is stale.
         */
        REVISION_CONFLICT,
        /**
         * Input has crossed the claim boundary.
         */
        NOT_EDITABLE,
        /**
         * Requested state or placement transition is invalid.
         */
        INVALID_TRANSITION
    }

    /**
     * Mutation outcome plus zero or one authoritative current item.
     */
    public record SessionInputMutationResult(String sessionId, String inputId, SessionInputMutationOutcome outcome,
            List<SessionInputItem> current) {
        /**
         * Validates exact identity and the optional current projection.
         */
        public SessionInputMutationResult {
            sessionId = text(sessionId, "sessionId", 160);
            inputId = text(inputId, "inputId", 160);
            outcome = Objects.requireNonNull(outcome, "outcome");
            current = List.copyOf(Objects.requireNonNull(current, "current"));
            if (current.size() > 1 || current.stream().anyMatch(Objects::isNull)
                    || (outcome == SessionInputMutationOutcome.NOT_FOUND && !current.isEmpty())
                    || (outcome != SessionInputMutationOutcome.NOT_FOUND && current.size() != 1)
                    || (!current.isEmpty() && !current.get(0).inputId().equals(inputId))) {
                throw new IllegalArgumentException("Session input mutation current item is inconsistent");
            }
        }
    }

    /**
     * Closed persisted Runtime terminal frame class for one Product run.
     */
    public enum SessionRunTerminalType {
        /**
         * The Runtime reached its normal completed boundary. Product delivery
         * readiness remains an independent fact in the terminal payload.
         */
        COMPLETED,
        /**
         * The Runtime was cancelled, failed, or ended with an unresolved outcome.
         */
        FAILED
    }

    /**
     * One Java-Host-owned terminal summary bound to a committed Session version.
     */
    public record SessionRunEvidence(long sessionVersion, String runId, String occurredAt,
            SessionRunTerminalType terminalType, Map<String, Object> data) {
        /**
         * Validates causal identity, timestamp, and bounded terminal facts.
         */
        public SessionRunEvidence {
            if (sessionVersion < 1 || sessionVersion > 9_007_199_254_740_991L) {
                throw new IllegalArgumentException("sessionVersion must be a positive safe integer");
            }
            runId = text(runId, "runId", 160);
            occurredAt = text(occurredAt, "occurredAt", 128);
            try {
                Instant.parse(occurredAt);
            } catch (DateTimeParseException invalid) {
                throw new IllegalArgumentException("occurredAt must be an ISO-8601 instant", invalid);
            }
            terminalType = Objects.requireNonNull(terminalType, "terminalType");
            data = jsonObject(data, "data");
        }

        @Override
        public String toString() {
            return "SessionRunEvidence[sessionVersion=" + sessionVersion + ", runId=" + runId + ", terminalType="
                    + terminalType + ", dataEntries=" + data.size() + ']';
        }
    }

    /**
     * Backward-page request for terminal evidence at one immutable Session snapshot.
     */
    public record SessionRunEvidenceParams(String sessionId, long snapshotVersion, long beforeVersion, int maxItems) {
        /**
         * Validates initial and fixed-snapshot cursor shapes.
         */
        public SessionRunEvidenceParams {
            sessionId = text(sessionId, "sessionId", 160);
            if (snapshotVersion < -1 || snapshotVersion > 9_007_199_254_740_991L || maxItems < 1
                    || maxItems > MAX_SESSION_RUN_EVIDENCE_ITEMS || snapshotVersion == -1 && beforeVersion != 0
                    || snapshotVersion >= 0 && beforeVersion != 0
                    && (beforeVersion < (snapshotVersion == 0 ? 1 : 2) || beforeVersion > snapshotVersion + 1)) {
                throw new IllegalArgumentException("invalid Session run-evidence cursor or bound");
            }
        }
    }

    /**
     * One newest-window terminal-evidence page from a fixed Session snapshot.
     */
    public record SessionRunEvidenceResult(String sessionId, boolean found, long snapshotVersion, long beforeVersion,
            List<SessionRunEvidence> items, boolean hasMore, long nextBeforeVersion) {
        /**
         * Validates missing, found, ordering, and continuation shapes.
         */
        public SessionRunEvidenceResult {
            sessionId = text(sessionId, "sessionId", 160);
            items = List.copyOf(Objects.requireNonNull(items, "items"));
            if (items.size() > MAX_SESSION_RUN_EVIDENCE_ITEMS) {
                throw new IllegalArgumentException("run evidence exceeds its page bound");
            }
            if (!found) {
                if (snapshotVersion != 0 || beforeVersion != 0 || !items.isEmpty() || hasMore || nextBeforeVersion != 0) {
                    throw new IllegalArgumentException("missing run evidence must be empty");
                }
            } else {
                if (snapshotVersion < 0 || beforeVersion < (snapshotVersion == 0 ? 1 : 2)
                        || beforeVersion > snapshotVersion + 1) {
                    throw new IllegalArgumentException("run-evidence result cursor is outside its snapshot");
                }
                long previous = 0;
                HashSet<String> identities = new HashSet<>();
                for (SessionRunEvidence item : items) {
                    Objects.requireNonNull(item, "items item");
                    if (item.sessionVersion() <= previous || item.sessionVersion() >= beforeVersion
                            || !identities.add(item.runId())) {
                        throw new IllegalArgumentException("run evidence must be unique and ascending");
                    }
                    previous = item.sessionVersion();
                }
                if (hasMore) {
                    if (items.isEmpty() || nextBeforeVersion != items.get(0).sessionVersion()) {
                        throw new IllegalArgumentException("continued evidence must point before its first item");
                    }
                } else if (nextBeforeVersion != 0) {
                    throw new IllegalArgumentException("complete evidence must use nextBeforeVersion zero");
                }
            }
        }
    }

    /**
     * Exact bounded Diff request for one restart-safe Session run.
     */
    public record SessionRunDiffParams(String sessionId, long sessionVersion, String runId, int cursor, int maxEntries) {
        /**
         * Validates immutable run identity and bounded forward paging.
         */
        public SessionRunDiffParams {
            sessionId = text(sessionId, "sessionId", 160);
            if (sessionVersion < 1 || sessionVersion > 9_007_199_254_740_991L) {
                throw new IllegalArgumentException("sessionVersion must be a positive safe integer");
            }
            runId = text(runId, "runId", 160);
            if (cursor < 0 || maxEntries < 1 || maxEntries > MAX_DIFF_ENTRIES) {
                throw new IllegalArgumentException("invalid Session run Diff cursor or bound");
            }
        }
    }

    /**
     * One immutable Diff page, or an explicit missing exact-run result.
     */
    public record SessionRunDiffResult(String sessionId, long sessionVersion, String runId, boolean found, int cursor,
            List<DiffEntry> entries, int nextCursor, int totalEntries, boolean truncated) {
        /**
         * Validates echoed identity, absence semantics, and contiguous paging.
         */
        public SessionRunDiffResult {
            sessionId = text(sessionId, "sessionId", 160);
            if (sessionVersion < 1 || sessionVersion > 9_007_199_254_740_991L) {
                throw new IllegalArgumentException("sessionVersion must be a positive safe integer");
            }
            runId = text(runId, "runId", 160);
            entries = List.copyOf(Objects.requireNonNull(entries, "entries"));
            if (cursor < 0 || entries.size() > MAX_DIFF_ENTRIES) {
                throw new IllegalArgumentException("invalid Session run Diff page");
            }
            if (!found) {
                if (!entries.isEmpty() || nextCursor != -1 || totalEntries != 0 || truncated) {
                    throw new IllegalArgumentException("missing Session run Diff must contain no evidence");
                }
            } else {
                if (totalEntries < 0 || cursor > totalEntries || cursor + entries.size() > totalEntries) {
                    throw new IllegalArgumentException("Session run Diff page exceeds its result");
                }
                int end = cursor + entries.size();
                if (nextCursor == -1 ? end != totalEntries : nextCursor != end) {
                    throw new IllegalArgumentException("Session run Diff cursor is not contiguous");
                }
                String previousPath = "";
                for (DiffEntry entry : entries) {
                    Objects.requireNonNull(entry, "entries item");
                    if (!previousPath.isEmpty() && entry.path().compareTo(previousPath) <= 0) {
                        throw new IllegalArgumentException("Session run Diff entries must be unique and ordered");
                    }
                    previousPath = entry.path();
                }
            }
        }
    }

    /**
     * Newest-first project-scoped session-list result.
     */
    public record SessionListResult(List<SessionSummary> sessions, String nextCursor, int totalSessions) {
        public SessionListResult(List<SessionSummary> sessions) {
            this(sessions, "", sessions.size());
        }

        /**
         * @param sessions bounded newest-first summaries
         */
        public SessionListResult {
            Objects.requireNonNull(sessions, "sessions");
            nextCursor = Objects.requireNonNull(nextCursor, "nextCursor");
            if (sessions.size() > MAX_SESSION_LIST_ENTRIES) {
                throw new IllegalArgumentException("sessions must contain at most 100 entries");
            }
            sessions = List.copyOf(sessions);
            if (sessions.size() > MAX_SESSION_LIST_ENTRIES) {
                throw new IllegalArgumentException("sessions must contain at most 100 entries");
            }
            if (totalSessions < sessions.size() || totalSessions > MAX_SESSION_CATALOG_ENTRIES) {
                throw new IllegalArgumentException("totalSessions must bound the page within the catalog limit");
            }
            if (nextCursor.length() > MAX_SESSION_LIST_CURSOR_CHARACTERS
                    || !nextCursor.isEmpty() && !nextCursor.matches("[A-Za-z0-9_-]+")) {
                throw new IllegalArgumentException("nextCursor must be an empty or bounded opaque token");
            }
            if (sessions.isEmpty() && !nextCursor.isEmpty()) {
                throw new IllegalArgumentException("an empty page cannot continue");
            }
            Instant previous = null;
            String previousIdentity = "";
            HashSet<String> identities = new HashSet<>();
            for (SessionSummary session : sessions) {
                Objects.requireNonNull(session, "sessions item");
                if (!identities.add(session.sessionId())) {
                    throw new IllegalArgumentException("sessions must have unique identities");
                }
                Instant current = Instant.parse(session.updatedAt());
                if (previous != null
                        && (current.isAfter(previous)
                        || current.equals(previous) && session.sessionId().compareTo(previousIdentity) <= 0)) {
                    throw new IllegalArgumentException("sessions must use stable newest-first ordering");
                }
                previous = current;
                previousIdentity = session.sessionId();
            }
        }
    }

    /**
     * Current-project-first, bounded local project directory.
     */
    public record ProjectListResult(List<ProjectSummary> projects) {
        public ProjectListResult {
            projects = List.copyOf(Objects.requireNonNull(projects, "projects"));
            if (projects.size() > MAX_PROJECT_LIST_ENTRIES || projects.stream().anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException("projects exceed their bounded result");
            }
            HashSet<String> paths = new HashSet<>();
            for (ProjectSummary project : projects) {
                if (!paths.add(project.workspacePath())) {
                    throw new IllegalArgumentException("projects must have unique workspace paths");
                }
            }
        }
    }

    /**
     * One exact project plus task identity returned by a directory search.
     */
    public record ProjectTaskSearchMatch(String workspacePath, String projectName, SessionSummary session) {
        public ProjectTaskSearchMatch {
            workspacePath = displayText(workspacePath, "workspacePath", 4_096, false);
            projectName = displayText(projectName, "projectName", 256, false);
            session = Objects.requireNonNull(session, "session");
        }
    }

    /**
     * Bounded newest-first task matches; truncation asks the user to refine.
     */
    public record ProjectTaskSearchResult(List<ProjectTaskSearchMatch> matches, int totalMatches, boolean truncated) {
        public ProjectTaskSearchResult {
            matches = List.copyOf(Objects.requireNonNull(matches, "matches"));
            if (matches.size() > MAX_SESSION_LIST_ENTRIES || matches.stream().anyMatch(Objects::isNull)
                    || totalMatches < matches.size() || totalMatches > MAX_SESSION_CATALOG_ENTRIES
                    || truncated != (totalMatches > matches.size())) {
                throw new IllegalArgumentException("project task search result is internally inconsistent");
            }
            HashSet<String> identities = new HashSet<>();
            Instant previous = null;
            String previousIdentity = "";
            for (ProjectTaskSearchMatch match : matches) {
                String identity = match.workspacePath() + "\n" + match.session().sessionId();
                if (!identities.add(identity)) {
                    throw new IllegalArgumentException("project task search matches must be unique");
                }
                Instant current = Instant.parse(match.session().updatedAt());
                if (previous != null
                        && (current.isAfter(previous)
                        || current.equals(previous) && match.session().sessionId().compareTo(previousIdentity) <= 0)) {
                    throw new IllegalArgumentException("project task search matches must be stable newest-first");
                }
                previous = current;
                previousIdentity = match.session().sessionId();
            }
        }
    }

    /**
     * Product theme preference; SYSTEM follows the operating-system setting.
     */
    public enum ProductTheme {
        /**
         * Follow the operating-system setting.
         */
        SYSTEM,
        /**
         * Force the light product palette.
         */
        LIGHT,
        /**
         * Force the dark product palette.
         */
        DARK
    }

    /**
     * Stable Review/Evidence pane selection.
     */
    public enum ProductDetailTab {
        /**
         * Changed-file summary.
         */
        CHANGES,
        /**
         * Authoritative patch rendering.
         */
        DIFF,
        /**
         * Workspace browsing surface.
         */
        FILES,
        /**
         * Verification evidence.
         */
        VERIFICATION,
        /**
         * Retained artifacts and settlement evidence.
         */
        EVIDENCE,
        /**
         * Command output projection.
         */
        OUTPUT
    }

    /**
     * Product-owned transcript presentation; never changes Agent history or replay.
     */
    public enum ProductTranscriptMode {
        /**
         * Full responses with routine exploration compressed.
         */
        NORMAL,
        /**
         * Goals, outcomes, changes, checks and attention states only.
         */
        SUMMARY,
        /**
         * Complete tool and settlement detail for diagnosis and audit.
         */
        DIAGNOSTICS
    }

    /**
     * Host-persisted presentation preferences; these are never Agent truth.
     */
    public record ProductUiPreferences(ProductTheme theme, String locale, boolean notifyWhenUnfocused, int sessionWidth,
            int reviewWidth, ProductDetailTab lastDetailTab, ProductTranscriptMode transcriptMode) {
        /**
         * Validates portable UI preferences shared by Browser and Desktop hosts.
         */
        public ProductUiPreferences {
            theme = Objects.requireNonNull(theme, "theme");
            locale = optionalText(locale, "locale", 32);
            if (!locale.isEmpty() && !locale.matches("[A-Za-z]{2,8}([_-][A-Za-z0-9]{2,8})*")) {
                throw new IllegalArgumentException("locale is not portable");
            }
            if (sessionWidth < 160 || sessionWidth > 480 || reviewWidth < 280 || reviewWidth > 960) {
                throw new IllegalArgumentException("product panel widths are outside their safe bounds");
            }
            lastDetailTab = Objects.requireNonNull(lastDetailTab, "lastDetailTab");
            transcriptMode = Objects.requireNonNull(transcriptMode, "transcriptMode");
        }
    }

    /**
     * Domain-neutral structured prompt part; never contains editor JSON.
     */
    public enum ProductPromptPartKind {
        /**
         * Plain prompt text.
         */
        TEXT,
        /**
         * One typed reference chip.
         */
        REFERENCE
    }

    /**
     * One structured plain-text Composer part.
     */
    public record ProductPromptPart(ProductPromptPartKind kind, String text, String referenceType, String referenceId,
            String referenceLabel, Map<String, String> attributes) {
        /**
         * Validates the mutually exclusive text/reference shape.
         */
        public ProductPromptPart {
            kind = Objects.requireNonNull(kind, "kind");
            text = content(text, "text", 65_536);
            referenceType = optionalText(referenceType, "referenceType", 64);
            referenceId = optionalText(referenceId, "referenceId", 256);
            referenceLabel = displayText(referenceLabel, "referenceLabel", 512, true);
            attributes = stringMap(attributes, "attributes", 24, 64, 4_096, 32_768);
            if (kind == ProductPromptPartKind.TEXT) {
                if (text.isEmpty() || !referenceType.isEmpty() || !referenceId.isEmpty() || !referenceLabel.isEmpty()
                        || !attributes.isEmpty()) {
                    throw new IllegalArgumentException("a text prompt part contains reference facts");
                }
            } else if (!text.isEmpty() || referenceType.isEmpty() || referenceId.isEmpty() || referenceLabel.isEmpty()) {
                throw new IllegalArgumentException("a reference prompt part is incomplete");
            }
        }

        @Override
        public String toString() {
            return "ProductPromptPart[kind=" + kind + ", textChars=" + text.length() + ", reference="
                    + !referenceId.isEmpty() + ", attributes=" + attributes.size() + ']';
        }
    }

    /**
     * One already-staged attachment reference retained by the Composer.
     */
    public record ProductPromptAttachment(String id, String kind, String label, String mediaType, long bytes,
            String artifactUri, String preview) {
        /**
         * Validates bounded metadata without embedding the attachment payload.
         */
        public ProductPromptAttachment {
            id = text(id, "id", 256);
            if (!id.matches("product-artifact:[a-f0-9]{32}")) {
                throw new IllegalArgumentException("attachment id must be a Java-issued Product artifact identity");
            }
            kind = productArtifactKind(kind);
            label = displayText(label, "label", 512, false);
            mediaType = AppProtocolValues.mediaType(mediaType);
            artifactUri = text(artifactUri, "artifactUri", 512);
            preview = content(preview, "preview", 2_048);
            if (bytes < 1 || bytes > MAX_PRODUCT_ARTIFACT_BYTES
                    || !artifactUri.matches("product-artifact://[a-f0-9]{32}")) {
                throw new IllegalArgumentException(
                        "attachment identity or bytes are outside the Product artifact bound");
            }
        }

        @Override
        public String toString() {
            return "ProductPromptAttachment[id=" + id + ", kind=" + kind + ", mediaType=" + mediaType + ", bytes="
                    + bytes + ", previewChars=" + preview.length() + ']';
        }
    }

    /**
     * Retention and admission scope of one user-staged Product artifact.
     */
    public enum ProductArtifactScope {
        /**
         * Pre-Session Composer material, usable by one workspace-local draft.
         */
        DRAFT,
        /**
         * Material explicitly bound to one persistent Session identity.
         */
        SESSION,
        /**
         * Material intentionally reusable across Sessions in one workspace.
         */
        WORKSPACE
    }

    /**
     * One sequential bounded chunk for a Product-owned artifact upload.
     */
    public record ProductArtifactStageParams(String uploadId, String kind, ProductArtifactScope scope, String sessionId,
            String label, String mediaType, long totalBytes, String sha256, long offset, String data) {
        /**
         * Validates exact metadata, scope binding and canonical base64 bytes.
         */
        public ProductArtifactStageParams {
            uploadId = optionalText(uploadId, "uploadId", 64);
            if (!uploadId.isEmpty() && !uploadId.matches("product-upload:[a-f0-9]{32}")) {
                throw new IllegalArgumentException("uploadId must be empty or a Java-issued Product upload identity");
            }
            kind = productArtifactKind(kind);
            scope = Objects.requireNonNull(scope, "scope");
            sessionId = optionalText(sessionId, "sessionId", 160);
            if ((scope == ProductArtifactScope.SESSION) != !sessionId.isEmpty()) {
                throw new IllegalArgumentException("SESSION Product artifacts require exactly one sessionId");
            }
            label = displayText(label, "label", 512, false);
            mediaType = AppProtocolValues.mediaType(mediaType);
            if (totalBytes < 1 || totalBytes > MAX_PRODUCT_ARTIFACT_BYTES || offset < 0 || offset >= totalBytes
                    || (uploadId.isEmpty() && offset != 0)) {
                throw new IllegalArgumentException("Product artifact total or chunk offset is invalid");
            }
            sha256 = text(sha256, "sha256", 64);
            if (!sha256.matches("[a-f0-9]{64}")) {
                throw new IllegalArgumentException("Product artifact requires a lowercase SHA-256 digest");
            }
            data = content(data, "data", 4 * MAX_PRODUCT_ARTIFACT_CHUNK_BYTES / 3 + 8);
            byte[] decoded;
            try {
                decoded = Base64.getDecoder().decode(data);
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("Product artifact chunk is not canonical base64", invalid);
            }
            if (decoded.length < 1 || decoded.length > MAX_PRODUCT_ARTIFACT_CHUNK_BYTES
                    || offset + decoded.length > totalBytes || !Base64
                .getEncoder()
                .encodeToString(decoded)
                .equals(data)) {
                throw new IllegalArgumentException("Product artifact chunk exceeds its exact byte bounds");
            }
        }

        @Override
        public String toString() {
            return "ProductArtifactStageParams[uploadId=" + !uploadId.isEmpty() + ", kind=" + kind + ", scope=" + scope
                    + ", totalBytes=" + totalBytes + ", offset=" + offset + ", encodedChars=" + data.length() + ']';
        }
    }

    /**
     * Durable receipt for one accepted Product artifact upload chunk.
     */
    public record ProductArtifactStageResult(String uploadId, long receivedBytes, boolean complete, String artifactId,
            String artifactUri, String expiresAt, String preview) {
        /**
         * Validates upload progress and the all-or-nothing committed identity.
         */
        public ProductArtifactStageResult {
            uploadId = text(uploadId, "uploadId", 64);
            if (!uploadId.matches("product-upload:[a-f0-9]{32}") || receivedBytes < 1
                    || receivedBytes > MAX_PRODUCT_ARTIFACT_BYTES) {
                throw new IllegalArgumentException("Product artifact upload receipt is invalid");
            }
            artifactId = optionalText(artifactId, "artifactId", 64);
            artifactUri = optionalText(artifactUri, "artifactUri", 128);
            expiresAt = optionalText(expiresAt, "expiresAt", 64);
            preview = content(preview, "preview", 2_048);
            if (complete) {
                if (!artifactId.matches("product-artifact:[a-f0-9]{32}")
                        || !artifactUri.matches("product-artifact://[a-f0-9]{32}")
                        || !artifactId
                    .substring("product-artifact:".length())
                    .equals(artifactUri.substring("product-artifact://".length()))) {
                    throw new IllegalArgumentException("Committed Product artifact identity is inconsistent");
                }
                Instant.parse(expiresAt);
            } else if (!artifactId.isEmpty() || !artifactUri.isEmpty() || !expiresAt.isEmpty() || !preview.isEmpty()) {
                throw new IllegalArgumentException("Incomplete Product upload exposes committed artifact facts");
            }
        }
    }

    /**
     * Bounded read intent for one Product-owned user artifact.
     */
    public record ProductArtifactReadParams(String uri, long offset, int maxBytes) {
        /**
         * Validates opaque Product identity and page bounds.
         */
        public ProductArtifactReadParams {
            uri = text(uri, "uri", 128);
            if (!uri.matches("product-artifact://[a-f0-9]{32}") || offset < 0 || maxBytes < 1
                    || maxBytes > MAX_PRODUCT_ARTIFACT_PAGE_BYTES) {
                throw new IllegalArgumentException("Product artifact read intent is invalid");
            }
        }
    }

    /**
     * Integrity-bound base64 page from one Product-owned artifact.
     */
    public record ProductArtifactPageResult(String uri, String sha256, long totalBytes, long offset, String data,
            boolean endOfArtifact, String expiresAt) {
        /**
         * Validates identity, digest, canonical base64 and range facts.
         */
        public ProductArtifactPageResult {
            uri = new ProductArtifactReadParams(uri, offset, 1).uri();
            sha256 = text(sha256, "sha256", 64);
            if (!sha256.matches("[a-f0-9]{64}") || totalBytes < 1 || totalBytes > MAX_PRODUCT_ARTIFACT_BYTES
                    || offset >= totalBytes) {
                throw new IllegalArgumentException("Product artifact page facts are invalid");
            }
            data = content(data, "data", 4 * MAX_PRODUCT_ARTIFACT_PAGE_BYTES / 3 + 8);
            byte[] decoded;
            try {
                decoded = Base64.getDecoder().decode(data);
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("Product artifact page is not canonical base64", invalid);
            }
            if (decoded.length < 1 || decoded.length > MAX_PRODUCT_ARTIFACT_PAGE_BYTES
                    || offset + decoded.length > totalBytes || endOfArtifact != (offset + decoded.length == totalBytes)
                    || !Base64.getEncoder().encodeToString(decoded).equals(data)) {
                throw new IllegalArgumentException("Product artifact page range is inconsistent");
            }
            Instant.parse(text(expiresAt, "expiresAt", 64));
        }

        @Override
        public String toString() {
            return "ProductArtifactPageResult[uri=" + uri + ", totalBytes=" + totalBytes + ", offset=" + offset
                    + ", encodedChars=" + data.length() + ", endOfArtifact=" + endOfArtifact + ']';
        }
    }

    /**
     * Idempotent deletion intent for one Product-owned artifact.
     */
    public record ProductArtifactDeleteParams(String uri) {
        /**
         * Validates opaque Product artifact identity.
         */
        public ProductArtifactDeleteParams {
            uri = new ProductArtifactReadParams(uri, 0, 1).uri();
        }
    }

    /**
     * Idempotent deletion receipt.
     */
    public record ProductArtifactDeleteResult(String uri, boolean deleted) {
        /**
         * Validates echoed identity.
         */
        public ProductArtifactDeleteResult {
            uri = new ProductArtifactDeleteParams(uri).uri();
        }
    }

    /**
     * Structured plain-text Composer draft independent of Lexical.
     */
    public record ProductPromptDraft(int version, List<ProductPromptPart> parts,
            List<ProductPromptAttachment> attachments, Map<String, String> metadata) {
        /**
         * Validates a bounded draft suitable for the one-megabyte wire frame.
         */
        public ProductPromptDraft {
            if (version != 1) {
                throw new IllegalArgumentException("draft version must be 1");
            }
            parts = List.copyOf(Objects.requireNonNull(parts, "parts"));
            attachments = List.copyOf(Objects.requireNonNull(attachments, "attachments"));
            if (parts.size() > 256 || attachments.size() > 32) {
                throw new IllegalArgumentException("draft contains too many parts or attachments");
            }
            int characters = 0;
            for (ProductPromptPart part : parts) {
                ProductPromptPart exact = Objects.requireNonNull(part, "parts item");
                characters = Math.addExact(characters,
                                exact.text().length() + exact.referenceType().length() + exact.referenceId().length()
                        + exact.referenceLabel().length()
                        + exact
                                    .attributes()
                                    .entrySet()
                                    .stream()
                                    .mapToInt(entry -> entry.getKey().length() + entry.getValue().length())
                                    .sum());
            }
            for (ProductPromptAttachment attachment : attachments) {
                ProductPromptAttachment exact = Objects.requireNonNull(attachment, "attachments item");
                characters = Math.addExact(characters,
                        exact.label().length() + exact.mediaType().length() + exact.artifactUri().length() + exact
                            .preview()
                            .length());
            }
            if (characters > 262_144) {
                throw new IllegalArgumentException("draft exceeds its retained character budget");
            }
            metadata = stringMap(metadata, "metadata", 32, 128, 1_024, 8_192);
        }

        @Override
        public String toString() {
            return "ProductPromptDraft[version=" + version + ", parts=" + parts.size() + ", attachments="
                    + attachments.size() + ", metadataEntries=" + metadata.size() + ']';
        }
    }

    /**
     * Immutable structured prompt submitted as product intent.
     *
     * <p>The shape deliberately matches the persisted Composer document while
     * retaining a distinct wire type: a draft is editable product state, but a
     * submission must be resolved and admitted by the Java Product Host.</p>
     */
    public record ProductPromptSubmission(int version, List<ProductPromptPart> parts,
            List<ProductPromptAttachment> attachments, Map<String, String> metadata) {
        /**
         * Validates the same bounded editor-independent document invariants.
         */
        public ProductPromptSubmission {
            ProductPromptDraft validated = new ProductPromptDraft(version, parts, attachments, metadata);
            version = validated.version();
            parts = validated.parts();
            attachments = validated.attachments();
            metadata = validated.metadata();
            if (parts.isEmpty() && attachments.isEmpty()) {
                throw new IllegalArgumentException("prompt submission must not be empty");
            }
        }

        @Override
        public String toString() {
            return "ProductPromptSubmission[version=" + version + ", parts=" + parts.size() + ", attachments="
                    + attachments.size() + ", metadataEntries=" + metadata.size() + ']';
        }
    }

    /**
     * Reads global preferences and one workspace/session draft slot.
     */
    public record ProductStateReadParams(String sessionId) {
        /**
         * Validates an existing Session identity or the empty new-Session slot.
         */
        public ProductStateReadParams {
            sessionId = optionalText(sessionId, "sessionId", 160);
        }
    }

    /**
     * One immutable revision returned by the Java Product Host.
     */
    public record ProductStateReadResult(long revision, String sessionId, ProductUiPreferences preferences,
            ProductPromptDraft draft) {
        /**
         * Validates a Java-authoritative persisted product-state snapshot.
         */
        public ProductStateReadResult {
            if (revision < 0 || revision > 9_007_199_254_740_991L) {
                throw new IllegalArgumentException("revision must be a non-negative safe integer");
            }
            sessionId = optionalText(sessionId, "sessionId", 160);
            preferences = Objects.requireNonNull(preferences, "preferences");
            draft = Objects.requireNonNull(draft, "draft");
        }
    }

    /**
     * Optimistic update for global preferences and one exact draft slot.
     */
    public record ProductStateUpdateParams(long expectedRevision, String sessionId, ProductUiPreferences preferences,
            ProductPromptDraft draft) {
        /**
         * Validates a compare-and-set update request.
         */
        public ProductStateUpdateParams {
            if (expectedRevision < 0 || expectedRevision > 9_007_199_254_740_991L) {
                throw new IllegalArgumentException("expectedRevision must be a non-negative safe integer");
            }
            sessionId = optionalText(sessionId, "sessionId", 160);
            preferences = Objects.requireNonNull(preferences, "preferences");
            draft = Objects.requireNonNull(draft, "draft");
        }
    }

    /**
     * Compare-and-set receipt; conflicts return the current state.
     */
    public record ProductStateUpdateResult(boolean applied, ProductStateReadResult state) {
        /**
         * Validates the current state returned for either outcome.
         */
        public ProductStateUpdateResult {
            state = Objects.requireNonNull(state, "state");
        }
    }

    /**
     * One stable user-authored success criterion or task constraint.
     */
    public enum TaskCriterionEvidenceBinding {
        /**
         * No independent evidence contract has been selected.
         */
        NONE,
        /**
         * Current complete Java-admitted project verification satisfies this criterion.
         */
        CURRENT_VERIFICATION
    }

    /**
     * One stable user-authored brief item and its explicit evidence contract.
     */
    public record TaskBriefItem(String id, String text, TaskCriterionEvidenceBinding evidenceBinding) {
        public TaskBriefItem(String id, String text) {
            this(id, text, TaskCriterionEvidenceBinding.NONE);
        }

        public TaskBriefItem {
            id = displayText(id, "id", 96, false);
            if (!id.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,95}")) {
                throw new IllegalArgumentException("task brief item id is invalid");
            }
            text = taskBriefText(text, "text", 1_024, false);
            evidenceBinding = Objects.requireNonNull(evidenceBinding, "evidenceBinding");
        }
    }

    /**
     * Closed evidence state for one exact success criterion.
     */
    public enum TaskCriterionEvidenceStatus {
        VERIFIED,
        UNKNOWN
    }

    /**
     * Java-authoritative criterion evidence bound to one retained run, or an
     * explicit reason why no such proof exists.
     */
    public record TaskCriterionEvidence(String criterionId, TaskCriterionEvidenceStatus status, String reasonCode,
            String runId, String occurredAt, String commandDigest, String workspaceDigest) {
        public TaskCriterionEvidence {
            criterionId = displayText(criterionId, "criterionId", 96, false);
            status = Objects.requireNonNull(status, "status");
            reasonCode = text(reasonCode, "reasonCode", 96);
            if (!reasonCode.matches("criterion\\.[a-z0-9-]+")) {
                throw new IllegalArgumentException("criterion evidence reasonCode is invalid");
            }
            runId = optionalText(runId, "runId", 160);
            occurredAt = optionalText(occurredAt, "occurredAt", 128);
            commandDigest = optionalSha256(commandDigest, "commandDigest");
            workspaceDigest = optionalSha256(workspaceDigest, "workspaceDigest");
            if (!occurredAt.isEmpty()) {
                try {
                    Instant.parse(occurredAt);
                } catch (DateTimeParseException invalid) {
                    throw new IllegalArgumentException("criterion evidence occurredAt must be an ISO-8601 instant",
                            invalid);
                }
            }
            if (status == TaskCriterionEvidenceStatus.VERIFIED
                    && (runId.isEmpty() || occurredAt.isEmpty() || commandDigest.isEmpty() || workspaceDigest.isEmpty()
                    || !reasonCode.equals("criterion.current-verification"))
                    || status == TaskCriterionEvidenceStatus.UNKNOWN
                    && (!commandDigest.isEmpty() || !workspaceDigest.isEmpty())) {
                throw new IllegalArgumentException("criterion evidence facts are inconsistent with its status");
            }
        }
    }

    /**
     * Exact Task Brief revision and criterion evidence returned by Java.
     */
    public record TaskCriterionEvidenceResult(String sessionId, long briefRevision, String runId,
            List<TaskCriterionEvidence> criteria) {
        public TaskCriterionEvidenceResult {
            sessionId = text(sessionId, "sessionId", 160);
            if (briefRevision < 0 || briefRevision > 9_007_199_254_740_991L) {
                throw new IllegalArgumentException("briefRevision must be a non-negative safe integer");
            }
            runId = optionalText(runId, "runId", 160);
            criteria = List.copyOf(Objects.requireNonNull(criteria, "criteria"));
            if (criteria.size() > 32 || criteria.stream().anyMatch(Objects::isNull)
                    || criteria.stream().map(TaskCriterionEvidence::criterionId).distinct().count() != criteria.size()
                    || briefRevision == 0 && (!runId.isEmpty() || !criteria.isEmpty())) {
                throw new IllegalArgumentException("criterion evidence result is inconsistent or exceeds its bound");
            }
        }
    }

    /**
     * Reads one Session-owned task contract.
     */
    public record TaskBriefReadParams(String sessionId) {
        public TaskBriefReadParams {
            sessionId = text(sessionId, "sessionId", 160);
        }
    }

    /**
     * Current Java-authoritative task contract; revision zero means not created yet.
     */
    public record TaskBriefReadResult(String sessionId, long revision, String objective,
            List<TaskBriefItem> successCriteria, List<TaskBriefItem> constraints, String updatedAt) {
        public TaskBriefReadResult {
            sessionId = text(sessionId, "sessionId", 160);
            if (revision < 0 || revision > 9_007_199_254_740_991L) {
                throw new IllegalArgumentException("revision must be a non-negative safe integer");
            }
            objective = taskBriefText(objective, "objective", 8_192, revision == 0);
            successCriteria = taskBriefItems(successCriteria, "successCriteria");
            constraints = taskBriefItems(constraints, "constraints");
            if (constraints
                .stream()
                .anyMatch(item -> item.evidenceBinding() != TaskCriterionEvidenceBinding.NONE)) {
                throw new IllegalArgumentException("task constraints cannot claim verification evidence");
            }
            updatedAt = revision == 0 ? optionalText(updatedAt, "updatedAt", 128) : instant(updatedAt, "updatedAt");
            if (revision == 0
                    && (!objective.isEmpty() || !successCriteria.isEmpty() || !constraints.isEmpty()
                    || !updatedAt.isEmpty())) {
                throw new IllegalArgumentException("an absent task brief must be empty");
            }
        }
    }

    /**
     * Optimistic update for one exact task contract.
     */
    public record TaskBriefUpdateParams(String sessionId, long expectedRevision, String objective,
            List<TaskBriefItem> successCriteria, List<TaskBriefItem> constraints) {
        public TaskBriefUpdateParams {
            sessionId = text(sessionId, "sessionId", 160);
            if (expectedRevision < 0 || expectedRevision > 9_007_199_254_740_991L) {
                throw new IllegalArgumentException("expectedRevision must be a non-negative safe integer");
            }
            objective = taskBriefText(objective, "objective", 8_192, false);
            successCriteria = taskBriefItems(successCriteria, "successCriteria");
            constraints = taskBriefItems(constraints, "constraints");
            if (constraints
                .stream()
                .anyMatch(item -> item.evidenceBinding() != TaskCriterionEvidenceBinding.NONE)) {
                throw new IllegalArgumentException("task constraints cannot claim verification evidence");
            }
        }
    }

    /**
     * Compare-and-set receipt; conflicts return the newer current task contract.
     */
    public record TaskBriefUpdateResult(boolean applied, TaskBriefReadResult brief) {
        public TaskBriefUpdateResult {
            brief = Objects.requireNonNull(brief, "brief");
        }
    }

    /**
     * Closed state of one exact Product-owned Git preview.
     */
    public enum GitDeliveryPreviewOutcome {
        /**
         * Exact reviewed content can be committed from the observed HEAD.
         */
        READY,
        /**
         * This Session run already has a reachable Product commit receipt.
         */
        ALREADY_COMMITTED,
        /**
         * Java can prove that this run is not currently safe to commit.
         */
        UNAVAILABLE
    }

    /**
     * Git-level shape of one exact reviewed path.
     */
    public enum GitDeliveryFileStatus {
        ADDED,
        MODIFIED,
        DELETED
    }

    /**
     * One task-evidence path that would enter the candidate commit tree.
     */
    public record GitDeliveryFile(String path, GitDeliveryFileStatus status, int additions, int deletions) {
        public GitDeliveryFile {
            path = relativePath(displayText(path, "path", 4_096, false));
            status = Objects.requireNonNull(status, "status");
            if (additions < -1 || deletions < -1 || additions > 10_000_000 || deletions > 10_000_000
                    || additions == -1 != (deletions == -1)) {
                throw new IllegalArgumentException("Git delivery line counts must both be known or unavailable");
            }
        }
    }

    /**
     * Reachable immutable Git commit evidence issued by the Java Product Host.
     */
    public record GitCommitReceipt(String operationId, String sessionId, String runId, String commitOid,
            String parentOid, String treeOid, String branch, String message, String committedAt) {
        public GitCommitReceipt {
            operationId = gitOperationId(operationId);
            sessionId = text(sessionId, "sessionId", 160);
            runId = text(runId, "runId", 160);
            commitOid = gitOid(commitOid, "commitOid");
            parentOid = gitOid(parentOid, "parentOid");
            treeOid = gitOid(treeOid, "treeOid");
            branch = displayText(branch, "branch", 512, false);
            message = taskBriefText(message, "message", 8_192, false);
            committedAt = instant(committedAt, "committedAt");
        }
    }

    /**
     * Selects one exact retained, verified task result for Git handoff.
     */
    public record GitDeliveryPreviewParams(String sessionId, String runId) {
        public GitDeliveryPreviewParams {
            sessionId = text(sessionId, "sessionId", 160);
            runId = text(runId, "runId", 160);
        }
    }

    /**
     * Selects one exact retained task change set for user-owned restoration.
     */
    public record WorkspaceRevertPreviewParams(String sessionId, String runId) {
        public WorkspaceRevertPreviewParams {
            sessionId = text(sessionId, "sessionId", 160);
            runId = text(runId, "runId", 160);
        }
    }

    public enum WorkspaceRevertPreviewOutcome {
        READY,
        RECOVERY_REQUIRED,
        ALREADY_REVERTED,
        UNAVAILABLE
    }

    public enum WorkspaceRevertFileStatus {
        ADDED,
        MODIFIED,
        DELETED
    }

    /**
     * One exact path restored to its pre-task state.
     */
    public record WorkspaceRevertFile(String path, WorkspaceRevertFileStatus status) {
        public WorkspaceRevertFile {
            path = relativePath(path);
            status = Objects.requireNonNull(status, "status");
        }
    }

    /**
     * Durable acknowledgement of a settled user-owned restoration.
     */
    public record WorkspaceRevertReceipt(String operationId, String sessionId, String runId, int fileCount,
            String revertedAt) {
        public WorkspaceRevertReceipt {
            operationId = gitOperationId(operationId);
            sessionId = text(sessionId, "sessionId", 160);
            runId = text(runId, "runId", 160);
            if (fileCount < 1 || fileCount > 16) {
                throw new IllegalArgumentException("fileCount must be in [1, 16]");
            }
            revertedAt = instant(revertedAt, "revertedAt");
        }
    }

    /**
     * Compare-and-set restoration preview or a stable refusal.
     */
    public record WorkspaceRevertPreviewResult(WorkspaceRevertPreviewOutcome outcome, String sessionId, String runId,
            String previewDigest, List<WorkspaceRevertParams> operation, List<WorkspaceRevertFile> files,
            List<WorkspaceRevertReceipt> receipt, String reasonCode, String explanation) {
        public WorkspaceRevertPreviewResult {
            outcome = Objects.requireNonNull(outcome, "outcome");
            sessionId = text(sessionId, "sessionId", 160);
            runId = text(runId, "runId", 160);
            previewDigest = optionalSha256(previewDigest, "previewDigest");
            operation = List.copyOf(Objects.requireNonNull(operation, "operation"));
            if (operation.size() > 1) throw new IllegalArgumentException("At most one original restoration operation");
            for (WorkspaceRevertParams original : operation) {
                if (!original.sessionId().equals(sessionId) || !original.runId().equals(runId)
                        || !original.previewDigest().equals(previewDigest))
                    throw new IllegalArgumentException("Original restoration operation differs from its preview");
            }
            files = List.copyOf(Objects.requireNonNull(files, "files"));
            if (files.size() > 16 || files.stream().anyMatch(Objects::isNull)
                    || files.stream().map(WorkspaceRevertFile::path).distinct().count() != files.size()) {
                throw new IllegalArgumentException("Workspace revert files are invalid");
            }
            receipt = List.copyOf(Objects.requireNonNull(receipt, "receipt"));
            if (receipt.size() > 1 || receipt.stream().anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException("Workspace revert preview may contain at most one receipt");
            }
            for (WorkspaceRevertReceipt original : receipt)
                if (!original.sessionId().equals(sessionId) || !original.runId().equals(runId))
                    throw new IllegalArgumentException("Restoration receipt differs from its preview");
            boolean recovering = outcome == WorkspaceRevertPreviewOutcome.RECOVERY_REQUIRED;
            boolean unavailable = outcome == WorkspaceRevertPreviewOutcome.UNAVAILABLE;
            reasonCode = displayText(reasonCode, "reasonCode", 128, !unavailable && !recovering);
            explanation = displayText(explanation, "explanation", 1_024, !unavailable && !recovering);
            boolean ready = outcome == WorkspaceRevertPreviewOutcome.READY;
            boolean reverted = outcome == WorkspaceRevertPreviewOutcome.ALREADY_REVERTED;
            if (ready != (!previewDigest.isEmpty() && !files.isEmpty())
                    || ready && (!receipt.isEmpty() || !reasonCode.isEmpty() || !explanation.isEmpty())
                    || reverted != (receipt.size() == 1)
                    || reverted && (!previewDigest.isEmpty() || !files.isEmpty() || !operation.isEmpty()
                    || !reasonCode.isEmpty() || !explanation.isEmpty())
                    || recovering && (operation.size() != 1 || previewDigest.isEmpty() || !files.isEmpty()
                    || !receipt.isEmpty() || reasonCode.isEmpty() || explanation.isEmpty())
                    || unavailable && (!previewDigest.isEmpty() || !operation.isEmpty() || !files.isEmpty()
                    || !receipt.isEmpty() || reasonCode.isEmpty() || explanation.isEmpty())) {
                throw new IllegalArgumentException("Workspace revert preview outcome fields are inconsistent");
            }
        }
    }

    /**
     * Exact user confirmation bound to one Java-issued restoration preview.
     */
    public record WorkspaceRevertParams(String operationId, String sessionId, String runId, String previewDigest) {
        public WorkspaceRevertParams {
            operationId = gitOperationId(operationId);
            sessionId = text(sessionId, "sessionId", 160);
            runId = text(runId, "runId", 160);
            previewDigest = sha256(previewDigest, "previewDigest");
        }
    }

    public enum WorkspaceRevertOutcome {
        REVERTED,
        ALREADY_REVERTED,
        STALE,
        NOT_REVERTED,
        UNKNOWN
    }

    /**
     * Authoritative result; UNKNOWN must be reconciled, never retried.
     */
    public record WorkspaceRevertResult(WorkspaceRevertOutcome outcome, String operationId, String sessionId,
            String runId, List<WorkspaceRevertReceipt> receipt, String reasonCode, String explanation) {
        public WorkspaceRevertResult {
            outcome = Objects.requireNonNull(outcome, "outcome");
            operationId = gitOperationId(operationId);
            sessionId = text(sessionId, "sessionId", 160);
            runId = text(runId, "runId", 160);
            receipt = List.copyOf(Objects.requireNonNull(receipt, "receipt"));
            if (receipt.size() > 1 || receipt.stream().anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException("Workspace revert result may contain at most one receipt");
            }
            for (WorkspaceRevertReceipt original : receipt)
                if (!original.operationId().equals(operationId) || !original.sessionId().equals(sessionId)
                        || !original.runId().equals(runId))
                    throw new IllegalArgumentException("Restoration receipt differs from its original operation");
            reasonCode = displayText(reasonCode, "reasonCode", 128, !receipt.isEmpty());
            explanation = displayText(explanation, "explanation", 1_024, !receipt.isEmpty());
            boolean settled =
                    outcome == WorkspaceRevertOutcome.REVERTED || outcome == WorkspaceRevertOutcome.ALREADY_REVERTED;
            if (settled != (receipt.size() == 1) || settled && (!reasonCode.isEmpty() || !explanation.isEmpty())
                    || !settled && (reasonCode.isEmpty() || explanation.isEmpty())) {
                throw new IllegalArgumentException("Workspace revert result fields are inconsistent");
            }
        }
    }

    /** Routing is explicit; a missing Managed classification cannot imply successful local delivery. */
    public enum GitDeliveryTargetKind { LOCAL, MANAGED }

    /** Objects imported, target Git facts and final delivery verification are distinct observations. */
    public enum GitTargetHandoffStatus { NOT_REQUIRED, NOT_STARTED, OBJECTS_IMPORTED, UNKNOWN, CONFIRMED }

    /** Current target facts under the original delivery operation, independently of its source commit receipt. */
    public record GitTargetHandoff(GitDeliveryTargetKind kind, GitTargetHandoffStatus status, String targetBranch,
            String observedHeadOid, String observedTreeOid, String reasonCode, String explanation) {
        public GitTargetHandoff {
            kind = Objects.requireNonNull(kind, "kind"); status = Objects.requireNonNull(status, "status");
            targetBranch = displayText(targetBranch, "targetBranch", 512, true);
            observedHeadOid = optionalGitOid(observedHeadOid, "observedHeadOid");
            observedTreeOid = optionalGitOid(observedTreeOid, "observedTreeOid");
            reasonCode = displayText(reasonCode, "reasonCode", 128, true);
            explanation = displayText(explanation, "explanation", 1_024, true);
            if ((kind == GitDeliveryTargetKind.LOCAL) != (status == GitTargetHandoffStatus.NOT_REQUIRED)
                    || status == GitTargetHandoffStatus.NOT_REQUIRED && (!targetBranch.isEmpty() || !observedHeadOid.isEmpty()
                        || !observedTreeOid.isEmpty() || !reasonCode.isEmpty() || !explanation.isEmpty())
                    || status == GitTargetHandoffStatus.CONFIRMED && (targetBranch.isEmpty() || observedHeadOid.isEmpty()
                        || observedTreeOid.isEmpty() || !reasonCode.isEmpty() || !explanation.isEmpty())
                    || status == GitTargetHandoffStatus.UNKNOWN && (reasonCode.isEmpty() || explanation.isEmpty())
                    || reasonCode.isEmpty() != explanation.isEmpty()) throw new IllegalArgumentException("Invalid target handoff facts");
        }
        public static GitTargetHandoff local() { return new GitTargetHandoff(GitDeliveryTargetKind.LOCAL,
                GitTargetHandoffStatus.NOT_REQUIRED, "", "", "", "", ""); }
        public static GitTargetHandoff managedNotStarted(String branch) { return new GitTargetHandoff(GitDeliveryTargetKind.MANAGED,
                GitTargetHandoffStatus.NOT_STARTED, branch, "", "", "", ""); }
    }

    /** Status of the original verification attempt on the actual destination workspace. */
    public enum GitTargetVerificationStatus { NOT_REQUIRED, NOT_STARTED, RUNNING, PASSED, FAILED, UNKNOWN, UNAVAILABLE }

    /** References are exact lowercase SHA-256 values. Display command text is never an executable specification. */
    public record GitTargetVerification(GitTargetVerificationStatus status, String attemptId, String verifierSpecRef,
            String originalCommandDigest, String targetTreeOid, String expectedWorkspaceDigest,
            String observedWorkspaceDigest, String evidenceRef, String reasonCode, String explanation) {
        public GitTargetVerification {
            status = Objects.requireNonNull(status, "status");
            attemptId = optionalText(attemptId, "attemptId", 160);
            verifierSpecRef = optionalSha256(verifierSpecRef, "verifierSpecRef");
            originalCommandDigest = optionalSha256(originalCommandDigest, "originalCommandDigest");
            targetTreeOid = optionalGitOid(targetTreeOid, "targetTreeOid");
            expectedWorkspaceDigest = optionalSha256(expectedWorkspaceDigest, "expectedWorkspaceDigest");
            observedWorkspaceDigest = optionalSha256(observedWorkspaceDigest, "observedWorkspaceDigest");
            evidenceRef = optionalSha256(evidenceRef, "evidenceRef");
            reasonCode = displayText(reasonCode, "reasonCode", 128, true);
            explanation = displayText(explanation, "explanation", 1_024, true);
            boolean attempted = status != GitTargetVerificationStatus.NOT_REQUIRED && status != GitTargetVerificationStatus.NOT_STARTED
                    && status != GitTargetVerificationStatus.UNAVAILABLE;
            if (attempted && (attemptId.isEmpty() || verifierSpecRef.isEmpty() || originalCommandDigest.isEmpty()
                        || targetTreeOid.isEmpty() || expectedWorkspaceDigest.isEmpty())
                    || !attempted && (!attemptId.isEmpty() || !evidenceRef.isEmpty() || !observedWorkspaceDigest.isEmpty())
                    || status == GitTargetVerificationStatus.NOT_REQUIRED && (!verifierSpecRef.isEmpty()
                        || !originalCommandDigest.isEmpty() || !targetTreeOid.isEmpty() || !expectedWorkspaceDigest.isEmpty()
                        || !reasonCode.isEmpty() || !explanation.isEmpty())
                    || status == GitTargetVerificationStatus.PASSED && (evidenceRef.isEmpty()
                        || !expectedWorkspaceDigest.equals(observedWorkspaceDigest) || !reasonCode.isEmpty() || !explanation.isEmpty())
                    || status == GitTargetVerificationStatus.FAILED && (evidenceRef.isEmpty() || reasonCode.isEmpty() || explanation.isEmpty())
                    || status == GitTargetVerificationStatus.UNKNOWN && (reasonCode.isEmpty() || explanation.isEmpty())
                    || status == GitTargetVerificationStatus.RUNNING && (!reasonCode.isEmpty() || !explanation.isEmpty())
                    || status == GitTargetVerificationStatus.UNAVAILABLE && (!verifierSpecRef.isEmpty()
                        || !originalCommandDigest.isEmpty() || !targetTreeOid.isEmpty() || !expectedWorkspaceDigest.isEmpty()
                        || reasonCode.isEmpty() || explanation.isEmpty())
                    || reasonCode.isEmpty() != explanation.isEmpty()) throw new IllegalArgumentException("Invalid target verification facts");
        }
        public static GitTargetVerification local() { return new GitTargetVerification(GitTargetVerificationStatus.NOT_REQUIRED,
                "", "", "", "", "", "", "", "", ""); }
        public static GitTargetVerification notStarted() { return new GitTargetVerification(GitTargetVerificationStatus.NOT_STARTED,
                "", "", "", "", "", "", "", "", ""); }
        /** Observation is unavailable; this makes no assertion about whether an attempt started. */
        public static GitTargetVerification unavailable(String reason, String explanation) {
            return new GitTargetVerification(GitTargetVerificationStatus.UNAVAILABLE,
                    "", "", "", "", "", "", "", reason, explanation);
        }
    }

    /**
     * Exact candidate commit, prior receipt, or stable reason that Git handoff
     * is unavailable. READY is a compare-and-set token, not a Browser promise.
     */
    public record GitDeliveryPreviewResult(GitDeliveryPreviewOutcome outcome, String sessionId, String runId,
            String branch, String headOid, String treeOid, String previewDigest, String suggestedMessage,
            String verificationKind, List<GitDeliveryFile> files, List<GitCommitReceipt> receipt, String reasonCode,
            String explanation, GitTargetHandoff targetHandoff, GitTargetVerification targetVerification, boolean deliveryComplete) {
        public GitDeliveryPreviewResult {
            outcome = Objects.requireNonNull(outcome, "outcome");
            sessionId = text(sessionId, "sessionId", 160);
            runId = text(runId, "runId", 160);
            branch = displayText(branch, "branch", 512, true);
            headOid = optionalGitOid(headOid, "headOid");
            treeOid = optionalGitOid(treeOid, "treeOid");
            previewDigest = optionalSha256(previewDigest, "previewDigest");
            suggestedMessage = taskBriefText(suggestedMessage, "suggestedMessage", 8_192,
                    outcome != GitDeliveryPreviewOutcome.READY);
            verificationKind = displayText(verificationKind, "verificationKind", 128, true);
            files = gitDeliveryFiles(files);
            receipt = List.copyOf(Objects.requireNonNull(receipt, "receipt"));
            if (receipt.size() > 1 || receipt.stream().anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException("Git delivery preview may contain at most one receipt");
            }
            reasonCode = displayText(reasonCode, "reasonCode", 128, outcome != GitDeliveryPreviewOutcome.UNAVAILABLE);
            explanation = displayText(explanation, "explanation", 1_024,
                    outcome != GitDeliveryPreviewOutcome.UNAVAILABLE);
            boolean ready = outcome == GitDeliveryPreviewOutcome.READY;
            boolean committed = outcome == GitDeliveryPreviewOutcome.ALREADY_COMMITTED;
            if (ready != (!branch.isEmpty() && !headOid.isEmpty() && !treeOid.isEmpty() && !previewDigest.isEmpty()
                    && !suggestedMessage.isEmpty() && !verificationKind.isEmpty() && !files.isEmpty())
                    || ready && (!receipt.isEmpty() || !reasonCode.isEmpty() || !explanation.isEmpty())
                    || committed != (receipt.size() == 1)
                    || committed
                    && (!branch.isEmpty() || !headOid.isEmpty() || !treeOid.isEmpty() || !previewDigest.isEmpty()
                    || !suggestedMessage.isEmpty() || !verificationKind.isEmpty() || !files.isEmpty()
                    || !reasonCode.isEmpty() || !explanation.isEmpty())
                    || outcome == GitDeliveryPreviewOutcome.UNAVAILABLE
                    && (!branch.isEmpty() || !headOid.isEmpty() || !treeOid.isEmpty() || !previewDigest.isEmpty()
                    || !suggestedMessage.isEmpty() || !verificationKind.isEmpty() || !files.isEmpty()
                    || !receipt.isEmpty() || reasonCode.isEmpty() || explanation.isEmpty())) {
                throw new IllegalArgumentException("Git delivery preview outcome fields are inconsistent");
            }
            GitDeliveryContract.validate(receipt, targetHandoff, targetVerification, deliveryComplete);
        }
    }

    /**
     * Closed result of an explicit Git commit or reconciliation attempt.
     */
    public enum GitDeliveryCommitOutcome {
        COMMITTED,
        ALREADY_COMMITTED,
        STALE,
        NOT_COMMITTED,
        UNKNOWN
    }

    /**
     * Exact commit intent bound to one Java preview or retained operation receipt.
     * An empty previewDigest permits only the exact retained operation; it cannot
     * authorize a new commit or substitute another operation from the same Run.
     */
    public record GitDeliveryCommitParams(String operationId, String sessionId, String runId, String expectedHeadOid,
            String expectedTreeOid, String previewDigest, String message) {
        public GitDeliveryCommitParams {
            operationId = gitOperationId(operationId);
            sessionId = text(sessionId, "sessionId", 160);
            runId = text(runId, "runId", 160);
            expectedHeadOid = gitOid(expectedHeadOid, "expectedHeadOid");
            expectedTreeOid = gitOid(expectedTreeOid, "expectedTreeOid");
            previewDigest = optionalSha256(previewDigest, "previewDigest");
            message = taskBriefText(message, "message", 8_192, false);
        }
    }

    /**
     * Authoritative known result or explicit UNKNOWN boundary for a Git mutation.
     * The receipt proves the original commit; an empty currentHeadOid means the current HEAD could not be observed.
     */
    public record GitDeliveryCommitResult(GitDeliveryCommitOutcome outcome, String operationId, String sessionId,
            String runId, String currentHeadOid, List<GitCommitReceipt> receipt, String reasonCode,
            String explanation, GitTargetHandoff targetHandoff, GitTargetVerification targetVerification, boolean deliveryComplete) {
        public GitDeliveryCommitResult {
            outcome = Objects.requireNonNull(outcome, "outcome");
            operationId = gitOperationId(operationId);
            sessionId = text(sessionId, "sessionId", 160);
            runId = text(runId, "runId", 160);
            currentHeadOid = optionalGitOid(currentHeadOid, "currentHeadOid");
            receipt = List.copyOf(Objects.requireNonNull(receipt, "receipt"));
            if (receipt.size() > 1 || receipt.stream().anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException("Git delivery result may contain at most one receipt");
            }
            reasonCode = displayText(reasonCode, "reasonCode", 128, receipt.size() == 1);
            explanation = displayText(explanation, "explanation", 1_024, receipt.size() == 1);
            boolean committed =
                    outcome == GitDeliveryCommitOutcome.COMMITTED
                    || outcome == GitDeliveryCommitOutcome.ALREADY_COMMITTED;
            if (committed != (receipt.size() == 1) || committed && (!reasonCode.isEmpty() || !explanation.isEmpty())
                    || !committed && (reasonCode.isEmpty() || explanation.isEmpty())) {
                throw new IllegalArgumentException("Git delivery commit outcome fields are inconsistent");
            }
            GitDeliveryContract.validate(receipt, targetHandoff, targetVerification, deliveryComplete);
        }
    }

    /**
     * Closed state of one exact remote-branch delivery preview.
     */
    public enum GitPushPreviewOutcome {
        READY,
        ALREADY_PUSHED,
        UNAVAILABLE
    }

    /**
     * Remote Git observation proving that one exact Product commit is the
     * current tip of the selected remote branch.
     */
    public record GitPushReceipt(String sessionId, String runId, String remote, String remoteLocation, String branch,
            String remoteRef, String commitOid, String previousRemoteOid, String observedAt) {
        public GitPushReceipt {
            sessionId = text(sessionId, "sessionId", 160);
            runId = text(runId, "runId", 160);
            remote = displayText(remote, "remote", 256, false);
            remoteLocation = displayText(remoteLocation, "remoteLocation", 2_048, false);
            branch = displayText(branch, "branch", 512, false);
            remoteRef = gitBranchRef(remoteRef);
            commitOid = gitOid(commitOid, "commitOid");
            previousRemoteOid = optionalGitOid(previousRemoteOid, "previousRemoteOid");
            observedAt = instant(observedAt, "observedAt");
        }
    }

    /**
     * Selects one committed task result for remote delivery discovery.
     */
    public record GitPushPreviewParams(String sessionId, String runId) {
        public GitPushPreviewParams {
            sessionId = text(sessionId, "sessionId", 160);
            runId = text(runId, "runId", 160);
        }
    }

    /**
     * Exact non-force Push preview, prior remote receipt, or stable refusal.
     */
    public record GitPushPreviewResult(GitPushPreviewOutcome outcome, String sessionId, String runId, String remote,
            String remoteLocation, String branch, String remoteRef, String localOid, String remoteOid,
            String previewDigest, List<GitPushReceipt> receipt, String reasonCode, String explanation) {
        public GitPushPreviewResult {
            outcome = Objects.requireNonNull(outcome, "outcome");
            sessionId = text(sessionId, "sessionId", 160);
            runId = text(runId, "runId", 160);
            remote = displayText(remote, "remote", 256, true);
            remoteLocation = displayText(remoteLocation, "remoteLocation", 2_048, true);
            branch = displayText(branch, "branch", 512, true);
            remoteRef = remoteRef.isEmpty() ? "" : gitBranchRef(remoteRef);
            localOid = optionalGitOid(localOid, "localOid");
            remoteOid = optionalGitOid(remoteOid, "remoteOid");
            previewDigest = optionalSha256(previewDigest, "previewDigest");
            receipt = List.copyOf(Objects.requireNonNull(receipt, "receipt"));
            if (receipt.size() > 1 || receipt.stream().anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException("Git push preview may contain at most one receipt");
            }
            reasonCode = displayText(reasonCode, "reasonCode", 128, outcome != GitPushPreviewOutcome.UNAVAILABLE);
            explanation = displayText(explanation, "explanation", 1_024, outcome != GitPushPreviewOutcome.UNAVAILABLE);
            boolean ready = outcome == GitPushPreviewOutcome.READY;
            boolean pushed = outcome == GitPushPreviewOutcome.ALREADY_PUSHED;
            boolean identity = !remote.isEmpty() && !remoteLocation.isEmpty() && !branch.isEmpty()
                    && !remoteRef.isEmpty() && !localOid.isEmpty();
            if (ready != (identity && !previewDigest.isEmpty())
                    || ready && (!receipt.isEmpty() || !reasonCode.isEmpty() || !explanation.isEmpty())
                    || pushed != (receipt.size() == 1)
                    || pushed && (!previewDigest.isEmpty() || !reasonCode.isEmpty() || !explanation.isEmpty())
                    || pushed && !identity
                    || outcome == GitPushPreviewOutcome.UNAVAILABLE
                    && (identity || !remoteOid.isEmpty() || !previewDigest.isEmpty() || !receipt.isEmpty()
                    || reasonCode.isEmpty() || explanation.isEmpty())) {
                throw new IllegalArgumentException("Git push preview outcome fields are inconsistent");
            }
        }
    }

    /**
     * Exact user confirmation bound to one Java-issued Push preview.
     */
    public record GitPushParams(String operationId, String sessionId, String runId, String remote, String remoteLocation,
            String branch, String remoteRef, String expectedLocalOid, String expectedRemoteOid, String previewDigest) {
        public GitPushParams {
            operationId = gitOperationId(operationId);
            sessionId = text(sessionId, "sessionId", 160);
            runId = text(runId, "runId", 160);
            remote = displayText(remote, "remote", 256, false);
            remoteLocation = displayText(remoteLocation, "remoteLocation", 2_048, false);
            branch = displayText(branch, "branch", 512, false);
            remoteRef = gitBranchRef(remoteRef);
            expectedLocalOid = gitOid(expectedLocalOid, "expectedLocalOid");
            expectedRemoteOid = optionalGitOid(expectedRemoteOid, "expectedRemoteOid");
            previewDigest = sha256(previewDigest, "previewDigest");
        }
    }

    public enum GitPushOutcome {
        PUSHED,
        ALREADY_PUSHED,
        STALE,
        NOT_PUSHED,
        UNKNOWN
    }

    /**
     * Authoritative remote settlement; UNKNOWN is reconciled, never retried.
     */
    public record GitPushResult(GitPushOutcome outcome, String operationId, String sessionId, String runId,
            String currentRemoteOid, List<GitPushReceipt> receipt, String reasonCode, String explanation) {
        public GitPushResult {
            outcome = Objects.requireNonNull(outcome, "outcome");
            operationId = gitOperationId(operationId);
            sessionId = text(sessionId, "sessionId", 160);
            runId = text(runId, "runId", 160);
            currentRemoteOid = optionalGitOid(currentRemoteOid, "currentRemoteOid");
            receipt = List.copyOf(Objects.requireNonNull(receipt, "receipt"));
            if (receipt.size() > 1 || receipt.stream().anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException("Git push result may contain at most one receipt");
            }
            reasonCode = displayText(reasonCode, "reasonCode", 128, !receipt.isEmpty());
            explanation = displayText(explanation, "explanation", 1_024, !receipt.isEmpty());
            boolean pushed = outcome == GitPushOutcome.PUSHED || outcome == GitPushOutcome.ALREADY_PUSHED;
            if (pushed != (receipt.size() == 1) || pushed && currentRemoteOid.isEmpty()
                    || pushed && (!reasonCode.isEmpty() || !explanation.isEmpty())
                    || !pushed && (reasonCode.isEmpty() || explanation.isEmpty())) {
                throw new IllegalArgumentException("Git push result fields are inconsistent");
            }
        }
    }

    /**
     * Closed state of one exact hosted pull-request preview.
     */
    public enum GitPullRequestPreviewOutcome {
        READY,
        ALREADY_EXISTS,
        UNAVAILABLE
    }

    /**
     * Host-observed pull request for the exact pushed task commit.
     */
    public record GitPullRequestReceipt(long number, String url, String host, String repository, String baseBranch,
            String headBranch, String commitOid, String title, boolean draft, String state, String observedAt) {
        public GitPullRequestReceipt {
            number = positiveSafeInteger(number, "number");
            url = secureExternalUrl(url, "url");
            host = displayText(host, "host", 253, false);
            repository = displayText(repository, "repository", 512, false);
            baseBranch = displayText(baseBranch, "baseBranch", 512, false);
            headBranch = displayText(headBranch, "headBranch", 512, false);
            commitOid = gitOid(commitOid, "commitOid");
            title = displayText(title, "title", 256, false);
            state = displayText(state, "state", 16, false);
            if (!state.equals("OPEN") && !state.equals("CLOSED") && !state.equals("MERGED")) {
                throw new IllegalArgumentException("state must be OPEN, CLOSED or MERGED");
            }
            observedAt = instant(observedAt, "observedAt");
        }
    }

    /**
     * Selects one exact pushed task for hosted pull-request discovery.
     */
    public record GitPullRequestPreviewParams(String sessionId, String runId) {
        public GitPullRequestPreviewParams {
            sessionId = text(sessionId, "sessionId", 160);
            runId = text(runId, "runId", 160);
        }
    }

    /**
     * Exact hosted pull-request target, existing receipt, or stable refusal.
     */
    public record GitPullRequestPreviewResult(GitPullRequestPreviewOutcome outcome, String sessionId, String runId,
            String host, String repository, String baseBranch, String headBranch, String commitOid,
            long previousRequestNumber, String suggestedTitle, String suggestedBody, String previewDigest,
            List<GitPullRequestReceipt> receipt, String reasonCode, String explanation) {
        public GitPullRequestPreviewResult {
            outcome = Objects.requireNonNull(outcome, "outcome");
            sessionId = text(sessionId, "sessionId", 160);
            runId = text(runId, "runId", 160);
            host = displayText(host, "host", 253, true);
            repository = displayText(repository, "repository", 512, true);
            baseBranch = displayText(baseBranch, "baseBranch", 512, true);
            headBranch = displayText(headBranch, "headBranch", 512, true);
            commitOid = optionalGitOid(commitOid, "commitOid");
            if (previousRequestNumber < 0 || previousRequestNumber > 9_007_199_254_740_991L) {
                throw new IllegalArgumentException("previousRequestNumber must be a non-negative safe integer");
            }
            suggestedTitle = displayText(suggestedTitle, "suggestedTitle", 256, true);
            suggestedBody = taskBriefText(suggestedBody, "suggestedBody", 32_768, true);
            previewDigest = optionalSha256(previewDigest, "previewDigest");
            receipt = List.copyOf(Objects.requireNonNull(receipt, "receipt"));
            if (receipt.size() > 1 || receipt.stream().anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException("Pull-request preview may contain at most one receipt");
            }
            reasonCode = displayText(reasonCode, "reasonCode", 128, outcome != GitPullRequestPreviewOutcome.UNAVAILABLE);
            explanation = displayText(explanation, "explanation", 1_024,
                    outcome != GitPullRequestPreviewOutcome.UNAVAILABLE);
            boolean identity = !host.isEmpty() && !repository.isEmpty() && !baseBranch.isEmpty()
                    && !headBranch.isEmpty() && !commitOid.isEmpty();
            boolean ready = outcome == GitPullRequestPreviewOutcome.READY;
            boolean existing = outcome == GitPullRequestPreviewOutcome.ALREADY_EXISTS;
            if (ready != (identity && !suggestedTitle.isEmpty() && !suggestedBody.isEmpty() && !previewDigest.isEmpty())
                    || ready && (!receipt.isEmpty() || !reasonCode.isEmpty() || !explanation.isEmpty())
                    || existing != (receipt.size() == 1)
                    || existing
                    && (!identity || !previewDigest.isEmpty() || !reasonCode.isEmpty() || !explanation.isEmpty())
                    || outcome == GitPullRequestPreviewOutcome.UNAVAILABLE
                    && (identity || previousRequestNumber != 0 || !suggestedTitle.isEmpty() || !suggestedBody.isEmpty()
                    || !previewDigest.isEmpty() || !receipt.isEmpty() || reasonCode.isEmpty() || explanation.isEmpty())) {
                throw new IllegalArgumentException("Pull-request preview outcome fields are inconsistent");
            }
        }
    }

    /**
     * Exact user confirmation bound to one Java-issued pull-request preview.
     */
    public record GitPullRequestParams(String operationId, String sessionId, String runId, String host,
            String repository, String baseBranch, String headBranch, String expectedCommitOid,
            long expectedPreviousRequestNumber, String title, String body, boolean draft, String previewDigest) {
        public GitPullRequestParams {
            operationId = gitOperationId(operationId);
            sessionId = text(sessionId, "sessionId", 160);
            runId = text(runId, "runId", 160);
            host = displayText(host, "host", 253, false);
            repository = displayText(repository, "repository", 512, false);
            baseBranch = displayText(baseBranch, "baseBranch", 512, false);
            headBranch = displayText(headBranch, "headBranch", 512, false);
            expectedCommitOid = gitOid(expectedCommitOid, "expectedCommitOid");
            if (expectedPreviousRequestNumber < 0 || expectedPreviousRequestNumber > 9_007_199_254_740_991L) {
                throw new IllegalArgumentException("expectedPreviousRequestNumber must be a non-negative safe integer");
            }
            title = displayText(title, "title", 256, false);
            body = taskBriefText(body, "body", 32_768, false);
            previewDigest = sha256(previewDigest, "previewDigest");
        }
    }

    public enum GitPullRequestOutcome {
        CREATED,
        ALREADY_CREATED,
        STALE,
        NOT_CREATED,
        UNKNOWN
    }

    /**
     * Authoritative hosted settlement; UNKNOWN is reconciled, never retried.
     */
    public record GitPullRequestResult(GitPullRequestOutcome outcome, String operationId, String sessionId, String runId,
            List<GitPullRequestReceipt> receipt, String reasonCode, String explanation) {
        public GitPullRequestResult {
            outcome = Objects.requireNonNull(outcome, "outcome");
            operationId = gitOperationId(operationId);
            sessionId = text(sessionId, "sessionId", 160);
            runId = text(runId, "runId", 160);
            receipt = List.copyOf(Objects.requireNonNull(receipt, "receipt"));
            if (receipt.size() > 1 || receipt.stream().anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException("Pull-request result may contain at most one receipt");
            }
            reasonCode = displayText(reasonCode, "reasonCode", 128, !receipt.isEmpty());
            explanation = displayText(explanation, "explanation", 1_024, !receipt.isEmpty());
            boolean created =
                    outcome == GitPullRequestOutcome.CREATED || outcome == GitPullRequestOutcome.ALREADY_CREATED;
            if (created != (receipt.size() == 1) || created && (!reasonCode.isEmpty() || !explanation.isEmpty())
                    || !created && (reasonCode.isEmpty() || explanation.isEmpty())) {
                throw new IllegalArgumentException("Pull-request result fields are inconsistent");
            }
        }
    }

    /**
     * Origin and precedence class of one discovered Agent Skill.
     */
    public enum SkillScope {
        /**
         * Skill discovered below the canonical project.
         */
        PROJECT,
        /**
         * Skill discovered from the local user's interoperable catalog.
         */
        USER
    }

    /**
     * Completeness of one bounded Java Agent Skill catalog observation.
     */
    public enum SkillCatalogCoverage {
        /**
         * Every configured bounded discovery root was observed completely.
         */
        COMPLETE,
        /**
         * Invalid packages or filesystem limits made the observation partial.
         */
        PARTIAL
    }

    /**
     * Bounded search intent over Java-discovered Agent Skill metadata.
     */
    public record SkillCatalogSearchParams(String query, int limit) {
        /**
         * Validates the display query and result budget.
         */
        public SkillCatalogSearchParams {
            query = displayText(query, "query", 256, true);
            if (limit < 1 || limit > MAX_SKILL_RESULTS) {
                throw new IllegalArgumentException("limit must be in [1, 100]");
            }
        }
    }

    /**
     * One display-safe Skill candidate bound to an exact package digest.
     */
    public record SkillCandidate(String id, String skillId, String label, String description, String version,
            String packageDigest, SkillScope scope, int resourceCount) {
        /**
         * Validates Java-issued identity and bounded open-format metadata.
         */
        public SkillCandidate {
            id = text(id, "id", 96);
            if (!id.matches("skill-ref:[a-f0-9]{64}")) {
                throw new IllegalArgumentException("id must be a Java-derived Skill binding");
            }
            skillId = text(skillId, "skillId", 64);
            if (!skillId.matches("[a-z0-9]+(?:-[a-z0-9]+)*")) {
                throw new IllegalArgumentException("skillId is invalid");
            }
            label = displayText(label, "label", 128, false);
            description = displayText(description, "description", 1_024, false);
            version = displayText(version, "version", 128, false);
            packageDigest = text(packageDigest, "packageDigest", 64);
            if (!packageDigest.matches("[a-f0-9]{64}")) {
                throw new IllegalArgumentException("packageDigest must be lowercase SHA-256");
            }
            scope = Objects.requireNonNull(scope, "scope");
            if (resourceCount < 0 || resourceCount > 10_000) {
                throw new IllegalArgumentException("resourceCount must be in [0, 10000]");
            }
        }
    }

    /**
     * Immutable candidates from one bounded Java Skill catalog snapshot.
     */
    public record SkillCatalogSearchResult(String query, String catalogDigest, SkillCatalogCoverage coverage,
            int totalMatches, boolean truncated, List<String> truncationReasons, List<SkillCandidate> candidates) {
        /**
         * Validates digest, count, uniqueness and partial-coverage facts.
         */
        public SkillCatalogSearchResult {
            query = displayText(query, "query", 256, true);
            catalogDigest = text(catalogDigest, "catalogDigest", 64);
            if (!catalogDigest.matches("[a-f0-9]{64}")) {
                throw new IllegalArgumentException("catalogDigest must be lowercase SHA-256");
            }
            coverage = Objects.requireNonNull(coverage, "coverage");
            truncationReasons = List.copyOf(Objects.requireNonNull(truncationReasons, "truncationReasons"));
            candidates = List.copyOf(Objects.requireNonNull(candidates, "candidates"));
            if (candidates.size() > MAX_SKILL_RESULTS || totalMatches < candidates.size()
                    || (!truncated && totalMatches != candidates.size())
                    || (coverage == SkillCatalogCoverage.PARTIAL && truncationReasons.isEmpty())
                    || (coverage == SkillCatalogCoverage.COMPLETE && !truncated && !truncationReasons.isEmpty())
                    || (truncated && truncationReasons.isEmpty()) || truncationReasons.size() > 16
                    || truncationReasons.stream().anyMatch(reason -> !reason.matches("[A-Z][A-Z0-9_]{0,63}"))
                    || candidates.stream().anyMatch(Objects::isNull)
                    || candidates.stream().map(SkillCandidate::id).distinct().count() != candidates.size()
                    || candidates.stream().map(SkillCandidate::skillId).distinct().count() != candidates.size()) {
                throw new IllegalArgumentException("Skill catalog result is inconsistent");
            }
        }
    }

    /**
     * Closed set of Java-authoritative workspace reference candidates.
     */
    public enum WorkspaceReferenceKind {
        /**
         * Existing regular file inside the canonical workspace.
         */
        FILE,
        /**
         * Existing directory inside the canonical workspace.
         */
        DIRECTORY
    }

    /**
     * Completeness of one bounded Java workspace observation.
     */
    public enum WorkspaceCoverage {
        /**
         * The configured workspace view was observed completely.
         */
        COMPLETE,
        /**
         * A hard bound, timeout or unreadable path limited observation.
         */
        PARTIAL
    }

    /**
     * Bounded fuzzy-search intent for Composer workspace references.
     */
    public record WorkspaceReferenceSearchParams(String sessionId, String query, List<WorkspaceReferenceKind> kinds,
            int limit) {
        /**
         * Validates the closed kind filter and result budget.
         */
        public WorkspaceReferenceSearchParams {
            sessionId = optionalText(sessionId, "sessionId", 160);
            query = displayText(query, "query", 256, false);
            kinds = List.copyOf(Objects.requireNonNull(kinds, "kinds"));
            if (kinds.isEmpty() || kinds.size() > 2 || kinds.stream().anyMatch(Objects::isNull)
                    || kinds.stream().distinct().count() != kinds.size()) {
                throw new IllegalArgumentException("kinds must contain distinct workspace reference kinds");
            }
            if (limit < 1 || limit > MAX_WORKSPACE_REFERENCE_RESULTS) {
                throw new IllegalArgumentException("limit must be in [1, 100]");
            }
        }
    }

    /**
     * One query in a short-lived Java-owned workspace-reference search
     * session. While retained by the Host's bounded read cache, reusing the
     * identity reuses one frozen observation. Stop or cache eviction releases
     * that observation; a later query may observe again. This identity does not
     * pin workspace facts or grant execution authority.
     */
    public record WorkspaceReferenceSearchSessionParams(String sessionId, String searchSessionId, String query,
            List<WorkspaceReferenceKind> kinds, int limit) {
        public WorkspaceReferenceSearchSessionParams {
            sessionId = optionalText(sessionId, "sessionId", 160);
            searchSessionId = text(searchSessionId, "searchSessionId", 160);
            if (!searchSessionId.matches("workspace-search:[a-f0-9]{32}")) {
                throw new IllegalArgumentException("searchSessionId must be an opaque Product search identity");
            }
            query = displayText(query, "query", 256, false);
            kinds = List.copyOf(Objects.requireNonNull(kinds, "kinds"));
            if (kinds.isEmpty() || kinds.size() > 2 || kinds.stream().anyMatch(Objects::isNull)
                    || kinds.stream().distinct().count() != kinds.size()) {
                throw new IllegalArgumentException("kinds must contain distinct workspace reference kinds");
            }
            if (limit < 1 || limit > MAX_WORKSPACE_REFERENCE_RESULTS) {
                throw new IllegalArgumentException("limit must be in [1, 100]");
            }
        }

        public WorkspaceReferenceSearchParams search() {
            return new WorkspaceReferenceSearchParams(sessionId, query, kinds, limit);
        }
    }

    /**
     * Explicit release intent for a Product workspace-reference search
     * session.
     */
    public record WorkspaceReferenceSearchSessionStopParams(String sessionId, String searchSessionId) {
        public WorkspaceReferenceSearchSessionStopParams {
            sessionId = optionalText(sessionId, "sessionId", 160);
            searchSessionId = text(searchSessionId, "searchSessionId", 160);
            if (!searchSessionId.matches("workspace-search:[a-f0-9]{32}")) {
                throw new IllegalArgumentException("searchSessionId must be an opaque Product search identity");
            }
        }
    }

    /**
     * Idempotent release receipt for a Product workspace-reference search
     * session.
     */
    public record WorkspaceReferenceSearchSessionStopResult(String searchSessionId, boolean stopped) {
        public WorkspaceReferenceSearchSessionStopResult {
            searchSessionId = text(searchSessionId, "searchSessionId", 160);
        }
    }

    /**
     * One display-safe candidate with a Java-derived workspace binding.
     */
    public record WorkspaceReferenceCandidate(String id, WorkspaceReferenceKind kind, String path, String label,
            long bytes) {
        /**
         * Validates binding identity, canonical relative path and kind facts.
         */
        public WorkspaceReferenceCandidate {
            id = text(id, "id", 96);
            if (!id.matches("workspace-ref:[a-f0-9]{64}")) {
                throw new IllegalArgumentException("id must be a Java-derived workspace binding");
            }
            kind = Objects.requireNonNull(kind, "kind");
            path = relativePath(path);
            label = displayText(label, "label", 512, false);
            if ((kind == WorkspaceReferenceKind.FILE && bytes < 0)
                    || (kind == WorkspaceReferenceKind.DIRECTORY && bytes != -1)) {
                throw new IllegalArgumentException("bytes must be exact for files and -1 for directories");
            }
        }
    }

    /**
     * Immutable bounded candidates from one Java-authoritative catalog read.
     */
    public record WorkspaceReferenceSearchResult(String query, WorkspaceCoverage coverage, int totalMatches,
            boolean truncated, List<String> truncationReasons, List<WorkspaceReferenceCandidate> candidates) {
        /**
         * Validates count, uniqueness and truncation semantics.
         */
        public WorkspaceReferenceSearchResult {
            query = displayText(query, "query", 256, false);
            coverage = Objects.requireNonNull(coverage, "coverage");
            truncationReasons = List.copyOf(Objects.requireNonNull(truncationReasons, "truncationReasons"));
            candidates = List.copyOf(Objects.requireNonNull(candidates, "candidates"));
            if (candidates.size() > MAX_WORKSPACE_REFERENCE_RESULTS || totalMatches < candidates.size()
                    || (!truncated && totalMatches != candidates.size()) || (!truncated && !truncationReasons.isEmpty())
                    || (coverage == WorkspaceCoverage.PARTIAL && (!truncated || truncationReasons.isEmpty()))
                    || truncationReasons.size() > 16
                    || truncationReasons.stream().anyMatch(reason -> !reason.matches("[A-Z][A-Z0-9_]{0,63}"))
                    || candidates.stream().anyMatch(Objects::isNull)
                    || candidates.stream().map(WorkspaceReferenceCandidate::id).distinct().count() != candidates.size()) {
                throw new IllegalArgumentException("workspace reference result is inconsistent");
            }
        }
    }

    /**
     * Integrity-bound Product intent to preview one searched workspace file.
     */
    public record WorkspaceFilePreviewParams(String sessionId, String referenceId, String path, int startLine,
            int maxLines, int maxBytes) {
        /**
         * Validates reference binding and preview budgets.
         */
        public WorkspaceFilePreviewParams {
            sessionId = optionalText(sessionId, "sessionId", 160);
            referenceId = text(referenceId, "referenceId", 96);
            if (!referenceId.matches("workspace-ref:[a-f0-9]{64}")) {
                throw new IllegalArgumentException("referenceId must be a Java-derived workspace binding");
            }
            path = relativePath(path);
            WorkspaceFilePreviewValidation.bounds(startLine, maxLines, maxBytes);
        }
    }

    /**
     * Explicit file link; the Product Host resolves it within the selected Session workspace.
     */
    public record WorkspaceFileOpenParams(String sessionId, String path, int startLine, int maxLines, int maxBytes) {
        public WorkspaceFileOpenParams {
            sessionId = optionalText(sessionId, "sessionId", 160);
            path = text(path, "path", 4096);
            WorkspaceFilePreviewValidation.open(path, startLine, maxLines, maxBytes);
        }
    }

    /**
     * One verified UTF-8 window from the current workspace file.
     */
    public record WorkspaceFilePreviewResult(String referenceId, String path, String sha256, long totalBytes,
            int startLine, int endLine, int totalLines, boolean truncated, String content) {
        /**
         * Validates integrity, line and frame-safe content facts.
         */
        public WorkspaceFilePreviewResult {
            referenceId = text(referenceId, "referenceId", 96);
            path = relativePath(path);
            sha256 = text(sha256, "sha256", 64);
            content = AppProtocolValues.content(content, "content", MAX_WORKSPACE_PREVIEW_BYTES);
            WorkspaceFilePreviewValidation.result(sha256, totalBytes, startLine, endLine, totalLines, content);
        }
    }

    /**
     * Exact, bounded and parent-before-child Session family result.
     */
    public record SessionLineageResult(boolean found, String selectedSessionId, String rootSessionId, int totalSessions,
            boolean truncated, List<SessionSummary> sessions) {
        /**
         * Validates absence semantics, parent closure and truncation facts.
         */
        public SessionLineageResult {
            selectedSessionId = text(selectedSessionId, "selectedSessionId", 160);
            rootSessionId = optionalText(rootSessionId, "rootSessionId", 160);
            sessions = List.copyOf(Objects.requireNonNull(sessions, "sessions"));
            if (!found) {
                if (!rootSessionId.isEmpty() || totalSessions != 0 || truncated || !sessions.isEmpty()) {
                    throw new IllegalArgumentException("a missing lineage result must contain no family facts");
                }
            } else {
                if (rootSessionId.isEmpty() || sessions.isEmpty() || sessions.size() > MAX_SESSION_LINEAGE_ENTRIES
                        || totalSessions < sessions.size() || truncated != (totalSessions > sessions.size())) {
                    throw new IllegalArgumentException("lineage result bounds are inconsistent");
                }
                HashSet<String> admitted = new HashSet<>();
                boolean selected = false;
                for (int index = 0; index < sessions.size(); index++) {
                    SessionSummary session = Objects.requireNonNull(sessions.get(index), "sessions item");
                    if (!admitted.add(session.sessionId())) {
                        throw new IllegalArgumentException("lineage sessions must have unique identities");
                    }
                    if (index == 0) {
                        if (!session.sessionId().equals(rootSessionId) || !session.forkedFromSessionId().isEmpty()) {
                            throw new IllegalArgumentException("the first lineage Session must be its root");
                        }
                    } else if (session.forkedFromSessionId().isEmpty()
                            || !admitted.contains(session.forkedFromSessionId())) {
                        throw new IllegalArgumentException(
                                "lineage sessions must be parent-closed and parent-before-child");
                    }
                    selected |= session.sessionId().equals(selectedSessionId);
                }
                if (!selected) {
                    throw new IllegalArgumentException("lineage sessions must contain selectedSessionId");
                }
            }
        }
    }

    /**
     * Successful initialization negotiation result.
     */
    public record InitializeResult(String protocolVersion, String runtimeVersion, String lifecycle,
            ClientCapabilities negotiated, RuntimeCapabilities capabilities, ProductHostInfo productHost,
            List<String> retainedRunIds) {
        /**
         * Validates initialization result identities.
         *
         * @param protocolVersion negotiated protocol version
         * @param runtimeVersion server implementation version
         * @param lifecycle process lifecycle model
         * @param negotiated accepted client capabilities
         * @param capabilities server capabilities and limits
         * @param productHost Java-authoritative Product and workspace identity
         * @param retainedRunIds frozen recovery membership, consumed through runtime/snapshot before live events
         */
        public InitializeResult {
            protocolVersion = text(protocolVersion, "protocolVersion", 32);
            runtimeVersion = text(runtimeVersion, "runtimeVersion", 128);
            lifecycle = text(lifecycle, "lifecycle", 64);
            negotiated = Objects.requireNonNull(negotiated, "negotiated");
            capabilities = Objects.requireNonNull(capabilities, "capabilities");
            productHost = Objects.requireNonNull(productHost, "productHost");
            retainedRunIds = List.copyOf(Objects.requireNonNull(retainedRunIds, "retainedRunIds"));
            if (retainedRunIds.size() > MAX_PROCESS_RUNS
                    || new HashSet<>(retainedRunIds).size() != retainedRunIds.size()) {
                throw new IllegalArgumentException("Invalid retained Run inventory");
            }
            retainedRunIds.forEach(id -> text(id, "retainedRunId", 160));
        }
    }

    /**
     * Starts one resource-isolated task in a bounded multi-task process.
     */
    public record RunStartParams(ProductPromptSubmission prompt, String inputId, String sessionId, RunIntent intent,
            RunApprovalPolicy approvalPolicy, RunCollaborationMode collaborationMode, String modelProfileId,
            Map<String, String> metadata) {
        public RunStartParams {
            prompt = Objects.requireNonNull(prompt, "prompt");
            inputId = text(inputId, "inputId", 160);
            sessionId = optionalText(sessionId, "sessionId", 160);
            intent = Objects.requireNonNull(intent, "intent");
            approvalPolicy = Objects.requireNonNull(approvalPolicy, "approvalPolicy");
            collaborationMode = Objects.requireNonNull(collaborationMode, "collaborationMode");
            modelProfileId = optionalText(modelProfileId, "modelProfileId", 160);
            if (intent != RunIntent.NORMAL && !modelProfileId.isEmpty()) {
                throw new IllegalArgumentException("Recovery runs cannot change the Session model profile");
            }
            if (intent != RunIntent.NORMAL && collaborationMode != RunCollaborationMode.DEFAULT) {
                throw new IllegalArgumentException("Recovery runs must use the default collaboration mode");
            }
            metadata = stringMap(metadata, "metadata", 32, 128, 1_024, 8_192);
        }
    }

    /**
     * Run-start receipt emitted before run notifications.
     */
    public record RunStartedResult(String runId, String inputId, RunStartOutcome outcome) {
        /**
         * Validates the Runtime-assigned run identity.
         *
         * @param runId Runtime-assigned run identity
         * @param inputId exact submitted USER message identity
         * @param outcome whether this request started or reconciled the task
         */
        public RunStartedResult {
            runId = text(runId, "runId", 160);
            inputId = text(inputId, "inputId", 160);
            outcome = Objects.requireNonNull(outcome, "outcome");
        }
    }

    /**
     * Steering or follow-up intent for the active run.
     */
    public record RunTextControlParams(String runId, String inputId, ProductPromptSubmission prompt) {
        /**
         * Validates run identity and bounded USER content.
         *
         * @param runId active run identity
         * @param inputId client-stable USER input identity for safe retry
         * @param prompt steering or follow-up product intent
         */
        public RunTextControlParams {
            runId = AppProtocolValues.text(runId, "runId", 160);
            inputId = AppProtocolValues.text(inputId, "inputId", 160);
            prompt = Objects.requireNonNull(prompt, "prompt");
        }
    }

    /**
     * Product placement selected for one Runtime control input.
     */
    public enum RunInputPlacement {
        /**
         * Apply at the next safe Provider boundary of the active run.
         */
        STEERING,
        /**
         * Apply only after the current candidate answer.
         */
        FOLLOW_UP
    }

    /**
     * Stable receipt for one exact steering or follow-up occurrence.
     */
    public record RunInputReceipt(boolean accepted, String reason, String inputId, RunInputPlacement placement) {
        /**
         * Validates the exact Runtime message identity and placement.
         */
        public RunInputReceipt {
            reason = text(reason, "reason", 1_024);
            inputId = text(inputId, "inputId", 160);
            placement = Objects.requireNonNull(placement, "placement");
        }
    }

    /**
     * Cooperative cancellation intent for the active run.
     */
    public record RunCancelParams(String runId, String reason) {
        /**
         * Validates run identity and bounded reason.
         *
         * @param runId active run identity
         * @param reason cancellation reason
         */
        public RunCancelParams {
            runId = text(runId, "runId", 160);
            reason = text(reason, "reason", 512);
        }
    }

    /**
     * Client decision for one exact pending approval request.
     */
    public record ApprovalRespondParams(String approvalId, ApprovalOutcome outcome, ApprovalScope scope, String actor,
            String reason) {
        /**
         * Validates exact approval identity and audit fields.
         *
         * @param approvalId exact pending approval identity
         * @param outcome client decision
         * @param scope one exact call or a Runtime-offered reusable scope
         * @param actor audited decision actor
         * @param reason audited decision reason
         */
        public ApprovalRespondParams {
            approvalId = text(approvalId, "approvalId", 160);
            outcome = Objects.requireNonNull(outcome, "outcome");
            scope = Objects.requireNonNull(scope, "scope");
            if (outcome == ApprovalOutcome.DENIED && scope != ApprovalScope.ONCE) {
                throw new IllegalArgumentException("A denied approval must use ONCE scope");
            }
            actor = displayText(actor, "actor", 160, false);
            reason = AppProtocolValues.requireApprovalReason(text(reason, "reason", 1_024));
        }
    }

    /**
     * Client answer for one exact pending Product question.
     */
    public record QuestionAnswerParams(String interactionId, String answer) {
        /**
         * Validates exact interaction identity and bounded human content.
         */
        public QuestionAnswerParams {
            interactionId = text(interactionId, "interactionId", 160);
            answer = content(answer, "answer", 4_096);
            if (answer.isBlank() || answer.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("answer must be non-blank and contain no NUL");
            }
        }
    }

    /**
     * Outcomes a first-party client may supply.
     */
    public enum ApprovalOutcome {
        /**
         * Client authorizes the exact proposed call.
         */
        APPROVED,
        /**
         * Client denies the exact proposed call.
         */
        DENIED
    }

    /**
     * Lifetime requested when approving one Runtime-offered decision.
     */
    public enum ApprovalScope {
        /**
         * Release only the exact pending call.
         */
        ONCE,
        /**
         * Install the exact scope offered by the Runtime for this Session.
         */
        SESSION,
        /**
         * Persist the exact scope for this canonical workspace.
         */
        PROJECT
    }

    /**
     * Request active Runtime-process approval grants for one logical Session.
     */
    public record ApprovalGrantListParams(String sessionId) {
        /**
         * @param sessionId exact logical Session identity
         */
        public ApprovalGrantListParams {
            sessionId = text(sessionId, "sessionId", 160);
        }
    }

    /**
     * One Runtime-owned reusable approval scope.
     */
    public record ApprovalGrantSummary(String scopeId, ApprovalGrantKind kind, String label, String actor,
            String grantedAt, ApprovalGrantLifetime lifetime) {
        /**
         * Validates the display-safe, auditable grant receipt.
         */
        public ApprovalGrantSummary {
            scopeId = text(scopeId, "scopeId", 64);
            if (!scopeId.matches("grant_[a-f0-9]{32}")) {
                throw new IllegalArgumentException("scopeId must be a Runtime-issued grant identity");
            }
            kind = Objects.requireNonNull(kind, "kind");
            label = displayText(label, "label", 512, false);
            actor = displayText(actor, "actor", 160, false);
            grantedAt = text(grantedAt, "grantedAt", 128);
            try {
                Instant.parse(grantedAt);
            } catch (DateTimeParseException invalid) {
                throw new IllegalArgumentException("grantedAt must be an ISO-8601 instant", invalid);
            }
            lifetime = Objects.requireNonNull(lifetime, "lifetime");
        }
    }

    /**
     * Closed reusable-scope vocabulary offered by the Runtime.
     */
    public enum ApprovalGrantKind {
        /**
         * All first-party apply_patch calls inside this workspace Session.
         */
        TOOL,
        /**
         * Only calls with the same Tool name and exact argument digest.
         */
        EXACT_CALL
    }

    /**
     * Closed reusable grant lifetime vocabulary.
     */
    public enum ApprovalGrantLifetime {
        /**
         * Grant disappears when this App Server process closes.
         */
        RUNTIME_SESSION,
        /**
         * Grant persists in user-private state for one canonical workspace.
         */
        PROJECT
    }

    /**
     * Active grants for one Session, in installation order.
     */
    public record ApprovalGrantListResult(String sessionId, List<ApprovalGrantSummary> grants) {
        /**
         * Validates bounded unique active grants.
         */
        public ApprovalGrantListResult {
            sessionId = text(sessionId, "sessionId", 160);
            grants = List.copyOf(Objects.requireNonNull(grants, "grants"));
            if (grants.size() > MAX_SESSION_APPROVAL_GRANTS) {
                throw new IllegalArgumentException("grants must contain at most 128 entries");
            }
            HashSet<String> identities = new HashSet<>();
            if (grants
                .stream()
                .anyMatch(grant -> !identities.add(grant.scopeId()))) {
                throw new IllegalArgumentException("grants must have unique scope identities");
            }
        }
    }

    /**
     * Explicit revocation of one Runtime-issued Session grant.
     */
    public record ApprovalGrantRevokeParams(String sessionId, String scopeId) {
        /**
         * Validates exact Session and grant identities.
         */
        public ApprovalGrantRevokeParams {
            sessionId = text(sessionId, "sessionId", 160);
            scopeId = text(scopeId, "scopeId", 64);
            if (!scopeId.matches("grant_[a-f0-9]{32}")) {
                throw new IllegalArgumentException("scopeId must be a Runtime-issued grant identity");
            }
        }
    }

    /**
     * Idempotent revocation receipt.
     */
    public record ApprovalGrantRevokeResult(String sessionId, String scopeId, boolean revoked) {
        /**
         * Validates echoed identities.
         */
        public ApprovalGrantRevokeResult {
            new ApprovalGrantRevokeParams(sessionId, scopeId);
        }
    }

    /**
     * Bounded read intent for an advertised opaque artifact.
     */
    public record ArtifactReadParams(String uri, long offset, int maxBytes) {
        /**
         * Validates opaque identity and range limits.
         *
         * @param uri advertised opaque artifact identity
         * @param offset zero-based decoded byte offset
         * @param maxBytes maximum decoded bytes to return
         */
        public ArtifactReadParams {
            uri = text(uri, "uri", 64);
            if (!uri.matches("artifact://[a-f0-9]{32}")) {
                throw new IllegalArgumentException("uri must contain one opaque artifact identity");
            }
            if (offset < 0) {
                throw new IllegalArgumentException("offset must be non-negative");
            }
            if (maxBytes < 1 || maxBytes > MAX_ARTIFACT_PAGE_BYTES) {
                throw new IllegalArgumentException("maxBytes must be in [1, 65536]");
            }
        }
    }

    /**
     * Base64-encoded artifact page returned over JSON.
     */
    public record ArtifactPageResult(String uri, String digest, long totalBytes, long offset, String encoding,
            String data, boolean endOfArtifact) {
        /**
         * Validates page identity and bounded encoded content.
         *
         * @param uri opaque artifact identity
         * @param digest complete artifact digest
         * @param totalBytes complete decoded artifact size
         * @param offset zero-based decoded page offset
         * @param encoding wire encoding, currently {@code base64}
         * @param data encoded page bytes
         * @param endOfArtifact whether this page reaches the artifact end
         */
        public ArtifactPageResult {
            uri = text(uri, "uri", 64);
            digest = text(digest, "digest", 64);
            encoding = text(encoding, "encoding", 32);
            data = content(data, "data", 90_000);
            if (!uri.matches("artifact://[a-f0-9]{32}")) {
                throw new IllegalArgumentException("Invalid artifact URI");
            }
            if (!digest.matches("[a-f0-9]{64}")) {
                throw new IllegalArgumentException("Invalid artifact digest");
            }
            if (totalBytes < 0 || offset < 0 || offset > totalBytes) {
                throw new IllegalArgumentException("Invalid artifact page range");
            }
            if (!encoding.equals("base64")) {
                throw new IllegalArgumentException("Artifact encoding must be base64");
            }
        }

        @Override
        public String toString() {
            return "ArtifactPageResult[uri=" + uri + ", totalBytes=" + totalBytes + ", offset=" + offset
                    + ", encodedChars=" + data.length() + ", endOfArtifact=" + endOfArtifact + ']';
        }
    }

    /**
     * Paged changed-path projection for an active or terminal run.
     *
     * <p>Cursor zero selects one immutable Java-authoritative workspace snapshot. Every continuation cursor belongs
     * to that exact snapshot even when the active workspace changes between page requests.</p>
     */
    public record WorkspaceDiffParams(String runId, int cursor, int maxEntries) {
        /**
         * Validates run identity and bounded page request.
         *
         * @param runId active or terminal run identity
         * @param cursor zero-based entry cursor within the cursor-zero snapshot
         * @param maxEntries maximum entries to return
         */
        public WorkspaceDiffParams {
            runId = text(runId, "runId", 160);
            if (cursor < 0) {
                throw new IllegalArgumentException("cursor must be non-negative");
            }
            if (maxEntries < 1 || maxEntries > MAX_DIFF_ENTRIES) {
                throw new IllegalArgumentException("maxEntries must be in [1, 256]");
            }
        }
    }

    /**
     * One path/digest fact and optional retained Java-authoritative patch.
     */
    public record DiffEntry(String path, String baselineDigest, String digest, int additions, int deletions,
            String patchUri, String patchDigest, long patchBytes, boolean patchAvailable, String unavailableReasonCode,
            String unavailableReason) {
        /**
         * Validates workspace-relative path and digest/deletion fact.
         *
         * @param path workspace-relative changed path
         * @param baselineDigest opening SHA-256 digest or {@code absent}
         * @param digest current SHA-256 digest or {@code absent}
         * @param additions authoritative added-line count, or {@code -1}
         * @param deletions authoritative deleted-line count, or {@code -1}
         * @param patchUri retained unified-patch artifact identity, or empty
         * @param patchDigest retained patch SHA-256, or empty
         * @param patchBytes retained patch byte length
         * @param patchAvailable whether the patch artifact is readable
         * @param unavailableReasonCode stable locale-neutral reason code
         * @param unavailableReason bounded explanation when no patch is available
         */
        public DiffEntry {
            path = relativePath(path);
            baselineDigest = digestOrAbsent(baselineDigest, "baselineDigest");
            digest = digestOrAbsent(digest, "digest");
            patchUri = Objects.requireNonNull(patchUri, "patchUri");
            patchDigest = Objects.requireNonNull(patchDigest, "patchDigest");
            unavailableReasonCode = Objects.requireNonNull(unavailableReasonCode, "unavailableReasonCode");
            unavailableReason = Objects.requireNonNull(unavailableReason, "unavailableReason");
            if (baselineDigest.equals(digest)) {
                throw new IllegalArgumentException("Diff entry must describe a changed path");
            }
            if (patchAvailable) {
                if (additions < 0 || deletions < 0 || !patchUri.matches("artifact://[a-f0-9]{32}")
                        || !patchDigest.matches("[a-f0-9]{64}") || patchBytes < 1 || !unavailableReasonCode.isEmpty()
                        || !unavailableReason.isEmpty()) {
                    throw new IllegalArgumentException("Available patch evidence is incomplete");
                }
            } else if (additions != -1 || deletions != -1 || !patchUri.isEmpty() || !patchDigest.isEmpty()
                    || patchBytes != 0 || !unavailableReasonCode.matches("[a-z][a-z0-9]*(?:[.-][a-z0-9]+)*")
                    || unavailableReasonCode.length() > 128 || unavailableReason.isBlank()
                    || unavailableReason.length() > 256) {
                throw new IllegalArgumentException("Unavailable patch evidence has an invalid shape");
            }
        }

        @Override
        public String toString() {
            return "DiffEntry[pathChars=" + path.length() + ", additions=" + additions + ", deletions=" + deletions
                    + ", patchAvailable=" + patchAvailable + ", patchBytes=" + patchBytes + ']';
        }

        private static String digestOrAbsent(String value, String name) {
            String digest = Objects.requireNonNull(value, name);
            if (!digest.equals("absent") && !digest.matches("[a-f0-9]{64}")) {
                throw new IllegalArgumentException(name + " must be lowercase SHA-256 or absent");
            }
            return digest;
        }
    }

    /**
     * One immutable page from the workspace snapshot selected by cursor zero.
     */
    public record WorkspaceDiffResult(String runId, int cursor, List<DiffEntry> entries, int nextCursor,
            int totalEntries, boolean truncated) {
        /**
         * Validates page continuity within one active-or-terminal Run snapshot.
         *
         * @param runId active or terminal run identity
         * @param cursor zero-based requested cursor
         * @param entries immutable returned entries
         * @param nextCursor next cursor, or {@code -1} at the end
         * @param totalEntries complete changed-entry count
         * @param truncated whether source change evidence was truncated
         */
        public WorkspaceDiffResult {
            runId = text(runId, "runId", 160);
            entries = List.copyOf(Objects.requireNonNull(entries, "entries"));
            if (cursor < 0 || totalEntries < 0 || cursor > totalEntries || entries.size() > MAX_DIFF_ENTRIES
                    || cursor + entries.size() > totalEntries) {
                throw new IllegalArgumentException("Invalid workspace diff page");
            }
            int expectedNext = cursor + entries.size();
            if (nextCursor != -1 && nextCursor != expectedNext) {
                throw new IllegalArgumentException("nextCursor must advance by the returned entry count");
            }
            if ((expectedNext < totalEntries) != (nextCursor >= 0)) {
                throw new IllegalArgumentException("nextCursor must exist exactly when entries remain");
            }
        }
    }

    /**
     * Process-local acknowledgement for control and approval requests.
     */
    public record Acknowledgement(boolean accepted, String reason) {
        /**
         * Validates the bounded acknowledgement explanation.
         *
         * @param accepted whether the request was accepted
         * @param reason bounded acceptance explanation
         */
        public Acknowledgement {
            reason = text(reason, "reason", 1_024);
        }
    }

    /**
     * Empty parameters for an orderly runtime shutdown request.
     */
    public record ShutdownParams() {}

    /**
     * Empty successful result for shutdown.
     */
    public record ShutdownResult(boolean accepted) {}

    /**
     * Lifecycle represented by one process-local Run snapshot.
     */
    public enum RuntimeLifecycle {
        IDLE,
        RUNNING,
        TERMINAL
    }

    /**
     * Reads one stable page of the current process-local Run projection.
     * Sequence zero asks Java to capture a new watermark; subsequent pages
     * repeat the returned watermark.
     */
    public record RuntimeSnapshotParams(String runId, long snapshotSequence, int cursor, int maxEvents) {
        public RuntimeSnapshotParams {
            runId = text(runId, "runId", 160);
            if (snapshotSequence < 0) {
                throw new IllegalArgumentException("snapshotSequence must be non-negative");
            }
            if (cursor < 0) {
                throw new IllegalArgumentException("cursor must be non-negative");
            }
            if (maxEvents < 1 || maxEvents > MAX_RUNTIME_SNAPSHOT_EVENTS) {
                throw new IllegalArgumentException("maxEvents must be in [1, 128]");
            }
        }
    }

    /**
     * Empty parameters for reading the original process initialization without renegotiation.
     */
    public record RuntimeAttachParams() {}

    /**
     * Empty parameters for the process-local Run catalog.
     */
    public record RuntimeListParams() {}

    /**
     * Stable process-local identity and lifecycle for one retained Run.
     */
    public record RuntimeRunSummary(String sessionId, String runId, RuntimeLifecycle lifecycle) {
        public RuntimeRunSummary {
            sessionId = optionalText(sessionId, "sessionId", 160);
            runId = text(runId, "runId", 160);
            lifecycle = Objects.requireNonNull(lifecycle, "lifecycle");
            if (lifecycle == RuntimeLifecycle.IDLE) {
                throw new IllegalArgumentException("Retained Runs cannot have an idle lifecycle");
            }
        }
    }

    /**
     * Bounded process-local Run catalog used for Renderer reattachment.
     */
    public record RuntimeListResult(List<RuntimeRunSummary> runs) {
        public RuntimeListResult {
            runs = List.copyOf(Objects.requireNonNull(runs, "runs"));
            if (runs.size() > MAX_PROCESS_RUNS) {
                throw new IllegalArgumentException("Runtime Run catalog exceeds its process bound");
            }
            HashSet<String> runIds = new HashSet<>();
            HashSet<String> sessionIds = new HashSet<>();
            for (RuntimeRunSummary run : runs) {
                Objects.requireNonNull(run, "runs item");
                if (!runIds.add(run.runId())
                        || (run.lifecycle() == RuntimeLifecycle.RUNNING && !run.sessionId().isEmpty()
                        && !sessionIds.add(run.sessionId()))) {
                    throw new IllegalArgumentException("Runtime Run catalog contains duplicate identities");
                }
            }
        }
    }

    /**
     * Authoritative bounded Product projection used only to attach a newly
     * created presentation client to the still-running Java process.
     */
    public record RuntimeSnapshotResult(RuntimeLifecycle lifecycle, String sessionId, String runId,
            long snapshotSequence, int cursor, List<AppEvent> events, int nextCursor, int totalEvents,
            boolean complete) {
        public RuntimeSnapshotResult {
            lifecycle = Objects.requireNonNull(lifecycle, "lifecycle");
            sessionId = optionalText(sessionId, "sessionId", 160);
            runId = optionalText(runId, "runId", 160);
            events = List.copyOf(Objects.requireNonNull(events, "events"));
            if (snapshotSequence < 0 || cursor < 0 || totalEvents < 0 || cursor > totalEvents
                    || events.size() > MAX_RUNTIME_SNAPSHOT_EVENTS || cursor + events.size() > totalEvents) {
                throw new IllegalArgumentException("Invalid Runtime snapshot page");
            }
            int expectedNext = cursor + events.size();
            if (nextCursor != -1 && nextCursor != expectedNext) {
                throw new IllegalArgumentException("nextCursor must advance by the returned event count");
            }
            if ((expectedNext < totalEvents) != (nextCursor >= 0)) {
                throw new IllegalArgumentException("nextCursor must exist exactly when snapshot events remain");
            }
            if (lifecycle == RuntimeLifecycle.IDLE) {
                if (!sessionId.isEmpty() || !runId.isEmpty() || snapshotSequence != 0 || !events.isEmpty()
                        || totalEvents != 0 || !complete) {
                    throw new IllegalArgumentException("Idle Runtime snapshots must be empty and complete");
                }
            } else if (runId.isEmpty()) {
                throw new IllegalArgumentException("Active Runtime snapshots require a Run identity");
            }
            long previous = 0;
            for (AppEvent event : events) {
                Objects.requireNonNull(event, "events item");
                if (!event.runId().equals(runId) || event.type().equals("initialized") || event.sequence() <= previous
                        || event.sequence() > snapshotSequence) {
                    throw new IllegalArgumentException("Runtime snapshot events disagree with its Run watermark");
                }
                previous = event.sequence();
            }
        }
    }

    /**
     * Ordered server notification. Deltas are projections; records with
     * {@code authoritative=true} close their named item or the complete run.
     */
    public record AppEvent(int schemaVersion, String eventId, String sessionId, String runId, String turnId,
            String toolCallId, long sequence, String occurredAt, String type, boolean authoritative,
            Map<String, Object> data) {
        /**
         * Validates identity, ordering and a bounded JSON-like payload.
         *
         * @param schemaVersion app-event schema version
         * @param eventId identity unique within the process or Run sequence scope
         * @param sessionId optional Session identity
         * @param runId owning run identity
         * @param turnId optional turn identity
         * @param toolCallId optional ToolCall identity
         * @param sequence process-local run event sequence
         * @param occurredAt projection timestamp
         * @param type stable app event type
         * @param authoritative whether the event closes its named item
         * @param data bounded JSON-like event facts
         */
        public AppEvent {
            if (schemaVersion != 1) {
                throw new IllegalArgumentException("App event schemaVersion must be 1");
            }
            eventId = text(eventId, "eventId", 160);
            sessionId = optionalText(sessionId, "sessionId", 160);
            runId = optionalText(runId, "runId", 160);
            turnId = optionalText(turnId, "turnId", 160);
            toolCallId = optionalText(toolCallId, "toolCallId", 160);
            if (sequence < 1) {
                throw new IllegalArgumentException("sequence must be positive");
            }
            occurredAt = text(occurredAt, "occurredAt", 128);
            try {
                Instant.parse(occurredAt);
            } catch (DateTimeParseException invalid) {
                throw new IllegalArgumentException("occurredAt must be an ISO-8601 instant", invalid);
            }
            type = text(type, "type", 128);
            if (!type.equals("initialized") && !type.matches("[a-z][a-z0-9_-]*(/[a-z][a-z0-9_-]*)+")) {
                throw new IllegalArgumentException("Invalid event type");
            }
            data = jsonObject(data, "data");
        }

        @Override
        public String toString() {
            return "AppEvent[eventId=" + eventId + ", runId=" + !runId.isEmpty() + ", turnId=" + !turnId.isEmpty()
                    + ", toolCallId=" + !toolCallId.isEmpty() + ", sequence=" + sequence + ", type=" + type
                    + ", authoritative=" + authoritative + ", dataEntries=" + data.size() + ']';
        }
    }
}
