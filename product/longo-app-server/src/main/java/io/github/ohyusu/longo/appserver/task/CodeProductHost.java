package io.github.ohyusu.longo.appserver.task;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.runtime.CodeApprovalReceipt;
import io.github.ohyusu.longo.appserver.store.ProjectApprovalGrantStore;
import io.github.ohyusu.longo.appserver.store.ProductStateStore;
import io.github.ohyusu.longo.appserver.store.TaskBriefStore;
import io.github.ohyusu.longo.appserver.store.GitDeliveryService;
import io.github.ohyusu.longo.appserver.store.WorkspaceChangeRevertService;
import io.github.ohyusu.longo.appserver.store.ProductArtifactStore;
import io.github.ohyusu.longo.appserver.store.InteractiveTerminalService;
import io.github.ohyusu.longo.appserver.session.CodeSessionTranscriptPage;
import io.github.ohyusu.longo.appserver.session.CodeProjectSummary;
import io.github.ohyusu.longo.appserver.session.CodeSessionSummary;
import io.github.ohyusu.longo.appserver.session.CodeSessionLineage;
import io.github.ohyusu.longo.appserver.session.CodeSessionListPage;
import io.github.ohyusu.longo.appserver.session.CodeSessionListQuery;
import io.github.ohyusu.longo.appserver.session.CodeProjectTaskSearchQuery;
import io.github.ohyusu.longo.appserver.session.CodeProjectTaskSearchResult;
import io.github.ohyusu.longo.appserver.session.CodeSessionInputBinding;
import io.github.ohyusu.longo.appserver.session.CodeSessionInputPrompt;
import io.github.ohyusu.longo.appserver.session.CodeSessionInputOccurrence;
import io.github.ohyusu.longo.appserver.session.CodeSessionForkModelProfile;
import io.github.ohyusu.longo.appserver.session.CodeSessionFork;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.session.input.SessionInputInbox;
import io.github.ohyusu.longo.harness.session.input.SessionInputMutationResult;
import io.github.ohyusu.longo.harness.session.input.SessionInputPlacement;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Product-owned control plane surrounding per-run task creation.
 *
 * <p>This interface deliberately owns navigation, retained input, product
 * state, workspace presentation and recovery. Per-run resource creation is a
 * cohesive part of this Host contract; it has no independent factory layer.
 * Retained run and workspace operations are narrower views of this same Host,
 * not separately owned services or lifecycles.</p>
 */
public interface CodeProductHost extends CodeRetainedRuns, CodeWorkspaceAccess, AutoCloseable {
    /** Optional Session command authority; when configured, per-run task admission is not exposed. */
    default Optional<CodeSessionAuthority> sessionAuthority() { return Optional.empty(); }

    default boolean supportsRunInputControls() {
        return true;
    }

    @Override
    default void close() {}

    /**
     * Returns the optional Host-owned interactive PTY registry.
     */
    default Optional<InteractiveTerminalService> interactiveTerminals() {
        return Optional.empty();
    }

    /**
     * Returns the Host-owned structural budget for one newly admitted Product run.
     * Generic embedders retain the Runtime's conservative defaults; a concrete
     * coding product may raise them without changing the reusable Runtime.
     */
    default RunLimits runLimits() {
        return RunLimits.defaults();
    }

    /**
     * Returns the cohesive set of optional faces this Host implements.
     * The server snapshots this declaration once at construction time.
     */
    default Set<CodeProductCapability> capabilities() {
        return Set.of();
    }

    /**
     * Returns Product identity captured by the Java Host for presentation.
     * It grants no filesystem, Provider, Session, or Runtime authority.
     */
    default AppProtocol.ProductHostInfo productHostInfo() {
        return AppProtocol.ProductHostInfo.unavailable();
    }

    /**
     * Performs one explicit, bounded and read-only Provider check. Hosts advertise
     * {@link CodeProductCapability#PROVIDER_STATUS} before this method is callable.
     */
    default AppProtocol.ProviderStatusResult providerStatus() {
        throw new UnsupportedOperationException("This host does not expose Provider status");
    }

    /**
     * Checks whether the Host supports the requested approval policy and collaboration mode before
     * a new task or its brief is prepared. An input already committed by the Host is reconciled
     * before this check. Custom Host admission applies to every mode, including read-only planning.
     *
     * @param approvalPolicy approval policy requested for the new run
     * @param collaborationMode collaboration mode requested for the new run
     */
    default void requireRunPolicy(CodeApprovalPolicy approvalPolicy, CodeCollaborationMode collaborationMode) {}

    /**
     * Rejects obsolete public hooks whose business checks the current admission API would otherwise skip.
     * This inspects inherited signatures without invoking legacy policy code.
     *
     * @param host the exact Host receiving a new task admission
     */
    static void rejectLegacyRunPolicyHooks(CodeProductHost host) {
        Class<?> hostClass = Objects.requireNonNull(host, "host").getClass();
        if (hasLegacyRunPolicyHook(hostClass, CodeApprovalPolicy.class)
                || hasLegacyRunPolicyHook(hostClass, CodeApprovalPolicy.class, CodeCollaborationMode.class)) {
            throw new IllegalStateException("Legacy Product Host admission hooks are unsupported; "
                    + "remove requireRunApprovalPolicy and migrate business checks to "
                    + "requireRunPolicy(approvalPolicy, collaborationMode)");
        }
    }

    private static boolean hasLegacyRunPolicyHook(Class<?> hostClass, Class<?>... parameterTypes) {
        try {
            hostClass.getMethod("requireRunApprovalPolicy", parameterTypes);
            return true;
        } catch (NoSuchMethodException absent) {
            return false;
        }
    }

    /**
     * Opens one task and binds exact-call approvals to the client protocol.
     * Implementations configure the model, Runner policy/capabilities, Session
     * store and workspace; the app server never invents those authorities.
     *
     * @param request complete immutable task admission request
     * @return one closeable product task
     */
    CodeTask open(CodeTaskRequest request);

    /**
     * Lists one stable page of active or archived project Sessions. The Host,
     * not the client, owns cursor interpretation and directory ordering.
     */
    default CodeSessionListPage sessions(CodeSessionListQuery query) {
        Objects.requireNonNull(query, "query");
        return new CodeSessionListPage(List.of(), "", 0);
    }

    /**
     * Lists a bounded newest-first local project catalog derived from persisted
     * Session workspace bindings. This is a Product navigation read model; it
     * grants no filesystem or cross-project execution authority.
     */
    default List<CodeProjectSummary> projects(int projectLimit, int sessionLimit) {
        return List.of();
    }

    /**
     * Searches the bounded local project task directory without opening a
     * workspace, Session, Provider, or second client-owned catalog.
     */
    default CodeProjectTaskSearchResult searchProjectTasks(CodeProjectTaskSearchQuery query) {
        Objects.requireNonNull(query, "query");
        return new CodeProjectTaskSearchResult(List.of(), 0, false);
    }

    /**
     * Persists a user-owned title for one existing Session without opening a
     * Provider or task. Missing identities return empty and create no state.
     */
    default Optional<CodeSessionSummary> renameSession(SessionId sessionId, String title) {
        return Optional.empty();
    }

    /**
     * Atomically changes whether one persisted Session appears in the active
     * task collection. This never deletes Session history.
     */
    default boolean archiveSession(SessionId sessionId, boolean archived) {
        return false;
    }

    /**
     * Permanently removes one settled Session and reports whether secondary
     * Product cleanup still needs retry. Missing identities must not create
     * product state.
     */
    default SessionDeletionOutcome deleteSession(SessionId sessionId) {
        return new SessionDeletionOutcome(false, false);
    }

    /**
     * Reads one bounded, parent-closed family containing an exact Session.
     * Missing identities return empty and must not create product state.
     *
     * @param sessionId exact project Session identity to locate
     * @param limit maximum parent-closed summaries requested
     * @return exact family facts when the Session exists
     */
    default Optional<CodeSessionLineage> sessionLineage(SessionId sessionId, int limit) {
        return Optional.empty();
    }

    /**
     * Validates or reserves an explicit session before provider/task creation.
     * Product hosts use this to enforce canonical-workspace ownership.
     *
     * @param sessionId exact client-selected session identity
     */
    default void prepareSession(SessionId sessionId) {
        // Hosts without persistent session navigation need no preparation.
    }

    /**
     * Validates one Session and intent before Provider or task construction.
     * Recovery is denied by default so a client cannot opt itself into it.
     */
    default void prepareSession(SessionId sessionId, CodeRunIntent intent) {
        Objects.requireNonNull(intent, "intent");
        if (intent != CodeRunIntent.NORMAL) {
            throw new UnsupportedOperationException("This host does not support recovery-run admission");
        }
        prepareSession(sessionId);
    }

    /**
     * Resolves an optional Host-issued profile for the next normal Run and
     * validates or reserves the exact Session binding. An active/incomplete
     * boundary must reject profile changes.
     */
    default void prepareSession(SessionId sessionId, CodeRunIntent intent, String modelProfileId) {
        Objects.requireNonNull(modelProfileId, "modelProfileId");
        if (!modelProfileId.isEmpty()) {
            throw new IllegalArgumentException("This host does not publish selectable model profiles");
        }
        prepareSession(sessionId, intent);
    }

    /**
     * Atomically publishes a new session from one committed source snapshot.
     * Hosts without persistent branching report no branches.
     *
     * @param sourceSessionId existing committed session
     * @param targetSessionId fresh client-selected identity
     * @return exact lineage fact for the published branch
     */
    default CodeSessionFork forkSession(SessionId sourceSessionId, SessionId targetSessionId) {
        throw new UnsupportedOperationException("This host does not support session forking");
    }

    /**
     * Atomically publishes a branch with an explicit immutable model-profile choice.
     * Hosts that only support exact inheritance retain the narrower overload.
     *
     * @param sourceSessionId existing committed session
     * @param targetSessionId fresh client-selected identity
     * @param profile immutable model-profile selection for the target package
     * @return exact lineage and target model profile
     */
    default CodeSessionFork forkSession(SessionId sourceSessionId, SessionId targetSessionId,
            CodeSessionForkModelProfile profile) {
        Objects.requireNonNull(profile, "profile");
        if (profile != CodeSessionForkModelProfile.INHERIT) {
            throw new UnsupportedOperationException("This host does not support current-model-profile session forking");
        }
        return forkSession(sourceSessionId, targetSessionId);
    }

    /**
     * Atomically publishes a branch from the latest tip or an exact historical
     * committed version. Historical selection is a separate host capability.
     *
     * @param sourceSessionId existing committed session
     * @param targetSessionId fresh client-selected identity
     * @param sourceVersion {@code -1} for latest, otherwise exact positive version
     * @param profile immutable model-profile selection for the target package
     * @return exact lineage and target model profile
     */
    default CodeSessionFork forkSession(SessionId sourceSessionId, SessionId targetSessionId, long sourceVersion,
            CodeSessionForkModelProfile profile) {
        if (sourceVersion != -1) {
            throw new UnsupportedOperationException("This host does not support historical session forking");
        }
        return forkSession(sourceSessionId, targetSessionId, profile);
    }

    /**
     * Publishes one fresh, latest-tip recovery branch.
     */
    default CodeSessionFork recoverSession(SessionId sourceSessionId, SessionId targetSessionId,
            CodeSessionForkModelProfile profile) {
        throw new UnsupportedOperationException("This host does not support interrupted-session recovery");
    }

    /**
     * Reads one display-safe page from a fixed committed Session snapshot.
     * Missing identities return empty without creating product state.
     *
     * @param sessionId exact project Session identity
     * @param snapshotVersion fixed version, or {@code -1} to select current
     * @param beforeSequence exclusive backward cursor, or zero on first read
     * @param maxItems maximum visible conversation items
     * @return a page when the Session exists in this workspace
     */
    default Optional<CodeSessionTranscriptPage> sessionTranscript(SessionId sessionId, long snapshotVersion,
            long beforeSequence, int maxItems) {
        return Optional.empty();
    }

    /**
     * Finds one exact committed USER identity for retry reconciliation.
     * Implementations must read canonical Session truth without opening a
     * Provider or task; absence must not create Session state.
     */
    default Optional<CodeSessionInputOccurrence> committedSessionInput(SessionId sessionId, MessageId messageId) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(messageId, "messageId");
        return Optional.empty();
    }

    /**
     * @return one Host-owned preference/draft store, when persistent state is supported
     */
    default Optional<ProductStateStore> productStateStore() {
        return Optional.empty();
    }

    /**
     * @return one owner-private Java task-contract store, when safely configured
     */
    default Optional<TaskBriefStore> taskBriefStore() {
        return Optional.empty();
    }

    /**
     * @return Product-owned Git handoff, when repository and restart-safe run
     * evidence are safely available
     */
    default Optional<GitDeliveryService> gitDeliveryService() {
        return Optional.empty();
    }

    /**
     * @return Product-owned exact workspace restoration when safely configured
     */
    default Optional<WorkspaceChangeRevertService> workspaceChangeRevertService() {
        return Optional.empty();
    }

    /**
     * Returns the Harness-owned retained-input authority when restart-safe
     * state is safely configured outside the workspace.
     */
    default Optional<SessionInputInbox> sessionInputInbox() {
        return Optional.empty();
    }

    /**
     * Persists the editor-independent Product prompt before Runtime control
     * admission. Implementations may retain it beside, but never inside, the
     * Harness input fact so a later edit restores structured references without
     * making an editor document part of Agent or Session truth.
     */
    default void prepareSessionInputPrompt(SessionId sessionId, RunId targetRunId, MessageId inputId,
            AppProtocol.ProductPromptSubmission prompt) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(targetRunId, "targetRunId");
        Objects.requireNonNull(inputId, "inputId");
        Objects.requireNonNull(prompt, "prompt");
    }

    /**
     * Removes a prepared Product prompt when Runtime admission was rejected.
     */
    default void abandonPreparedSessionInputPrompt(SessionId sessionId, MessageId inputId) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(inputId, "inputId");
    }

    /**
     * Hosts with a transactional inbox should return the items and submitted prompts under
     * one read lock. The default preserves the prompt projection of existing custom hosts.
     */
    default java.util.List<CodeSessionInputBinding> sessionInputSnapshot(SessionId sessionId) {
        return sessionInputInbox().orElseThrow().snapshot(sessionId).stream()
                .map(item -> {
                    try {
                        var prompt = sessionInputPrompt(sessionId, item.message().id());
                        return new CodeSessionInputBinding(item, prompt.filter(CodeSessionInputPrompt::structurePreserved)
                                .map(CodeSessionInputPrompt::prompt));
                    } catch (CodeSessionInputPrompt.UnsupportedProjectionException unsupported) {
                        return new CodeSessionInputBinding(item, Optional.empty());
                    }
                }).toList();
    }

    /**
     * Looks up an accepted control, including retained terminal audit items. Hosts
     * that store the submitted prompt return it with the matching inbox revision.
     */
    default Optional<CodeSessionInputBinding> sessionInputBinding(SessionId sessionId, MessageId inputId) {
        return sessionInputInbox().flatMap(inbox -> inbox.snapshot(sessionId).stream()
            .filter(item -> item.message().id().equals(inputId))
            .findFirst()
            .map(item -> new CodeSessionInputBinding(item, Optional.empty())));
    }

    /**
     * Reads one exact editor-independent Product prompt. Generic hosts degrade
     * honestly to canonical text that fits the existing editable prompt contract.
     *
     * @throws CodeSessionInputPrompt.UnsupportedProjectionException when a retained
     *     canonical text input cannot be represented by the single-text fallback
     */
    default Optional<CodeSessionInputPrompt> sessionInputPrompt(SessionId sessionId, MessageId inputId) {
        return sessionInputBinding(sessionId, inputId).flatMap(CodeSessionInputBinding::editablePrompt);
    }

    /**
     * Atomically replaces canonical Runtime content for an editable input.
     * Product hosts override this to commit the structured prompt in the same
     * owner-private transaction as the Harness mutation.
     */
    default SessionInputMutationResult replaceSessionInput(SessionId sessionId, MessageId inputId, long expectedRevision,
            AppProtocol.ProductPromptSubmission prompt) {
        CodePromptResolution resolved = resolvePrompt(Objects.requireNonNull(prompt, "prompt"), sessionId.value());
        AgentMessage replacement = resolved.controlMessage(inputId, prompt);
        return sessionInputInbox()
            .orElseThrow(() -> new UnsupportedOperationException("This host does not support retained Session inputs"))
            .replace(sessionId, inputId, expectedRevision, replacement);
    }

    /**
     * Discards one exact editable retained input.
     */
    default SessionInputMutationResult discardSessionInput(SessionId sessionId, MessageId inputId,
            long expectedRevision) {
        return sessionInputInbox()
            .orElseThrow(() -> new UnsupportedOperationException("This host does not support retained Session inputs"))
            .discard(sessionId, inputId, expectedRevision);
    }

    /**
     * Promotes one unclaimed follow-up into the active run steering boundary.
     */
    default SessionInputMutationResult promoteSessionInput(SessionId sessionId, MessageId inputId,
            long expectedRevision) {
        return sessionInputInbox()
            .orElseThrow(() -> new UnsupportedOperationException("This host does not support retained Session inputs"))
            .promote(sessionId, inputId, expectedRevision);
    }

    /**
     * @return Product-owned user artifact ingress, when safely configured
     */
    default Optional<ProductArtifactStore> productArtifactStore() {
        return Optional.empty();
    }

    /**
     * Resolves one Product-owned structured prompt before Runtime admission.
     * Generic hosts support plain text only; Product Hosts may validate typed
     * references without changing AgentMessage or the Harness contract.
     *
     * @param submission editor-independent product prompt intent
     * @return canonical USER text and Java-issued provenance
     */
    default CodePromptResolution resolvePrompt(AppProtocol.ProductPromptSubmission submission) {
        Objects.requireNonNull(submission, "submission");
        if (!submission.attachments().isEmpty()
                || submission
                    .parts()
                    .stream()
                    .anyMatch(part -> part.kind() != AppProtocol.ProductPromptPartKind.TEXT)) {
            throw new UnsupportedOperationException(
                    "This host does not support structured prompt references or attachments");
        }
        String text = submission
            .parts()
            .stream()
            .map(AppProtocol.ProductPromptPart::text)
            .reduce("", String::concat);
        return new CodePromptResolution(text, submission.metadata());
    }

    /**
     * Resolves a Product prompt against the exact target Session scope.
     * Generic hosts retain the text-only behavior; Product Hosts may use the
     * Session identity to validate Product-owned resources.
     *
     * @param submission editor-independent product prompt intent
     * @param targetSessionId exact target Session, or empty for stateless use
     * @return canonical USER text and Java-issued provenance
     */
    default CodePromptResolution resolvePrompt(AppProtocol.ProductPromptSubmission submission, String targetSessionId) {
        Objects.requireNonNull(targetSessionId, "targetSessionId");
        return resolvePrompt(submission, targetSessionId, CodeRunIntent.NORMAL);
    }

    /**
     * Resolves a Product prompt against the exact admission intent.
     *
     * <p>Session ancestry is not a run intent: a Session created by recovery
     * returns to ordinary admission after that recovery boundary is consumed.
     * Hosts that project recovery-only context must therefore use this value,
     * not the Session's historical purpose.</p>
     */
    default CodePromptResolution resolvePrompt(AppProtocol.ProductPromptSubmission submission, String targetSessionId,
            CodeRunIntent intent) {
        Objects.requireNonNull(intent, "intent");
        return resolvePrompt(submission);
    }

    /**
     * Searches bounded open-format Agent Skill metadata.
     */
    default AppProtocol.SkillCatalogSearchResult searchAgentSkills(AppProtocol.SkillCatalogSearchParams params) {
        throw new UnsupportedOperationException("This host does not support Agent Skill discovery");
    }

    /**
     * Supplies durable approval grants bound to this Host's canonical
     * workspace. The default keeps generic hosts process-local only.
     *
     * @return one host-owned project grant store, when supported
     */
    default Optional<ProjectApprovalGrantStore> projectApprovalGrantStore() {
        return Optional.empty();
    }

    /**
     * Persists one exact approval decision before the governed Tool is
     * released. Generic hosts keep live protocol receipts only; Product Hosts
     * may fail closed when their advertised owner-private evidence cannot be
     * committed.
     */
    default void recordApprovalReceipt(CodeApprovalReceipt receipt) {
        Objects.requireNonNull(receipt, "receipt");
    }

    /**
     * Exact logical deletion and local secondary-cleanup settlement.
     *
     * <p>A deleted task is no longer addressable even when cleanup remains
     * pending. Product Hosts retain an idempotent tombstone until that cleanup
     * is proven complete.</p>
     */
    record SessionDeletionOutcome(boolean deleted, boolean cleanupPending) {}
}
