package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits;

import static io.github.ohyusu.longo.producthost.session.ProductSessionCatalogMetadata.*;
import static io.github.ohyusu.longo.producthost.session.ProductCatalogFiles.*;

import java.util.function.Function;
import java.util.stream.Collectors;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.forceDirectory;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import io.github.ohyusu.longo.producthost.context.ProductPromptDisplayProjection;
import io.github.ohyusu.longo.producthost.evidence.ProductArtifactIngressStore;
import io.github.ohyusu.longo.producthost.workspace.ProductExecutionEnvironment;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.deepseek.DeepSeekChatCompletionsModel;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.harness.session.SessionCommit;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionHead;
import io.github.ohyusu.longo.harness.session.SessionPage;
import io.github.ohyusu.longo.harness.session.SessionStore;
import io.github.ohyusu.longo.appserver.session.CodeSessionFork;
import io.github.ohyusu.longo.appserver.session.CodeSessionForkModelProfile;
import io.github.ohyusu.longo.appserver.session.CodeSessionLineage;
import io.github.ohyusu.longo.appserver.session.CodeSessionListPage;
import io.github.ohyusu.longo.appserver.session.CodeSessionListQuery;
import io.github.ohyusu.longo.appserver.session.CodeSessionCompletion;
import io.github.ohyusu.longo.appserver.session.CodeSessionContinuation;
import io.github.ohyusu.longo.appserver.session.CodeExecutionEnvironmentKind;
import io.github.ohyusu.longo.appserver.session.CodeTaskOutcome;
import io.github.ohyusu.longo.appserver.session.CodeSessionSummary;
import io.github.ohyusu.longo.appserver.session.CodeProjectSummary;
import io.github.ohyusu.longo.appserver.session.CodeProjectTaskMatch;
import io.github.ohyusu.longo.appserver.session.CodeProjectTaskSearchQuery;
import io.github.ohyusu.longo.appserver.session.CodeProjectTaskSearchResult;
import io.github.ohyusu.longo.appserver.session.CodeSessionInputOccurrence;
import io.github.ohyusu.longo.appserver.session.CodeSessionTranscriptItem;
import io.github.ohyusu.longo.appserver.session.CodeSessionTranscriptPage;
import io.github.ohyusu.longo.appserver.session.CodeSessionTranscriptToolCall;
import io.github.ohyusu.longo.appserver.task.CodeRunIntent;
import io.github.ohyusu.longo.session.file.FileSessionStore;
import io.github.ohyusu.longo.session.file.SessionStorageKey;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.text.Normalizer;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.function.BiPredicate;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Product session store using private, atomically published session packages.
 * Each package owns strict workspace/lineage metadata and one FileSessionStore
 * transcript. A fork is fully built under staging and becomes visible through
 * one atomic directory move; no partially copied branch can be opened. Directory
 * synchronization is fail closed where the filesystem exposes it. The JDK
 * default Windows provider retains atomic publication but cannot prove
 * power-loss durability for the directory entry.
 */
public final class ProductSessionStore implements SessionStore {
    private static final int MAX_CATALOG_PACKAGES = AppProtocolLimits.MAX_SESSION_CATALOG_ENTRIES;
    private static final long MAX_LIST_DATA_BYTES = 64L * 1_024 * 1_024;
    private static final String TOOL_EXCHANGE_CHECKPOINT_FILE = "tool-exchange-checkpoint.json";
    private static final String CONVERSATION_COMPACTION_FILE = "conversation-compaction.json";
    private static final int TITLE_INPUT_SCAN_ENTRIES = 32;
    private static final Pattern STORAGE_KEY = Pattern.compile("(?:u16-)?[0-9a-f]{64}");
    private final Path directory;
    private final Path catalogDirectory;
    private final Path sessionsDirectory;
    private final Path stagingDirectory;
    private final Path locksDirectory;
    private final String workspace;
    private final ProductExecutionEnvironment defaultExecutionEnvironment;
    private final ProductModelProfile defaultModelProfile;
    private final Optional<ProductArtifactIngressStore> artifactIngress;
    private final BiPredicate<SessionId, SessionEntry> requiresRecovery;

    public ProductSessionStore(Path directory, Path workspace, ProductModelProfile defaultModelProfile) {
        this(directory, workspace, defaultModelProfile, Optional.empty());
    }

    public ProductSessionStore(Path directory, Path workspace, ProductModelProfile defaultModelProfile,
            Optional<ProductArtifactIngressStore> artifactIngress) {
        this(directory, workspace, defaultModelProfile, artifactIngress, (id, tail) -> false);
    }

    public ProductSessionStore(Path directory, Path workspace, ProductModelProfile defaultModelProfile,
            Optional<ProductArtifactIngressStore> artifactIngress, BiPredicate<SessionId, SessionEntry> requiresRecovery) {
        this.requiresRecovery = Objects.requireNonNull(requiresRecovery, "requiresRecovery");
        this.artifactIngress = Objects.requireNonNull(artifactIngress, "artifactIngress");
        Objects.requireNonNull(directory, "directory");
        Objects.requireNonNull(workspace, "workspace");
        this.defaultModelProfile = Objects.requireNonNull(defaultModelProfile, "defaultModelProfile");
        try {
            this.directory = catalogDirectory(directory, "Session storage");
            this.catalogDirectory = catalogDirectory(this.directory.resolve("catalog-v" + FORMAT_VERSION), "Session package catalog");
            this.sessionsDirectory = catalogDirectory(this.catalogDirectory.resolve("sessions"), "Session packages");
            this.stagingDirectory = catalogDirectory(this.catalogDirectory.resolve("staging"), "Session package staging");
            this.locksDirectory = catalogDirectory(this.catalogDirectory.resolve("locks"), "Session package locks");
            this.workspace = workspace.toRealPath().toString();
            this.defaultExecutionEnvironment = ProductExecutionEnvironment.local(Path.of(this.workspace));
        } catch (IOException failure) {
            throw failure("session.catalog-initialize-failed", "Could not initialize the private session catalog",
                    failure);
        }
    }

    public ProductModelProfile prepare(SessionId sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        return withPackageLock(catalogLockPath(), () ->
                withPackageLock(lockPath(sessionId), () -> bindOrCreateLocked(sessionId).modelProfile()));
    }

    public ProductModelProfile prepare(SessionId sessionId, ProductModelProfile selectedProfile) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(selectedProfile, "selectedProfile");
        return withPackageLock(catalogLockPath(), () ->
                withPackageLock(lockPath(sessionId), () -> selectOrCreateModelProfileLocked(sessionId, selectedProfile)));
    }

    public ProductModelProfile bindExecutionEnvironment(SessionId sessionId, ProductExecutionEnvironment environment) {
        Objects.requireNonNull(sessionId, "sessionId");
        ProductExecutionEnvironment exact = Objects.requireNonNull(environment, "environment");
        if (exact.kind() != ProductExecutionEnvironment.Kind.WORKTREE) {
            throw new IllegalArgumentException("Only managed worktrees require an explicit Session binding");
        }
        return withPackageLock(catalogLockPath(), () -> withPackageLock(lockPath(sessionId), () -> {
            Path path = packagePath(sessionId);
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                CatalogMetadata current = validateBinding(sessionId, readMetadata(path));
                if (!current.executionEnvironment().equals(exact)) {
                    throw new IllegalStateException("Session execution environment is immutable");
                }
                return current.modelProfile();
            }
            return bindOrCreateLocked(sessionId, defaultModelProfile, exact).modelProfile();
        }));
    }

    public ProductExecutionEnvironment executionEnvironment(SessionId sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        return withPackageLock(lockPath(sessionId), () -> bindExisting(sessionId).executionEnvironment());
    }

    public Optional<ProductExecutionEnvironment> executionEnvironmentIfPresent(SessionId sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        return withPackageLock(lockPath(sessionId), () -> {
            Path path = packagePath(sessionId);
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                return Optional.empty();
            }
            requireActive(path);
            return Optional.of(bindExisting(sessionId).executionEnvironment());
        });
    }

    /** Reads the original package binding for deletion, including archived tasks. */
    public Optional<ProductExecutionEnvironment> deletionEnvironment(SessionId sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        return withPackageLock(lockPath(sessionId), () -> {
            Path path = packagePath(sessionId);
            return Files.exists(path, LinkOption.NOFOLLOW_LINKS)
                    ? Optional.of(validateBinding(sessionId, readMetadata(path)).executionEnvironment())
                    : Optional.empty();
        });
    }

    private ProductModelProfile selectOrCreateModelProfileLocked(SessionId sessionId,
            ProductModelProfile selectedProfile) {
        Path path = packagePath(sessionId);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return bindOrCreateLocked(sessionId, selectedProfile).modelProfile();
        }
        requireActive(path);
        CatalogMetadata current = validateBinding(sessionId, readMetadata(path));
        requireRunAdmission(sessionId, current, CodeRunIntent.NORMAL);
        if (current.modelProfile().equals(selectedProfile)) {
            return current.modelProfile();
        }
        // The checkpoint is a derived, Provider/model-specific cache. Clear it
        // before publishing a new profile so a failed metadata write can only
        // cost cache reuse, never attach stale Provider state to the new model.
        clearToolExchangeCheckpoint(path);
        CatalogMetadata updated = new CatalogMetadata(current.formatVersion(), current.sessionId(), current.workspace(),
                current.createdAt(), selectedProfile, current.creationModelProfile(), current.executionEnvironment(),
                current.sessionPurpose(),
                current.modelProfileOrigin(), current.versionOrigin(), current.forkedFromSessionId(),
                current.forkedFromVersion());
        writeMetadata(path, updated);
        return selectedProfile;
    }

    public Optional<ProductToolExchangeCheckpointState> toolExchangeCheckpoint(SessionId sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        return withPackageLock(lockPath(sessionId), () -> {
            bindExisting(sessionId);
            Path path = packagePath(sessionId);
            // Archival fences new run admission, not an already admitted run's
            // journal or derived context checkpoint settlement.
            return readToolExchangeCheckpoint(path);
        });
    }

    public boolean compareAndSetToolExchangeCheckpoint(SessionId sessionId, long expectedRevision,
            ProductToolExchangeCheckpointState next) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(next, "next");
        if (expectedRevision < 0 || next.revision() != expectedRevision + 1) {
            throw new IllegalArgumentException("Checkpoint revision must advance by exactly one");
        }
        return withPackageLock(lockPath(sessionId), () -> {
            bindExisting(sessionId);
            Path path = packagePath(sessionId);
            long currentRevision =
                    readToolExchangeCheckpoint(path).map(ProductToolExchangeCheckpointState::revision).orElse(0L);
            if (currentRevision != expectedRevision) {
                return false;
            }
            writeToolExchangeCheckpoint(path, next);
            return true;
        });
    }

    public Optional<ProductConversationCompactionState> conversationCompaction(SessionId sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        return withPackageLock(lockPath(sessionId), () -> {
            bindExisting(sessionId);
            Path path = packagePath(sessionId);
            return readConversationCompaction(path);
        });
    }

    public boolean compareAndSetConversationCompaction(SessionId sessionId, long expectedRevision,
            ProductConversationCompactionState next) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(next, "next");
        if (expectedRevision < 0 || next.revision() != expectedRevision + 1) {
            throw new IllegalArgumentException("Compaction revision must advance by exactly one");
        }
        return withPackageLock(lockPath(sessionId), () -> {
            bindExisting(sessionId);
            Path path = packagePath(sessionId);
            long currentRevision =
                    readConversationCompaction(path).map(ProductConversationCompactionState::revision).orElse(0L);
            if (currentRevision != expectedRevision) {
                return false;
            }
            writeConversationCompaction(path, next);
            return true;
        });
    }

    public ProductModelProfile modelProfileForOpen(SessionId sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        return withPackageLock(lockPath(sessionId), () -> {
            Path path = packagePath(sessionId);
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                requireActive(path);
                return bindExisting(sessionId).modelProfile();
            }
            return defaultModelProfile;
        });
    }

    public boolean containsActive(SessionId sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        return withPackageLock(lockPath(sessionId), () -> {
            Path path = packagePath(sessionId);
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            requireActive(path);
            bindExisting(sessionId);
            return true;
        });
    }

    public ProductSessionRunBinding runBindingForOpen(SessionId sessionId, CodeRunIntent intent) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(intent, "intent");
        return withPackageLock(lockPath(sessionId), () -> {
            Path path = packagePath(sessionId);
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                if (intent != CodeRunIntent.NORMAL) {
                    throw new IllegalStateException("Recovery admission requires an existing Session");
                }
                return new ProductSessionRunBinding(defaultModelProfile, defaultExecutionEnvironment);
            }
            CatalogMetadata metadata = bindExisting(sessionId);
            requireActive(path);
            requireRunAdmission(sessionId, metadata, intent);
            return new ProductSessionRunBinding(metadata.modelProfile(), metadata.executionEnvironment());
        });
    }

    public ProductModelProfile prepareForRun(SessionId sessionId, CodeRunIntent intent) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(intent, "intent");
        return withPackageLock(catalogLockPath(), () -> withPackageLock(lockPath(sessionId), () -> {
            CatalogMetadata metadata =
                    intent == CodeRunIntent.NORMAL ? bindOrCreateLocked(sessionId) : bindExisting(sessionId);
            requireActive(packagePath(sessionId));
            requireRunAdmission(sessionId, metadata, intent);
            return metadata.modelProfile();
        }));
    }

    private void requireRunAdmission(SessionId sessionId, CatalogMetadata metadata, CodeRunIntent intent) {
        SessionPage page = join(store(sessionId).page(SessionCursor.start(sessionId), 1));
        if (page.head().version() == 0) {
            if (intent != CodeRunIntent.NORMAL) {
                throw new IllegalStateException("Recovery admission requires committed source history");
            }
            return;
        }
        CodeSessionCompletion state = completion(sessionId, metadata, page, true);
        if (state == CodeSessionCompletion.COMPLETED) {
            if (intent == CodeRunIntent.RECOVERY) {
                throw new IllegalStateException("A completed Session must use normal admission");
            }
            return;
        }
        if (intent != CodeRunIntent.RECOVERY) {
            throw new IllegalStateException(
                    "An incomplete Session cannot be continued directly; create a recovery branch");
        }
        if (metadata.sessionPurpose() != SessionPurpose.RECOVERY) {
            throw new IllegalStateException("Recovery admission requires a Host-issued recovery branch");
        }
        if (page.head().version() != metadata.forkedFromVersion()) {
            throw new IllegalStateException("This recovery branch was already consumed; create a new recovery branch");
        }
    }

    public Optional<ProductWorkspaceOccupancy.Admission> retainedWorkspaceAdmission(Path executionWorkspace) {
        try {
            return ProductWorkspaceOccupancy.read(ProductWorkspaceOccupancy.lockPath(executionWorkspace));
        } catch (IOException failure) {
            throw failure("session.workspace-admission-unavailable", "Could not read retained workspace admission",
                    failure);
        }
    }

    public CodeSessionFork fork(SessionId sourceSessionId, SessionId targetSessionId) {
        return fork(sourceSessionId, targetSessionId, -1, CodeSessionForkModelProfile.INHERIT);
    }

    public CodeSessionFork fork(SessionId sourceSessionId, SessionId targetSessionId,
            CodeSessionForkModelProfile profile) {
        return fork(sourceSessionId, targetSessionId, -1, profile, SessionPurpose.BRANCH);
    }

    public CodeSessionFork fork(SessionId sourceSessionId, SessionId targetSessionId, long requestedSourceVersion,
            CodeSessionForkModelProfile profile) {
        return fork(sourceSessionId, targetSessionId, requestedSourceVersion, profile, SessionPurpose.BRANCH);
    }

    public CodeSessionFork recover(SessionId sourceSessionId, SessionId targetSessionId,
            CodeSessionForkModelProfile profile) {
        return fork(sourceSessionId, targetSessionId, -1, profile, SessionPurpose.RECOVERY);
    }

    /**
     * Validates one branch grant against the atomically published Session package, without requiring its source online.
     */
    public boolean matchesArtifactBranch(String sessionId, String identity) {
        SessionId target = SessionId.of(sessionId);
        Path path = packagePath(target);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        CatalogMetadata metadata = validateBinding(target, readMetadata(path));
        if (metadata.sessionPurpose() == SessionPurpose.ROOT) {
            return false;
        }
        CodeSessionFork branch = new CodeSessionFork(SessionId.of(metadata.forkedFromSessionId()), target,
                metadata.forkedFromVersion(), metadata.creationModelProfile().providerId(), metadata.creationModelProfile().model(),
                metadata.creationModelProfile().reasoningEffort(), metadata.creationModelProfile().maxOutputTokens(),
                Instant.parse(metadata.createdAt()));
        return ProductArtifactIngressStore.branchIdentity(branch).equals(identity);
    }

    public Optional<SessionId> recoverySource(SessionId sessionId) {
        SessionId exact = Objects.requireNonNull(sessionId, "sessionId");
        return withPackageLock(lockPath(exact), () -> {
            CatalogMetadata metadata = bindExisting(exact);
            if (metadata.sessionPurpose() != SessionPurpose.RECOVERY) {
                return Optional.empty();
            }
            String source = metadata.forkedFromSessionId();
            if (source == null || source.isBlank()) {
                throw failure("session.recovery-lineage-invalid", "Recovery branch is missing its exact source Session");
            }
            return Optional.of(SessionId.of(source));
        });
    }

    /**
     * Returns the recovery parent when the target package already exists.
     */
    public Optional<SessionId> recoverySourceIfPresent(SessionId sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        if (!Files.exists(packagePath(sessionId), LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        return recoverySource(sessionId);
    }

    private CodeSessionFork fork(SessionId sourceSessionId, SessionId targetSessionId, long requestedSourceVersion,
            CodeSessionForkModelProfile profile, SessionPurpose purpose) {
        Objects.requireNonNull(sourceSessionId, "sourceSessionId");
        Objects.requireNonNull(targetSessionId, "targetSessionId");
        Objects.requireNonNull(profile, "profile");
        Objects.requireNonNull(purpose, "purpose");
        if (purpose == SessionPurpose.ROOT) {
            throw new IllegalArgumentException("A fork cannot be a root Session");
        }
        if (requestedSourceVersion != -1 && (requestedSourceVersion < 1 || requestedSourceVersion > MAX_FORK_ENTRIES)) {
            throw new IllegalArgumentException("Historical source version is outside the bounded fork range");
        }
        if (sourceSessionId.equals(targetSessionId)) {
            throw new IllegalArgumentException("source and target sessions must differ");
        }
        return withPackageLock(catalogLockPath(), () -> withPackageLock(lockPath(targetSessionId), () -> {
            CatalogMetadata source = bindExisting(sourceSessionId);
            Optional<CodeSessionFork> existing =
                    existingFork(source, targetSessionId, requestedSourceVersion, profile, purpose);
            if (existing.isPresent()) {
                return existing.orElseThrow();
            }
            requireNoPendingTaskDeletion(targetSessionId);
            requireCatalogCapacity();
            ProductModelProfile targetModelProfile = switch (profile) {
                case INHERIT -> source.modelProfile();
                case CURRENT -> defaultModelProfile;
            };
            FileSessionStore sourceStore = store(sourceSessionId);
            SessionPage snapshot = join(sourceStore.page(SessionCursor.start(sourceSessionId), MAX_FORK_ENTRIES));
            if (snapshot.head().version() < 1) {
                throw new IllegalArgumentException("Source session has no committed history");
            }
            if (requestedSourceVersion == -1 && snapshot.nextCursor().isPresent()) {
                throw failure("session.fork-entry-limit", "Source session exceeds the bounded fork entry count");
            }
            long sourceVersion = requestedSourceVersion == -1 ? snapshot.head().version() : requestedSourceVersion;
            if (sourceVersion > snapshot.head().version() || sourceVersion > snapshot.entries().size()) {
                throw failure("session.fork-version-unavailable", "Requested historical source version does not exist");
            }
            List<SessionEntry> selectedEntries =
                    journalEntries(snapshot.entries().subList(0, Math.toIntExact(sourceVersion)));
            SessionEntry selectedTail = selectedEntries.get(selectedEntries.size() - 1);
            boolean completed = completedBoundary(sourceSessionId, source, selectedTail, true);
            if (purpose == SessionPurpose.RECOVERY) {
                if (completed) {
                    throw new IllegalStateException("Recovery requires an incomplete committed Session tip");
                }
                // A recovery consumes the sole delivery checkpoint of this exact tip. Retries for
                // the same target returned above. Enforce ownership under the catalog lock.
                List<Candidate> catalog;
                try {
                    catalog = candidates();
                } catch (IOException failed) {
                    throw failure("session.recovery-catalog-unavailable", "Cannot verify recovery ownership", failed);
                }
                if (catalog.stream().map(Candidate::metadata)
                        .anyMatch(branch -> branch.sessionPurpose() == SessionPurpose.RECOVERY
                                && branch.forkedFromSessionId().equals(source.sessionId())
                                && branch.forkedFromVersion() == sourceVersion)) {
                    throw new IllegalStateException("This Session tip already has a recovery target");
                }
            } else if (requestedSourceVersion == -1 && !completed) {
                throw new IllegalStateException(
                        "An incomplete latest Session tip cannot be forked normally; use session/recover");
            } else if (!completed) {
                throw failure("session.fork-version-not-turn-boundary",
                        "Historical forks require a completed visible assistant version");
            }
            Instant createdAt = Instant.now();
            CatalogMetadata target = new CatalogMetadata(FORMAT_VERSION, targetSessionId.value(), workspace,
                    createdAt.toString(), targetModelProfile, targetModelProfile, source.executionEnvironment(), purpose,
                    ModelProfileOrigin.valueOf(profile.name()),
                    requestedSourceVersion == -1 ? VersionOrigin.LATEST : VersionOrigin.HISTORICAL, source.sessionId(),
                    sourceVersion);
            CodeSessionFork branch = new CodeSessionFork(sourceSessionId, targetSessionId, sourceVersion,
                    targetModelProfile.providerId(), targetModelProfile.model(), targetModelProfile.reasoningEffort(),
                    targetModelProfile.maxOutputTokens(), createdAt);
            Path staged = createStagingPackage(targetSessionId);
            try {
                writeMetadata(staged, target);
                if (purpose == SessionPurpose.RECOVERY) {
                    var title = readTitle(packagePath(sourceSessionId));
                    if (title.isPresent()) {
                        writeTitle(staged, title.orElseThrow());
                    }
                }
                SessionCommit commit = join(new FileSessionStore(staged).append(targetSessionId, 0, selectedEntries));
                if (commit.head().version() != sourceVersion) {
                    throw new IllegalStateException("Fork snapshot version changed while staging");
                }
                artifactIngress.ifPresent(artifacts -> artifacts.inheritSessionArtifacts(branch,
                        selectedEntries.stream().map(SessionEntry::message).toList()));
                publish(staged, packagePath(targetSessionId), sessionsDirectory, stagingDirectory);
                staged = null;
                return branch;
            } finally {
                try {
                    if (staged != null && !Files.exists(packagePath(targetSessionId), LinkOption.NOFOLLOW_LINKS)) {
                        artifactIngress.ifPresent(artifacts -> artifacts.deleteSessionAuthorization(targetSessionId.value()));
                    }
                } finally {
                    cleanupStaging(staged);
                }
            }
        }));
    }

    public Optional<CodeSessionTranscriptPage> transcript(SessionId sessionId, long snapshotVersion, long beforeSequence,
            int maxItems) {
        Objects.requireNonNull(sessionId, "sessionId");
        if (snapshotVersion < -1 || snapshotVersion == Long.MAX_VALUE) {
            throw new IllegalArgumentException("snapshotVersion must be -1 or a bounded version");
        }
        if ((snapshotVersion == -1 && beforeSequence != 0)
                || (snapshotVersion >= 0 && (beforeSequence < 1 || beforeSequence > snapshotVersion + 1))) {
            throw new IllegalArgumentException("beforeSequence is outside the requested snapshot");
        }
        if (maxItems < 1 || maxItems > AppProtocolLimits.MAX_SESSION_TRANSCRIPT_ITEMS) {
            throw new IllegalArgumentException("maxItems must be in [1, 512]");
        }
        Path path = packagePath(sessionId);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        validateBinding(sessionId, readMetadata(path));
        SessionCursor cursor =
                snapshotVersion == -1
                ? SessionCursor.start(sessionId)
                : new SessionCursor(sessionId, snapshotVersion, 1);
        SessionPage snapshot = join(store(sessionId).page(cursor, MAX_FORK_ENTRIES));
        if (snapshot.nextCursor().isPresent()) {
            throw failure("session.transcript-entry-limit", "Session exceeds the bounded transcript entry count");
        }
        long resolvedBefore = snapshotVersion == -1 ? Math.addExact(snapshot.head().version(), 1) : beforeSequence;
        List<CodeSessionTranscriptItem> newestFirst = new ArrayList<>();
        int contentBytes = 0;
        int toolCalls = 0;
        boolean hasMore = false;
        List<SessionEntry> entries = snapshot.entries();
        for (int index = entries.size() - 1; index >= 0; index--) {
            SessionEntry entry = entries.get(index);
            if (entry.sequence() >= resolvedBefore) {
                continue;
            }
            Optional<CodeSessionTranscriptItem> projected = ProductSessionTranscriptProjection.item(entry);
            if (projected.isEmpty()) {
                continue;
            }
            CodeSessionTranscriptItem item = projected.orElseThrow();
            int itemBytes = item.content().getBytes(StandardCharsets.UTF_8).length;
            for (CodeSessionTranscriptToolCall call : item.toolCalls()) {
                itemBytes = Math.addExact(itemBytes, call.argumentsJson().getBytes(StandardCharsets.UTF_8).length);
            }
            if (newestFirst.size() >= maxItems
                    || contentBytes + itemBytes > AppProtocolLimits.MAX_SESSION_TRANSCRIPT_PAGE_BYTES
                    || toolCalls + item.toolCalls().size() > AppProtocolLimits.MAX_SESSION_TRANSCRIPT_TOOL_CALLS_PER_PAGE) {
                hasMore = true;
                break;
            }
            newestFirst.add(item);
            contentBytes += itemBytes;
            toolCalls += item.toolCalls().size();
        }
        long nextBeforeSequence = hasMore ? newestFirst.get(newestFirst.size() - 1).sequence() : 0;
        Collections.reverse(newestFirst);
        return Optional.of(
                new CodeSessionTranscriptPage(sessionId, snapshot.head().version(), resolvedBefore, newestFirst, hasMore,
                        nextBeforeSequence));
    }

    public Optional<CodeSessionInputOccurrence> committedInput(SessionId sessionId, MessageId messageId) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(messageId, "messageId");
        Path path = packagePath(sessionId);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        validateBinding(sessionId, readMetadata(path));
        SessionPage snapshot = join(store(sessionId).page(SessionCursor.start(sessionId), MAX_FORK_ENTRIES));
        if (snapshot.nextCursor().isPresent()) {
            throw failure("session.input-reconciliation-entry-limit",
                    "Session exceeds the bounded input-reconciliation entry count");
        }
        CodeSessionInputOccurrence found = null;
        for (SessionEntry entry : snapshot.entries()) {
            if (!entry.message().id().equals(messageId)) {
                continue;
            }
            if (entry.message().role() != MessageRole.USER || found != null) {
                throw failure("session.input-identity-conflict",
                        "Session message identity is not one unique USER occurrence");
            }
            found = new CodeSessionInputOccurrence(entry.runId(), entry.message());
        }
        return Optional.ofNullable(found);
    }

    /**
     * Resolves the one immutable USER input that causally started a retained
     * run. Unlike the display transcript, this preserves Product metadata used
     * to reconstruct terminal evidence after a hard Host exit.
     */
    public Optional<CodeSessionInputOccurrence> committedRunInput(SessionId sessionId, RunId runId) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(runId, "runId");
        Path path = packagePath(sessionId);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        validateBinding(sessionId, readMetadata(path));
        SessionPage snapshot = join(store(sessionId).page(SessionCursor.start(sessionId), MAX_FORK_ENTRIES));
        if (snapshot.nextCursor().isPresent()) {
            throw failure("session.run-input-reconciliation-entry-limit",
                    "Session exceeds the bounded Run input reconciliation entry count");
        }
        CodeSessionInputOccurrence found = null;
        for (SessionEntry entry : snapshot.entries()) {
            if (!entry.runId().equals(runId)) {
                continue;
            }
            if (found == null && entry.message().role() != MessageRole.USER) {
                throw failure("session.run-input-identity-conflict",
                        "Session Run identity does not start with one USER occurrence");
            }
            if (found == null) {
                found = new CodeSessionInputOccurrence(entry.runId(), entry.message());
            }
        }
        return Optional.ofNullable(found);
    }

    public List<CodeSessionSummary> sessions(int limit) {
        return sessionPage(new CodeSessionListQuery(limit, false, "")).sessions();
    }

    public List<CodeSessionSummary> sessions(int limit, boolean archived) {
        return sessionPage(new CodeSessionListQuery(limit, archived, "")).sessions();
    }

    public CodeSessionListPage sessionPage(CodeSessionListQuery query) {
        Objects.requireNonNull(query, "query");
        try {
            List<Candidate> candidates = taskHeads(candidates())
                .stream()
                .filter(candidate -> isArchived(packagePath(SessionId.of(candidate.metadata().sessionId()))) == query.archived())
                .collect(Collectors.toCollection(ArrayList::new));
            candidates.sort(Comparator
                .comparing(Candidate::updatedAt)
                .reversed()
                .thenComparing(value -> value.metadata().sessionId()));
            int start = 0;
            if (!query.cursor().isEmpty()) {
                SessionListCursor cursor = decodeSessionListCursor(query.cursor());
                int located = -1;
                for (int index = 0; index < candidates.size(); index++) {
                    Candidate candidate = candidates.get(index);
                    if (candidate.updatedAt().equals(cursor.updatedAt())
                            && storageKey(SessionId.of(candidate.metadata().sessionId())).equals(cursor.storageKey())) {
                        located = index;
                        break;
                    }
                }
                if (located < 0) {
                    throw failure("session.catalog-cursor-stale",
                            "Session directory cursor no longer identifies this collection");
                }
                start = located + 1;
            }
            int end = Math.min(candidates.size(), start + query.limit());
            List<Candidate> pageCandidates = candidates.subList(start, end);
            long admittedBytes = 0;
            List<CodeSessionSummary> summaries = new ArrayList<>();
            for (Candidate candidate : pageCandidates) {
                admittedBytes = Math.addExact(admittedBytes, candidate.dataBytes());
                if (admittedBytes > MAX_LIST_DATA_BYTES) {
                    throw failure("session.catalog-list-byte-limit",
                            "Recent sessions exceed the bounded list-read budget");
                }
                CatalogMetadata metadata = candidate.metadata();
                SessionId id = SessionId.of(metadata.sessionId());
                SessionPage page = join(store(id).page(SessionCursor.start(id), 1));
                if (page.head().version() < 1) {
                    continue;
                }
                String title = taskTitle(metadata).map(TitleMetadata::title).orElseGet(() -> firstUserTitle(page.entries()));
                if (title.isBlank()) {
                    throw failure("session.catalog-title-missing", "Committed session has no initial user title");
                }
                BasicFileAttributes data = regularAttributes(dataPath(id), "Session data path");
                CodeSessionCompletion completion = completion(id, metadata, page, false);
                summaries.add(
                        new CodeSessionSummary(id, title, data.lastModifiedTime().toInstant(), page.head().version(),
                                metadata.modelProfile().providerId(), metadata.modelProfile().model(),
                                metadata.modelProfile().reasoningEffort(), metadata.modelProfile().maxOutputTokens(),
                                completion, continuation(metadata, completion, page.head().version()),
                                metadata.forkedFromSessionId().isEmpty() ? Optional.empty() : Optional.of(SessionId.of(metadata.forkedFromSessionId())),
                                metadata.forkedFromVersion(), CodeTaskOutcome.UNAVAILABLE,
                                CodeExecutionEnvironmentKind.valueOf(metadata.executionEnvironment().kind().name())));
            }
            summaries.sort(Comparator
                .comparing(CodeSessionSummary::updatedAt)
                .reversed()
                .thenComparing(value -> value.sessionId().value()));
            String nextCursor = end < candidates.size() && !summaries.isEmpty()
                    ? encodeSessionListCursor(summaries.get(summaries.size() - 1))
                    : "";
            return new CodeSessionListPage(summaries, nextCursor, candidates.size());
        } catch (ArithmeticException overflow) {
            throw failure("session.catalog-list-byte-limit", "Recent sessions exceed the bounded list-read budget",
                    overflow);
        } catch (IOException failure) {
            throw failure("session.catalog-list-failed", "Could not read the session catalog", failure);
        }
    }

    private static String encodeSessionListCursor(CodeSessionSummary summary) {
        String payload = summary.updatedAt() + "\n" + storageKey(summary.sessionId());
        return Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
    }

    private static SessionListCursor decodeSessionListCursor(String encoded) {
        try {
            byte[] bytes = Base64.getUrlDecoder().decode(encoded);
            if (bytes.length == 0 || bytes.length > 384) {
                throw new IllegalArgumentException("cursor payload must be bounded");
            }
            String payload = new String(bytes, StandardCharsets.UTF_8);
            int separator = payload.indexOf('\n');
            if (separator <= 0 || separator != payload.lastIndexOf('\n')) {
                throw new IllegalArgumentException("cursor payload must contain one boundary");
            }
            Instant updatedAt = Instant.parse(payload.substring(0, separator));
            String key = payload.substring(separator + 1);
            if (!STORAGE_KEY.matcher(key).matches()) {
                throw new IllegalArgumentException("cursor must identify an exact Session storage key");
            }
            return new SessionListCursor(updatedAt, key);
        } catch (IllegalArgumentException invalid) {
            throw failure("session.catalog-cursor-invalid", "Session directory cursor is invalid", invalid);
        }
    }

    /**
     * Returns a bounded local project/task directory without opening another
     * workspace or granting any cross-project execution authority. Project
     * identity is the canonical workspace already sealed into Session
     * metadata; no second project database is introduced.
     */
    public List<CodeProjectSummary> projects(int projectLimit, int sessionLimit) {
        if (projectLimit < 1 || projectLimit > AppProtocolLimits.MAX_PROJECT_LIST_ENTRIES) {
            throw new IllegalArgumentException("projectLimit must be in [1, 32]");
        }
        if (sessionLimit < 1 || sessionLimit > AppProtocolLimits.MAX_PROJECT_SESSION_ENTRIES) {
            throw new IllegalArgumentException("sessionLimit must be in [1, 12]");
        }
        try {
            Map<String, List<Candidate>> candidatesByWorkspace = new LinkedHashMap<>();
            for (Candidate candidate : taskHeads(allCandidates())) {
                if (!workspaceAvailable(candidate.metadata().workspace())) {
                    continue;
                }
                SessionId id = SessionId.of(candidate.metadata().sessionId());
                if (isArchived(packagePath(id))) {
                    continue;
                }
                candidatesByWorkspace
                    .computeIfAbsent(candidate.metadata().workspace(), ignored -> new ArrayList<>())
                    .add(candidate);
            }
            candidatesByWorkspace.computeIfAbsent(workspace, ignored -> new ArrayList<>());
            List<Map.Entry<String, List<Candidate>>> projects = new ArrayList<>(candidatesByWorkspace.entrySet());
            projects.forEach(entry -> entry
                .getValue()
                .sort(Comparator
                    .comparing(Candidate::updatedAt)
                    .reversed()
                    .thenComparing(value -> value.metadata().sessionId())));
            projects.sort(Comparator
                .<Map.Entry<String, List<Candidate>>>comparingInt(entry -> entry.getKey().equals(workspace) ? 0 : 1)
                .thenComparing(entry -> entry.getValue().isEmpty() ? Instant.EPOCH : entry
                            .getValue()
                            .get(0)
                            .updatedAt(), Comparator.reverseOrder())
                .thenComparing(Map.Entry::getKey));
            if (projects.size() > projectLimit) {
                projects = new ArrayList<>(projects.subList(0, projectLimit));
            }
            long admittedBytes = 0;
            List<CodeProjectSummary> result = new ArrayList<>(projects.size());
            for (Map.Entry<String, List<Candidate>> project : projects) {
                List<Candidate> candidates = project.getValue();
                int admitted = Math.min(candidates.size(), sessionLimit);
                List<CodeSessionSummary> summaries = new ArrayList<>(admitted);
                for (int index = 0; index < admitted; index++) {
                    Candidate candidate = candidates.get(index);
                    admittedBytes = Math.addExact(admittedBytes, candidate.dataBytes());
                    if (admittedBytes > MAX_LIST_DATA_BYTES) {
                        throw failure("session.project-list-byte-limit",
                                "Project task directory exceeds the bounded list-read budget");
                    }
                    summaries.add(summary(candidate));
                }
                Instant updatedAt = candidates.isEmpty() ? Instant.EPOCH : candidates.get(0).updatedAt();
                result.add(
                        new CodeProjectSummary(project.getKey(), CodeProjectSummary.workspaceName(project.getKey()),
                                updatedAt, summaries));
            }
            return List.copyOf(result);
        } catch (ArithmeticException overflow) {
            throw failure("session.project-list-byte-limit",
                    "Project task directory exceeds the bounded list-read budget", overflow);
        } catch (IOException failure) {
            throw failure("session.project-list-failed", "Could not read the project task directory", failure);
        }
    }

    /**
     * Searches sealed task metadata across local projects without opening a
     * task or granting access to another workspace.
     */
    public CodeProjectTaskSearchResult searchProjectTasks(CodeProjectTaskSearchQuery query) {
        Objects.requireNonNull(query, "query");
        try {
            List<Candidate> candidates = taskHeads(candidates(query.workspacePath()))
                .stream()
                .filter(candidate -> workspaceAvailable(candidate.metadata().workspace()))
                .filter(candidate -> isArchived(packagePath(SessionId.of(candidate.metadata().sessionId()))) == query.archived())
                .sorted(Comparator
                    .comparing(Candidate::updatedAt)
                    .reversed()
                    .thenComparing(value -> value.metadata().sessionId()))
                .toList();
            List<CodeProjectTaskMatch> matches = new ArrayList<>();
            int totalMatches = 0;
            long admittedBytes = 0;
            for (Candidate candidate : candidates) {
                CatalogMetadata metadata = candidate.metadata();
                String title = searchableTitle(candidate);
                if (!matchesProjectTask(query.query(), metadata, title)) {
                    continue;
                }
                totalMatches = Math.addExact(totalMatches, 1);
                if (matches.size() >= query.limit()) {
                    continue;
                }
                admittedBytes = Math.addExact(admittedBytes, candidate.dataBytes());
                if (admittedBytes > MAX_LIST_DATA_BYTES) {
                    throw failure("session.project-search-byte-limit",
                            "Project task search exceeds the bounded result-read budget");
                }
                String workspacePath = metadata.workspace();
                matches.add(
                        new CodeProjectTaskMatch(workspacePath, CodeProjectSummary.workspaceName(workspacePath),
                                summary(candidate)));
            }
            return new CodeProjectTaskSearchResult(matches, totalMatches, totalMatches > matches.size());
        } catch (ArithmeticException overflow) {
            throw failure("session.project-search-limit", "Project task search exceeds its bounded result", overflow);
        } catch (IOException failure) {
            throw failure("session.project-search-failed", "Could not search the project task directory", failure);
        }
    }

    private static boolean workspaceAvailable(String workspacePath) {
        try {
            return Files.isDirectory(Path.of(workspacePath), LinkOption.NOFOLLOW_LINKS);
        } catch (InvalidPathException | SecurityException invalid) {
            return false;
        }
    }

    private String searchableTitle(Candidate candidate) {
        SessionId sessionId = SessionId.of(candidate.metadata().sessionId());
        Optional<TitleMetadata> retained = taskTitle(candidate.metadata());
        if (retained.isPresent()) {
            return retained.orElseThrow().title();
        }
        SessionPage page = join(store(sessionId).page(SessionCursor.start(sessionId), 1));
        if (page.head().version() < 1) {
            throw failure("session.catalog-empty-package", "Published Session package has no committed history");
        }
        String title = firstUserTitle(page.entries());
        if (title.isBlank()) {
            throw failure("session.catalog-title-missing", "Committed Session has no initial user title");
        }
        return title;
    }

    private static boolean matchesProjectTask(String query, CatalogMetadata metadata, String title) {
        return Stream
            .of(title, metadata.workspace(), CodeProjectSummary.workspaceName(metadata.workspace()),
                    metadata.sessionId(), metadata.modelProfile().providerId(), metadata.modelProfile().model(),
                    metadata.modelProfile().reasoningEffort())
            .map(ProductSessionStore::searchText)
            .anyMatch(value -> value.contains(query));
    }

    private static String searchText(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    public Optional<CodeSessionSummary> rename(SessionId sessionId, String title) {
        Objects.requireNonNull(sessionId, "sessionId");
        String accepted = ProductSessionTitle.user(title);
        return withPackageLock(lockPath(sessionId), () -> {
            Path path = packagePath(sessionId);
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                return Optional.empty();
            }
            CatalogMetadata metadata = validateBinding(sessionId, readMetadata(path));
            SessionPage page = join(store(sessionId).page(SessionCursor.start(sessionId), 1));
            if (page.head().version() < 1) {
                throw failure("session.rename-empty", "A Session must have committed history before it can be renamed");
            }
            writeTitle(path,
                    new TitleMetadata(TITLE_FORMAT_VERSION, accepted, TitleSource.USER, Instant.now().toString()));
            try {
                BasicFileAttributes data = regularAttributes(dataPath(sessionId), "Session data path");
                return Optional.of(summary(new Candidate(metadata, data.lastModifiedTime().toInstant(), data.size())));
            } catch (IOException failure) {
                throw failure("session.rename-summary-failed", "Could not read the renamed Session summary", failure);
            }
        });
    }

    /**
     * Returns the first genuine user-authored task description only while a
     * Session still uses its deterministic provisional title.
     */
    public Optional<TitleGenerationSeed> titleGenerationSeed(SessionId sessionId) {
        return titleGenerationSeed(sessionId, null);
    }

    /**
     * Resolves the first title input from committed history, or from the exact
     * routed USER request while its asynchronous journal commit is still in
     * flight. This removes timing guesses from title generation without
     * weakening the final compare-and-set.
     */
    Optional<TitleGenerationSeed> titleGenerationSeed(SessionId sessionId, AgentMessage routedUserMessage) {
        Objects.requireNonNull(sessionId, "sessionId");
        return withPackageLock(lockPath(sessionId), () -> {
            Path path = packagePath(sessionId);
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)
                    || taskTitle(validateBinding(sessionId, readMetadata(path))).isPresent()) {
                return Optional.empty();
            }
            SessionPage page = join(store(sessionId).page(SessionCursor.start(sessionId), TITLE_INPUT_SCAN_ENTRIES));
            for (SessionEntry entry : page.entries()) {
                AgentMessage message = entry.message();
                if (message.role() != MessageRole.USER
                        || ProductSessionTranscriptProjection.automaticRecoveryControl(message)) {
                    continue;
                }
                String input = userAuthoredTitleInput(message);
                if (input.isBlank()) {
                    return Optional.empty();
                }
                String provisional = ProductSessionTitle.fallback(input);
                return provisional.isBlank()
                        ? Optional.empty()
                        : Optional.of(new TitleGenerationSeed(provisional, input));
            }
            if (routedUserMessage == null || routedUserMessage.role() != MessageRole.USER
                    || ProductSessionTranscriptProjection.automaticRecoveryControl(routedUserMessage)) {
                return Optional.empty();
            }
            String input = userAuthoredTitleInput(routedUserMessage);
            if (input.isBlank()) {
                return Optional.empty();
            }
            String provisional = ProductSessionTitle.fallback(input);
            return provisional.isBlank() ? Optional.empty() : Optional.of(new TitleGenerationSeed(provisional, input));
        });
    }

    /**
     * Publishes a derived title only if no user or earlier generator changed
     * the provisional title while the model call was in flight.
     */
    public boolean compareAndSetGeneratedTitle(SessionId sessionId, String expectedProvisionalTitle,
            String generatedTitle) {
        Objects.requireNonNull(sessionId, "sessionId");
        String expected =
                ProductSessionTitle.fallback(Objects.requireNonNull(expectedProvisionalTitle, "expectedProvisionalTitle"));
        String accepted = ProductSessionTitle.generated(generatedTitle);
        return withPackageLock(lockPath(sessionId), () -> {
            Path path = packagePath(sessionId);
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)
                    || taskTitle(validateBinding(sessionId, readMetadata(path))).isPresent()) {
                return false;
            }
            SessionPage page = join(store(sessionId).page(SessionCursor.start(sessionId), TITLE_INPUT_SCAN_ENTRIES));
            String current = firstUserTitle(page.entries());
            if (!current.isEmpty() && !current.equals(expected)) {
                return false;
            }
            writeTitle(path,
                    new TitleMetadata(TITLE_FORMAT_VERSION, accepted, TitleSource.GENERATED, Instant.now().toString()));
            return true;
        });
    }

    /**
     * Moves one Session between the active and archived product collections
     * without changing or deleting its journal.
     */
    public boolean archive(SessionId sessionId, boolean archived) {
        Objects.requireNonNull(sessionId, "sessionId");
        return withPackageLock(lockPath(sessionId), () -> {
            Path path = packagePath(sessionId);
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            validateBinding(sessionId, readMetadata(path));
            SessionPage page = join(store(sessionId).page(SessionCursor.start(sessionId), 1));
            if (page.head().version() < 1) {
                throw failure("session.archive-empty", "A Session must have committed history before it can be archived");
            }
            if (archived == isArchived(path)) {
                return true;
            }
            if (archived) {
                writeArchive(path, Instant.now());
            } else {
                deleteArchive(path);
            }
            return true;
        });
    }

    /**
     * Removes one logical task, including every automatic recovery generation.
     * User-created branches remain independent tasks and continue to protect
     * their retained source history from deletion.
     */
    public TaskDeletion deleteTask(SessionId sessionId) {
        Optional<ProductExecutionEnvironment> binding = deletionEnvironment(sessionId);
        if (binding.isEmpty()) {
            return new TaskDeletion(Map.of(), List.of());
        }
        try (WorkspaceRunLeases.RunLease lease = WorkspaceRunLeases.acquireDeletionLease(binding.orElseThrow().workspace())) {
            return deleteTask(sessionId, lease);
        }
    }

    /** Retires only packages covered by the caller's still-held workspace lease. */
    public TaskDeletion deleteTask(SessionId sessionId, WorkspaceRunLeases.RunLease lease) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(lease, "lease").requireHeld();
        return withPackageLock(catalogLockPath(), () -> withPackageLock(lockPath(sessionId), () -> {
            Map<String, Candidate> byId;
            try {
                byId = candidates()
                    .stream()
                    .collect(Collectors.toMap(candidate -> candidate.metadata().sessionId(),
                            candidate -> candidate,
                            (left, right) -> {
                                throw failure("session.catalog-duplicate-identity",
                                        "Session catalog contains a duplicate identity");
                            }, LinkedHashMap::new));
            } catch (IOException cause) {
                throw failure("session.delete-lineage-read-failed",
                        "Could not resolve the logical task selected for deletion", cause);
            }
            Candidate selected = byId.get(sessionId.value());
            if (selected == null) {
                Path selectedPath = packagePath(sessionId);
                if (!Files.exists(selectedPath, LinkOption.NOFOLLOW_LINKS)) {
                    return new TaskDeletion(Map.of(), List.of());
                }
                CatalogMetadata metadata = validateBinding(sessionId, readMetadata(selectedPath));
                lease.requireHeld(metadata.executionEnvironment().workspace());
                SessionPage page = join(store(sessionId).page(SessionCursor.start(sessionId), 1));
                if (page.head().version() != 0) {
                    throw failure("session.delete-catalog-inconsistent",
                            "Committed Session history is missing from the task catalog");
                }
                retireTaskGeneration(sessionId);
                List<ProductExecutionEnvironment> released = metadata.executionEnvironment().kind() == ProductExecutionEnvironment.Kind.WORKTREE
                        ? List.of(metadata.executionEnvironment())
                        : List.of();
                return new TaskDeletion(Map.of(sessionId, metadata.executionEnvironment()), released);
            }
            Candidate taskRoot = selected;
            Set<String> ancestry = new HashSet<>();
            while (taskRoot.metadata().sessionPurpose() == SessionPurpose.RECOVERY) {
                if (!ancestry.add(taskRoot.metadata().sessionId())) {
                    throw failure("session.delete-lineage-invalid", "Logical task recovery lineage contains a cycle");
                }
                Candidate source = byId.get(taskRoot.metadata().forkedFromSessionId());
                if (source == null) {
                    break;
                }
                taskRoot = source;
            }
            List<Candidate> deletionOrder = new ArrayList<>();
            collectLogicalTaskForDeletion(taskRoot, children(byId), new HashSet<>(), deletionOrder);
            for (Candidate candidate : deletionOrder) {
                lease.requireHeld(candidate.metadata().executionEnvironment().workspace());
            }
            Set<String> deletedIdentities = deletionOrder
                .stream()
                .map(candidate -> candidate.metadata().sessionId())
                .collect(Collectors.toUnmodifiableSet());
            Set<ProductExecutionEnvironment> retainedEnvironments = byId
                .values()
                .stream()
                .filter(candidate -> !deletedIdentities.contains(candidate.metadata().sessionId()))
                .map(candidate -> candidate.metadata().executionEnvironment())
                .collect(Collectors.toUnmodifiableSet());
            List<ProductExecutionEnvironment> releasedEnvironments = deletionOrder
                .stream()
                .map(candidate -> candidate.metadata().executionEnvironment())
                .filter(environment -> environment.kind() == ProductExecutionEnvironment.Kind.WORKTREE)
                .filter(environment -> !retainedEnvironments.contains(environment))
                .distinct()
                .toList();
            Map<SessionId, ProductExecutionEnvironment> deleted = new LinkedHashMap<>();
            for (Candidate candidate : deletionOrder) {
                SessionId candidateId = SessionId.of(candidate.metadata().sessionId());
                retireTaskGeneration(candidateId);
                deleted.put(candidateId, candidate.metadata().executionEnvironment());
            }
            return new TaskDeletion(deleted, releasedEnvironments);
        }));
    }

    /**
     * Returns durable deletion tombstones whose secondary Product state still
     * needs idempotent cleanup. Retired packages are never projected as tasks.
     */
    public TaskDeletion pendingTaskDeletions() {
        List<RetiredTask> retired = retiredTasks();
        if (retired.isEmpty()) {
            return new TaskDeletion(Map.of(), List.of());
        }
        Set<ProductExecutionEnvironment> activeEnvironments;
        try {
            activeEnvironments = candidates()
                .stream()
                .map(candidate -> candidate.metadata().executionEnvironment())
                .collect(Collectors.toUnmodifiableSet());
        } catch (IOException cause) {
            throw failure("session.delete-cleanup-read-failed", "Could not inspect pending task cleanup", cause);
        }
        Map<SessionId, ProductExecutionEnvironment> generations = new LinkedHashMap<>();
        for (RetiredTask task : retired) {
            ProductExecutionEnvironment prior = generations.putIfAbsent(task.sessionId(), task.environment());
            if (prior != null && !prior.equals(task.environment())) {
                throw failure("session.delete-cleanup-binding-conflict",
                        "Retired task identity has conflicting original workspace bindings");
            }
        }
        List<ProductExecutionEnvironment> released = retired
            .stream()
            .map(RetiredTask::environment)
            .filter(environment -> environment.kind() == ProductExecutionEnvironment.Kind.WORKTREE)
            .filter(environment -> !activeEnvironments.contains(environment))
            .distinct()
            .toList();
        return new TaskDeletion(generations, released);
    }

    /** Checks original retirement bindings before any secondary cleanup effect. */
    public void requireTaskDeletionLease(TaskDeletion deletion, WorkspaceRunLeases.RunLease lease) {
        Objects.requireNonNull(deletion, "deletion");
        Objects.requireNonNull(lease, "lease").requireHeld();
        withPackageLock(catalogLockPath(), () -> {
            for (Map.Entry<SessionId, ProductExecutionEnvironment> generation : deletion.generations().entrySet()) {
                lease.requireHeld(generation.getValue().workspace());
                if (Files.exists(packagePath(generation.getKey()), LinkOption.NOFOLLOW_LINKS)) {
                    throw failure("session.delete-cleanup-conflict",
                            "A retired task identity became active before cleanup completed");
                }
            }
            return null;
        });
    }

    /**
     * Purges durable tombstones only after every secondary store and managed
     * checkout has acknowledged cleanup.
     */
    public void completeTaskDeletion(TaskDeletion deletion) {
        Objects.requireNonNull(deletion, "deletion");
        withPackageLock(catalogLockPath(), () -> {
            for (RetiredTask retired : retiredTasks()) {
                ProductExecutionEnvironment expected = deletion.generations().get(retired.sessionId());
                if (expected == null) {
                    continue;
                }
                if (!expected.equals(retired.environment())
                        || Files.exists(packagePath(retired.sessionId()), LinkOption.NOFOLLOW_LINKS)) {
                    throw failure("session.delete-cleanup-conflict",
                            "The original retired task binding changed before cleanup completed");
                }
                purgeRetiredTask(retired.path());
            }
            return null;
        });
    }

    private static void collectLogicalTaskForDeletion(Candidate current, Map<String, List<Candidate>> children,
            Set<String> visited, List<Candidate> deletionOrder) {
        ArrayDeque<Candidate> pending = new ArrayDeque<>();
        pending.push(current);
        while (!pending.isEmpty()) {
            Candidate candidate = pending.pop();
            String currentId = candidate.metadata().sessionId();
            if (!visited.add(currentId)) {
                throw failure("session.delete-lineage-invalid", "Logical task recovery lineage contains a cycle");
            }
            deletionOrder.add(candidate);
            for (Candidate child : children.getOrDefault(currentId, List.of())) {
                if (child.metadata().sessionPurpose() != SessionPurpose.RECOVERY) {
                    throw failure("session.delete-has-descendants",
                            "Delete this task's user-created branches before deleting their source task");
                }
                pending.push(child);
            }
        }
        // Reverse sibling traversal and then the whole list preserve post-order
        // without placing the catalog's allowed recovery depth on the JVM stack.
        Collections.reverse(deletionOrder);
    }

    private void retireTaskGeneration(SessionId sessionId) {
        Path path = packagePath(sessionId);
        Path retired = stagingDirectory.resolve("delete-" + storageKey(sessionId) + "-" + UUID.randomUUID());
        try {
            Files.move(path, retired, StandardCopyOption.ATOMIC_MOVE);
            forcePublishedDirectory(stagingDirectory, "Task cleanup tombstone publication");
            forcePublishedDirectory(sessionsDirectory, "Task deletion");
        } catch (AtomicMoveNotSupportedException unsupported) {
            throw failure("session.delete-atomic-move-unsupported", "Filesystem does not support atomic task deletion",
                    unsupported);
        } catch (IOException cause) {
            throw failure("session.delete-retire-failed", "Could not retire the task generation", cause);
        }
        // The retired package is a durable, owner-private cleanup tombstone.
        // It is purged only after every task-scoped sidecar and managed
        // checkout has been cleaned idempotently.
    }

    private List<RetiredTask> retiredTasks() {
        try (DirectoryStream<Path> purging = Files.newDirectoryStream(stagingDirectory, "purge-*");
                DirectoryStream<Path> entries = Files.newDirectoryStream(stagingDirectory, "delete-*")) {
            for (Path path : purging) {
                if (path.getFileName().toString().matches("purge-[a-f0-9-]{36}")
                        && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    removePurgedPackage(path);
                }
            }
            List<RetiredTask> retired = new ArrayList<>();
            for (Path path : entries) {
                if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    throw failure("session.delete-cleanup-invalid", "A task cleanup tombstone is not a real directory");
                }
                // Older versions removed files in place. An incomplete package no longer
                // identifies its workspace. Keep the storage-key fence, but do not let it
                // prevent unrelated sessions from completing cleanup.
                if (Files.notExists(path.resolve(METADATA_FILE), LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                CatalogMetadata rawMetadata = readMetadata(path);
                if (!rawMetadata.workspace().equals(workspace)) {
                    continue;
                }
                SessionId sessionId = SessionId.of(rawMetadata.sessionId());
                CatalogMetadata metadata = validateBinding(sessionId, rawMetadata);
                retired.add(new RetiredTask(sessionId, metadata.executionEnvironment(), path));
                if (retired.size() > MAX_CATALOG_PACKAGES) {
                    throw failure("session.delete-cleanup-limit", "Pending task cleanup exceeds its bounded count");
                }
            }
            return List.copyOf(retired);
        } catch (IOException cause) {
            throw failure("session.delete-cleanup-read-failed", "Could not inspect pending task cleanup", cause);
        }
    }

    private void purgeRetiredTask(Path retired) {
        if (!retired.normalize().startsWith(stagingDirectory) || Files.isSymbolicLink(retired)) {
            throw failure("session.delete-cleanup-invalid", "Task cleanup tombstone escaped its private directory");
        }
        Path purging = stagingDirectory.resolve("purge-" + UUID.randomUUID());
        try {
            Files.move(retired, purging, StandardCopyOption.ATOMIC_MOVE);
            forcePublishedDirectory(stagingDirectory, "Task sidecar cleanup completion");
            removePurgedPackage(purging);
        } catch (IOException cause) {
            throw failure("session.delete-cleanup-failed", "Could not retire completed cleanup", cause);
        }
    }

    private void removePurgedPackage(Path retired) {
        try (Stream<Path> paths = Files.walk(retired)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
            forcePublishedDirectory(stagingDirectory, "Task cleanup completion");
        } catch (IOException cause) {
            throw failure("session.delete-cleanup-failed", "Could not complete retired task cleanup", cause);
        }
    }

    public Optional<CodeSessionLineage> lineage(SessionId selectedSessionId, int limit) {
        Objects.requireNonNull(selectedSessionId, "selectedSessionId");
        if (limit < 1 || limit > AppProtocolLimits.MAX_SESSION_LINEAGE_ENTRIES) {
            throw new IllegalArgumentException("limit must be in [1, 512]");
        }
        try {
            List<Candidate> candidates = candidates();
            Map<String, Candidate> byId = new LinkedHashMap<>();
            for (Candidate candidate : candidates) {
                String id = candidate.metadata().sessionId();
                if (byId.put(id, candidate) != null) {
                    throw failure("session.catalog-duplicate-identity", "Session catalog contains a duplicate identity");
                }
            }
            Candidate selected = byId.get(selectedSessionId.value());
            if (selected == null) {
                return Optional.empty();
            }
            validateLineageGraph(byId);

            List<Candidate> selectedPath = pathToRoot(selected, byId);
            if (selectedPath.size() > limit) {
                throw failure("session.lineage-depth-limit",
                        "Selected Session ancestry exceeds the requested lineage limit");
            }
            Candidate root = selectedPath.get(0);
            Map<String, List<Candidate>> children = children(byId);
            List<Candidate> family = family(root, children);

            Set<String> admitted = new HashSet<>();
            for (Candidate candidate : selectedPath) {
                admitted.add(candidate.metadata().sessionId());
            }
            List<Candidate> newest = new ArrayList<>(family);
            newest.sort(Comparator
                .comparing(Candidate::updatedAt)
                .reversed()
                .thenComparing(value -> value.metadata().sessionId()));
            for (Candidate candidate : newest) {
                if (admitted.contains(candidate.metadata().sessionId())) {
                    continue;
                }
                List<Candidate> closure = new ArrayList<>();
                Candidate cursor = candidate;
                while (!admitted.contains(cursor.metadata().sessionId())) {
                    closure.add(cursor);
                    String parent = cursor.metadata().forkedFromSessionId();
                    if (parent.isEmpty()) {
                        throw failure("session.lineage-closure-invalid",
                                "Session family cannot be closed under its parent relation");
                    }
                    cursor = byId.get(parent);
                }
                if (admitted.size() + closure.size() <= limit) {
                    for (Candidate addition : closure) {
                        admitted.add(addition.metadata().sessionId());
                    }
                }
            }

            List<Candidate> ordered = parentBeforeChild(root, children, admitted);
            Map<String, Optional<TitleMetadata>> titles = new LinkedHashMap<>();
            long admittedBytes = 0;
            List<CodeSessionSummary> summaries = new ArrayList<>(ordered.size());
            for (Candidate candidate : ordered) {
                admittedBytes = Math.addExact(admittedBytes, candidate.dataBytes());
                if (admittedBytes > MAX_LIST_DATA_BYTES) {
                    throw failure("session.lineage-byte-limit", "Session family exceeds the bounded lineage-read budget");
                }
                CatalogMetadata metadata = candidate.metadata();
                Optional<TitleMetadata> title = readTitle(packagePath(SessionId.of(metadata.sessionId())));
                if (title.isEmpty() && metadata.sessionPurpose() == SessionPurpose.RECOVERY) {
                    title = titles.get(metadata.forkedFromSessionId());
                }
                titles.put(metadata.sessionId(), title);
                summaries.add(summary(candidate, title));
            }
            return Optional.of(
                    new CodeSessionLineage(selectedSessionId, SessionId.of(root.metadata().sessionId()), family.size(),
                            family.size() > ordered.size(), summaries));
        } catch (ArithmeticException overflow) {
            throw failure("session.lineage-byte-limit", "Session family exceeds the bounded lineage-read budget",
                    overflow);
        } catch (IOException failure) {
            throw failure("session.lineage-read-failed", "Could not read the Session family", failure);
        }
    }

    private static void validateLineageGraph(Map<String, Candidate> byId) {
        Map<String, Byte> states = new LinkedHashMap<>();
        for (String start : byId.keySet()) {
            if (states.getOrDefault(start, (byte) 0) == 2) {
                continue;
            }
            List<String> path = new ArrayList<>();
            String cursor = start;
            while (true) {
                byte state = states.getOrDefault(cursor, (byte) 0);
                if (state == 2) {
                    break;
                }
                if (state == 1) {
                    throw failure("session.lineage-cycle", "Session catalog lineage contains a cycle");
                }
                states.put(cursor, (byte) 1);
                path.add(cursor);
                Candidate candidate = byId.get(cursor);
                if (candidate == null) {
                    throw failure("session.lineage-parent-missing",
                            "Session catalog lineage references a missing parent");
                }
                String parent = candidate.metadata().forkedFromSessionId();
                if (parent.isEmpty()) {
                    break;
                }
                if (!byId.containsKey(parent)) {
                    throw failure("session.lineage-parent-missing",
                            "Session catalog lineage references a missing parent");
                }
                cursor = parent;
            }
            for (String id : path) {
                states.put(id, (byte) 2);
            }
        }
    }

    private static List<Candidate> pathToRoot(Candidate selected, Map<String, Candidate> byId) {
        List<Candidate> path = new ArrayList<>();
        Candidate cursor = selected;
        while (true) {
            path.add(cursor);
            String parent = cursor.metadata().forkedFromSessionId();
            if (parent.isEmpty()) {
                break;
            }
            cursor = byId.get(parent);
        }
        Collections.reverse(path);
        return path;
    }

    private static Map<String, List<Candidate>> children(Map<String, Candidate> byId) {
        Map<String, List<Candidate>> children = new LinkedHashMap<>();
        for (Candidate candidate : byId.values()) {
            String parent = candidate.metadata().forkedFromSessionId();
            if (!parent.isEmpty()) {
                children
                    .computeIfAbsent(parent, ignored -> new ArrayList<>())
                    .add(candidate);
            }
        }
        Comparator<Candidate> order =
                Comparator
            .comparing(Candidate::updatedAt)
            .reversed()
            .thenComparing(value -> value.metadata().sessionId());
        children.values().forEach(values -> values.sort(order));
        return children;
    }

    private static List<Candidate> family(Candidate root, Map<String, List<Candidate>> children) {
        List<Candidate> result = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        ArrayDeque<Candidate> pending = new ArrayDeque<>();
        pending.push(root);
        while (!pending.isEmpty()) {
            Candidate candidate = pending.pop();
            if (!visited.add(candidate.metadata().sessionId())) {
                throw failure("session.lineage-cycle", "Session catalog lineage contains a cycle");
            }
            result.add(candidate);
            List<Candidate> direct = children.getOrDefault(candidate.metadata().sessionId(), List.of());
            for (int index = direct.size() - 1; index >= 0; index--) {
                pending.push(direct.get(index));
            }
        }
        return result;
    }

    private static List<Candidate> parentBeforeChild(Candidate root, Map<String, List<Candidate>> children,
            Set<String> admitted) {
        List<Candidate> result = new ArrayList<>(admitted.size());
        ArrayDeque<Candidate> pending = new ArrayDeque<>();
        pending.push(root);
        while (!pending.isEmpty()) {
            Candidate candidate = pending.pop();
            if (!admitted.contains(candidate.metadata().sessionId())) {
                continue;
            }
            result.add(candidate);
            List<Candidate> direct = children.getOrDefault(candidate.metadata().sessionId(), List.of());
            for (int index = direct.size() - 1; index >= 0; index--) {
                Candidate child = direct.get(index);
                if (admitted.contains(child.metadata().sessionId())) {
                    pending.push(child);
                }
            }
        }
        if (result.size() != admitted.size()) {
            throw failure("session.lineage-closure-invalid", "Session family cannot be closed under its parent relation");
        }
        return result;
    }

    private CodeSessionSummary summary(Candidate candidate) throws IOException {
        return summary(candidate, taskTitle(candidate.metadata()));
    }

    private CodeSessionSummary summary(Candidate candidate, Optional<TitleMetadata> retainedTitle) throws IOException {
        CatalogMetadata metadata = candidate.metadata();
        SessionId id = SessionId.of(metadata.sessionId());
        SessionPage page = join(store(id).page(SessionCursor.start(id), 1));
        if (page.head().version() < 1) {
            throw failure("session.catalog-empty-package", "Published Session package has no committed history");
        }
        String title = retainedTitle.map(TitleMetadata::title).orElseGet(() -> firstUserTitle(page.entries()));
        if (title.isBlank()) {
            throw failure("session.catalog-title-missing", "Committed Session has no initial user title");
        }
        BasicFileAttributes data = regularAttributes(dataPath(id), "Session data path");
        CodeSessionCompletion completion = completion(id, metadata, page, false);
        return new CodeSessionSummary(id, title, data.lastModifiedTime().toInstant(), page.head().version(),
                metadata.modelProfile().providerId(), metadata.modelProfile().model(),
                metadata.modelProfile().reasoningEffort(), metadata.modelProfile().maxOutputTokens(), completion,
                continuation(metadata, completion, page.head().version()),
                metadata.forkedFromSessionId().isEmpty() ? Optional.empty() : Optional.of(SessionId.of(metadata.forkedFromSessionId())),
                metadata.forkedFromVersion(), CodeTaskOutcome.UNAVAILABLE,
                CodeExecutionEnvironmentKind.valueOf(metadata.executionEnvironment().kind().name()));
    }

    private static CodeSessionContinuation continuation(CatalogMetadata metadata, CodeSessionCompletion completion,
            long headVersion) {
        if (completion == CodeSessionCompletion.COMPLETED) {
            return CodeSessionContinuation.NORMAL;
        }
        if (metadata.sessionPurpose() == SessionPurpose.RECOVERY && headVersion == metadata.forkedFromVersion()) {
            return CodeSessionContinuation.RECOVERY;
        }
        return CodeSessionContinuation.RECOVERY_REQUIRED;
    }

    private CodeSessionCompletion completion(SessionId sessionId, CatalogMetadata metadata, SessionPage firstPage, boolean forAdmission) {
        long version = firstPage.head().version();
        SessionEntry tail;
        if (version == 1) {
            tail = firstPage.entries().get(0);
        } else {
            SessionCursor tailCursor = new SessionCursor(sessionId, version, version);
            SessionPage tailPage = join(store(sessionId).page(tailCursor, 1));
            if (tailPage.head().version() != version || tailPage.entries().size() != 1
                    || tailPage.entries().get(0).sequence() != version) {
                throw failure("session.catalog-tail-invalid", "Session tail could not be read from its fixed snapshot");
            }
            tail = tailPage.entries().get(0);
        }
        return completedBoundary(sessionId, metadata, tail, forAdmission)
                ? CodeSessionCompletion.COMPLETED
                : CodeSessionCompletion.INCOMPLETE;
    }

    @Override
    public CompletionStage<SessionHead> head(SessionId sessionId) {
        try {
            prepare(sessionId);
            return store(sessionId).head(sessionId);
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    @Override
    public CompletionStage<SessionPage> page(SessionCursor cursor, int maxEntries) {
        Objects.requireNonNull(cursor, "cursor");
        try {
            prepare(cursor.sessionId());
            return store(cursor.sessionId()).page(cursor, maxEntries);
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    @Override
    public CompletionStage<SessionCommit> append(SessionId sessionId, long expectedVersion, List<SessionEntry> entries) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(entries, "entries");
        try {
            prepare(sessionId);
            return store(sessionId).append(sessionId, expectedVersion, journalEntries(entries));
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    private static List<SessionEntry> journalEntries(List<SessionEntry> entries) {
        // One excess entry preserves FileSessionStore's bounded capacity rejection.
        return entries.stream().limit(SessionStore.MAX_PAGE_ENTRIES + 1L).map(entry -> {
            AgentMessage message = entry.message();
            if (!message.toolCalls().isEmpty() || message.providerContinuation()
                    .filter(value -> DeepSeekChatCompletionsModel.PROVIDER_ID.equals(value.providerId())
                            && DeepSeekChatCompletionsModel.CONTINUATION_PROTOCOL.equals(value.protocol()))
                    .isEmpty()) {
                return entry;
            }
            // DeepSeek final reasoning is private. Tool-round reasoning remains available for exact replay.
            AgentMessage visible = AgentMessage.builder(message.id(), message.role())
                .content(message.content())
                .metadata(message.metadata())
                .build();
            return new SessionEntry(entry.sequence(), entry.runId(), visible, entry.createdAt(), entry.metadata());
        }).toList();
    }

    private List<Candidate> candidates() throws IOException {
        return candidates(Optional.of(workspace));
    }

    private List<Candidate> candidates(Optional<String> workspacePath) throws IOException {
        List<Candidate> all = allCandidates();
        if (workspacePath.isEmpty()) {
            return all;
        }
        String exactPath = workspacePath.orElseThrow();
        return all.stream().filter(candidate -> candidate.metadata().workspace().equals(exactPath)).toList();
    }

    private List<Candidate> allCandidates() throws IOException {
        List<Candidate> result = new ArrayList<>();
        int packages = 0;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(sessionsDirectory)) {
            for (Path entry : stream) {
                packages++;
                if (packages > MAX_CATALOG_PACKAGES) {
                    throw failure("session.catalog-package-limit", "Session catalog exceeds its bounded package count");
                }
                directoryAttributes(entry, "Session package");
                String name = entry.getFileName().toString();
                if (!STORAGE_KEY.matcher(name).matches()) {
                    throw failure("session.catalog-entry-invalid", "Session catalog contains an unexpected package");
                }
                CatalogMetadata metadata = readMetadata(entry);
                SessionId id = SessionId.of(metadata.sessionId());
                if (!name.equals(storageKey(id))) {
                    throw failure("session.catalog-key-mismatch", "Session package key does not match its identity");
                }
                Path dataPath = dataPath(id);
                if (!Files.exists(dataPath, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                BasicFileAttributes data = regularAttributes(dataPath, "Session data path");
                result.add(new Candidate(metadata, data.lastModifiedTime().toInstant(), data.size()));
            }
        }
        return result;
    }

    /**
     * Returns one actionable catalog row per logical task. A recovery Session
     * is a durable continuation generation, not a second user-created task:
     * its recovery family remains available through {@link #lineage}, while
     * task directories expose only the newest generation. Ordinary user
     * branches remain distinct.
     */
    private static List<Candidate> taskHeads(List<Candidate> candidates) {
        Map<String, Candidate> byId = candidates
            .stream()
            .collect(Collectors.toUnmodifiableMap(candidate -> candidate.metadata().sessionId(), candidate -> candidate));
        Set<String> recoveryParents = candidates.stream().map(Candidate::metadata)
            .filter(metadata -> metadata.sessionPurpose() == SessionPurpose.RECOVERY)
            .map(CatalogMetadata::forkedFromSessionId)
            .collect(Collectors.toSet());
        Map<String, Candidate> newestByTask = new LinkedHashMap<>();
        Comparator<Candidate> newer = Comparator
            .comparing((Candidate value) -> !recoveryParents.contains(value.metadata().sessionId()))
            .thenComparing(Candidate::updatedAt)
            .thenComparing(candidate -> candidate.metadata().sessionId());
        for (Candidate candidate : candidates) {
            String taskId = logicalTaskId(candidate, byId);
            newestByTask.merge(taskId, candidate, (current, offered) -> newer.compare(current, offered) >= 0
                    ? current
                    : offered);
        }
        Set<String> heads = newestByTask
            .values()
            .stream()
            .map(candidate -> candidate.metadata().sessionId())
            .collect(Collectors.toUnmodifiableSet());
        return candidates
            .stream()
            .filter(candidate -> heads.contains(candidate.metadata().sessionId()))
            .toList();
    }

    private static String logicalTaskId(Candidate candidate, Map<String, Candidate> byId) {
        Candidate cursor = candidate;
        Set<String> visited = new HashSet<>();
        while (cursor.metadata().sessionPurpose() == SessionPurpose.RECOVERY) {
            if (!visited.add(cursor.metadata().sessionId())) {
                // Directory projection is a best-effort navigation surface. A
                // corrupt historical lineage must not make every project and
                // task undiscoverable; use one deterministic family key while
                // the strict lineage API continues to report the corruption.
                return visited.stream().min(String::compareTo).orElse(candidate.metadata().sessionId());
            }
            String parent = cursor.metadata().forkedFromSessionId();
            Candidate source = byId.get(parent);
            if (source == null) {
                // The source may have been removed, quarantined, or excluded
                // from a workspace-scoped page. Group recoveries that name the
                // same absent source without failing the whole catalog.
                return parent.isBlank() ? candidate.metadata().sessionId() : parent;
            }
            cursor = source;
        }
        return cursor.metadata().sessionId();
    }

    private CatalogMetadata bindOrCreateLocked(SessionId sessionId) {
        Path packagePath = packagePath(sessionId);
        if (Files.exists(packagePath, LinkOption.NOFOLLOW_LINKS)) {
            return validateBinding(sessionId, readMetadata(packagePath));
        }
        return bindOrCreateLocked(sessionId, defaultModelProfile);
    }

    private CatalogMetadata bindOrCreateLocked(SessionId sessionId, ProductModelProfile selectedProfile) {
        return bindOrCreateLocked(sessionId, selectedProfile, defaultExecutionEnvironment);
    }

    private CatalogMetadata bindOrCreateLocked(SessionId sessionId, ProductModelProfile selectedProfile,
            ProductExecutionEnvironment executionEnvironment) {
        Path packagePath = packagePath(sessionId);
        if (Files.exists(packagePath, LinkOption.NOFOLLOW_LINKS)) {
            CatalogMetadata existing = validateBinding(sessionId, readMetadata(packagePath));
            if (!existing.modelProfile().equals(selectedProfile)) {
                throw new IllegalStateException("Session model profile is immutable");
            }
            if (!existing.executionEnvironment().equals(executionEnvironment)) {
                throw new IllegalStateException("Session execution environment is immutable");
            }
            return existing;
        }
        requireNoPendingTaskDeletion(sessionId);
        requireCatalogCapacity();
        CatalogMetadata metadata = new CatalogMetadata(FORMAT_VERSION, sessionId.value(), workspace,
                Instant.now().toString(), selectedProfile, selectedProfile, executionEnvironment, SessionPurpose.ROOT,
                ModelProfileOrigin.ROOT, VersionOrigin.ROOT, "", 0);
        Path staged = createStagingPackage(sessionId);
        try {
            writeMetadata(staged, metadata);
            publish(staged, packagePath, sessionsDirectory, stagingDirectory);
            staged = null;
            return metadata;
        } finally {
            cleanupStaging(staged);
        }
    }

    private void requireNoPendingTaskDeletion(SessionId sessionId) {
        try (DirectoryStream<Path> pending = Files.newDirectoryStream(stagingDirectory,
                "delete-" + storageKey(sessionId) + "-*")) {
            if (pending.iterator().hasNext()) {
                throw failure("session.delete-cleanup-pending",
                        "The original task cleanup must finish before this Session identity can be published again");
            }
        } catch (IOException cause) {
            throw failure("session.delete-cleanup-read-failed", "Could not inspect original task retirement", cause);
        }
    }

    /**
     * Called under the existing catalog publication lock before creating a new package.
     * The directory itself owns capacity; existing identities do not consume another slot.
     */
    private void requireCatalogCapacity() {
        int packages = 0;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(sessionsDirectory)) {
            for (Path ignored : entries) {
                if (++packages >= MAX_CATALOG_PACKAGES) {
                    throw failure("session.catalog-package-limit",
                            "Session catalog is full; delete an existing task before creating a new Session");
                }
            }
        } catch (IOException cause) {
            throw failure("session.catalog-capacity-unavailable",
                    "Could not inspect Session catalog capacity before publication", cause);
        }
    }

    private CatalogMetadata bindExisting(SessionId sessionId) {
        Path path = packagePath(sessionId);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Source session does not exist");
        }
        return validateBinding(sessionId, readMetadata(path));
    }

    private CatalogMetadata validateBinding(SessionId sessionId, CatalogMetadata metadata) {
        if (!metadata.sessionId().equals(sessionId.value())) {
            throw failure("session.catalog-identity-mismatch", "Session package identity does not match the request");
        }
        if (!metadata.workspace().equals(workspace)) {
            throw new IllegalArgumentException("Session belongs to a different canonical workspace");
        }
        return metadata;
    }

    private Optional<CodeSessionFork> existingFork(CatalogMetadata source, SessionId targetSessionId,
            long requestedSourceVersion, CodeSessionForkModelProfile profile, SessionPurpose purpose) {
        Path path = packagePath(targetSessionId);
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            CatalogMetadata metadata = validateBinding(targetSessionId, readMetadata(path));
            if (!metadata.forkedFromSessionId().equals(source.sessionId())) {
                throw new IllegalArgumentException("Target session already exists with different lineage");
            }
            if (!metadata.modelProfileOrigin().name().equals(profile.name())) {
                throw failure("session.fork-model-profile-selection-diverged",
                        "Target session already exists with a different model-profile selection");
            }
            if (metadata.sessionPurpose() != purpose) {
                throw failure("session.fork-purpose-diverged",
                        "Target session already exists with a different branch purpose");
            }
            VersionOrigin requestedVersionOrigin =
                    requestedSourceVersion == -1 ? VersionOrigin.LATEST : VersionOrigin.HISTORICAL;
            if (metadata.versionOrigin() != requestedVersionOrigin) {
                throw failure("session.fork-version-selection-diverged",
                        "Target session already exists with a different version selection");
            }
            if (requestedSourceVersion != -1 && metadata.forkedFromVersion() != requestedSourceVersion) {
                throw failure("session.fork-version-selection-diverged",
                        "Target session already exists with a different historical version");
            }
            SessionId sourceSessionId = SessionId.of(source.sessionId());
            int copiedEntries = Math.toIntExact(metadata.forkedFromVersion());
            SessionPage sourcePrefix =
                    join(store(sourceSessionId).page(SessionCursor.start(sourceSessionId), copiedEntries));
            SessionPage targetPrefix =
                    join(store(targetSessionId).page(SessionCursor.start(targetSessionId), copiedEntries));
            if (sourcePrefix.head().version() < copiedEntries || targetPrefix.head().version() < copiedEntries
                    || sourcePrefix.entries().size() != copiedEntries || targetPrefix.entries().size() != copiedEntries) {
                throw failure("session.fork-target-incomplete", "Published fork does not contain its declared snapshot");
            }
            if (purpose == SessionPurpose.RECOVERY && targetPrefix.head().version() != copiedEntries) {
                throw new IllegalStateException("Recovery target was already consumed; continue from that Session");
            }
            // Existing forks may retain the original prefix. New forks of legacy history omit final reasoning.
            if (!sourcePrefix.entries().equals(targetPrefix.entries())
                    && !journalEntries(sourcePrefix.entries()).equals(targetPrefix.entries())) {
                throw failure("session.fork-target-diverged", "Published fork does not match its declared source prefix");
            }
            return Optional.of(
                    new CodeSessionFork(sourceSessionId, targetSessionId, metadata.forkedFromVersion(),
                            metadata.creationModelProfile().providerId(), metadata.creationModelProfile().model(),
                            metadata.creationModelProfile().reasoningEffort(), metadata.creationModelProfile().maxOutputTokens(),
                            Instant.parse(metadata.createdAt())));
        }
        return Optional.empty();
    }

    private boolean completedBoundary(SessionId sessionId, CatalogMetadata metadata, SessionEntry tail, boolean forAdmission) {
        // A recovery branch inherits its source prefix, not the source's terminal evidence record.
        if (metadata.sessionPurpose() == SessionPurpose.RECOVERY && metadata.forkedFromVersion() == tail.sequence()) {
            return false;
        }
        // Catalog callers batch the authority reads. An admission must check the exact cut while holding its package lock.
        return isCompletedTurnBoundary(tail) && (!forAdmission || !requiresRecovery.test(sessionId, tail));
    }

    private static boolean isCompletedTurnBoundary(SessionEntry entry) {
        // Journals without a causal boundary retain their original role-based completion rule.
        String boundary = entry.metadata().get("causalBoundary");
        return entry.message().role() == MessageRole.ASSISTANT && entry.message().toolCalls().isEmpty()
                && (boundary == null || "final".equals(boundary));
    }

    private Optional<ProductToolExchangeCheckpointState> readToolExchangeCheckpoint(Path packagePath) {
        return readProjectionCheckpoint(packagePath, TOOL_EXCHANGE_CHECKPOINT_FILE, "Tool exchange checkpoint", "sess"
                + "ion.context-checkpoint", ProductToolExchangeCheckpointState.MAX_OMITTED_MESSAGES, state -> new ProductToolExchangeCheckpointState(state.formatVersion(),
                        state.revision(), state.sourceMessageCount(), state.sourceSha256(), state.omittedMessageIds(),
                        state.summary(), state.sourceTokens(), state.projectedTokens()));
    }

    private void writeToolExchangeCheckpoint(Path packagePath, ProductToolExchangeCheckpointState state) {
        writeProjectionCheckpoint(packagePath, TOOL_EXCHANGE_CHECKPOINT_FILE, "Tool exchange checkpoint",
                "session.context-checkpoint", state.formatVersion(), state.revision(), state.sourceMessageCount(),
                state.sourceSha256(), state.omittedMessageIds(), state.summary(), state.sourceTokens(),
                state.projectedTokens());
    }

    private Optional<ProductConversationCompactionState> readConversationCompaction(Path packagePath) {
        return readProjectionCheckpoint(packagePath, CONVERSATION_COMPACTION_FILE, "Conversation compaction", "sessio"
                + "n.conversation-compaction", ProductConversationCompactionState.MAX_OMITTED_MESSAGES, state -> new ProductConversationCompactionState(state.formatVersion(),
                        state.revision(), state.sourceMessageCount(), state.sourceSha256(), state.omittedMessageIds(),
                        state.summary(), state.sourceTokens(), state.projectedTokens()));
    }

    private void writeConversationCompaction(Path packagePath, ProductConversationCompactionState state) {
        writeProjectionCheckpoint(packagePath, CONVERSATION_COMPACTION_FILE, "Conversation compaction",
                "session.conversation-compaction", state.formatVersion(), state.revision(), state.sourceMessageCount(),
                state.sourceSha256(), state.omittedMessageIds(), state.summary(), state.sourceTokens(),
                state.projectedTokens());
    }

    private <T> Optional<T> readProjectionCheckpoint(Path packagePath, String filename, String label, String errorCode,
            int maxOmittedMessages,
            Function<ProductProjectionCheckpointCodec.Checkpoint, T> decoder) {
        try {
            return ProductProjectionCheckpointCodec.read(packagePath.resolve(filename), label, errorCode,
                    maxOmittedMessages, ProductCatalogFiles::regularAttributes, decoder);
        } catch (ProductProjectionCheckpointCodec.Failure invalid) {
            throw failure(invalid.reasonCode(), invalid.getMessage(), invalid);
        }
    }

    private void writeProjectionCheckpoint(Path packagePath, String filename, String label, String errorCode,
            int formatVersion, long revision, int sourceMessageCount, String sourceSha256,
            List<String> omittedMessageIds, String summary, long sourceTokens, long projectedTokens) {
        try {
            ProductProjectionCheckpointCodec.write(packagePath.resolve(filename), label, errorCode,
                    new ProductProjectionCheckpointCodec.Checkpoint(formatVersion, revision, sourceMessageCount,
                            sourceSha256, omittedMessageIds, summary, sourceTokens, projectedTokens));
        } catch (ProductProjectionCheckpointCodec.Failure invalid) {
            throw failure(invalid.reasonCode(), invalid.getMessage(), invalid);
        }
    }

    private void clearToolExchangeCheckpoint(Path packagePath) {
        try {
            if (Files.deleteIfExists(packagePath.resolve(TOOL_EXCHANGE_CHECKPOINT_FILE))) {
                forcePublishedDirectory(packagePath, "Tool exchange checkpoint removal");
            }
        } catch (IOException failure) {
            throw failure("session.context-checkpoint-clear-failed",
                    "Could not clear the model-specific context checkpoint", failure);
        }
    }

    private void requireActive(Path packagePath) {
        if (isArchived(packagePath)) {
            throw new IllegalStateException("An archived Session must be restored before it can run");
        }
    }

    private Path createStagingPackage(SessionId sessionId) {
        try {
            Path staged = Files.createTempDirectory(stagingDirectory, storageKey(sessionId) + "-");
            return catalogDirectory(staged, "Session staging package");
        } catch (IOException failure) {
            throw failure("session.catalog-stage-failed", "Could not create a private session staging package", failure);
        }
    }

    private void cleanupStaging(Path staged) {
        if (staged == null || !staged.startsWith(stagingDirectory)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(staged)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (IOException ignored) {
            // Staging is never interpreted as committed session state.
        }
    }

    private FileSessionStore store(SessionId sessionId) {
        return new FileSessionStore(packagePath(sessionId));
    }

    private Path packagePath(SessionId sessionId) {
        return sessionsDirectory.resolve(storageKey(sessionId));
    }

    /** Family publication and retirement lock the catalog before package and artifact locks. */
    private Path catalogLockPath() {
        return locksDirectory.resolve("catalog.lock");
    }

    private Path lockPath(SessionId sessionId) {
        return locksDirectory.resolve(storageKey(sessionId) + ".lock");
    }

    private Path dataPath(SessionId sessionId) {
        return packagePath(sessionId).resolve(storageKey(sessionId) + ".jsonl");
    }

    private Optional<TitleMetadata> taskTitle(CatalogMetadata metadata) {
        Set<String> visited = new HashSet<>();
        CatalogMetadata current = metadata;
        while (visited.size() < MAX_CATALOG_PACKAGES && visited.add(current.sessionId())) {
            Optional<TitleMetadata> title = readTitle(packagePath(SessionId.of(current.sessionId())));
            if (title.isPresent() || current.sessionPurpose() != SessionPurpose.RECOVERY) {
                return title;
            }
            // Recovery packages written without a title can still use their logical task's retained title.
            String parent = current.forkedFromSessionId();
            Path parentPath = packagePath(SessionId.of(parent));
            if (!Files.exists(parentPath, LinkOption.NOFOLLOW_LINKS)) {
                break;
            }
            current = readMetadata(parentPath);
            if (!current.sessionId().equals(parent) || !current.workspace().equals(metadata.workspace())) {
                break;
            }
        }
        return Optional.empty();
    }

    private static String firstUserTitle(List<SessionEntry> entries) {
        for (SessionEntry entry : entries) {
            if (entry.message().role() == MessageRole.USER
                    && !ProductSessionTranscriptProjection.automaticRecoveryControl(entry.message())) {
                return ProductSessionTitle.fallback(userAuthoredTitleInput(entry.message()));
            }
        }
        return "";
    }

    private static String userAuthoredTitleInput(AgentMessage message) {
        ProductPromptDisplayProjection.Display display =
                ProductPromptDisplayProjection.decode(message.metadata()).orElse(null);
        if (display == null) {
            return ProductSessionTranscriptProjection.userVisibleText(message, display);
        }
        StringBuilder input = new StringBuilder(display.text());
        display
            .references()
            .forEach(reference -> appendTitleLabel(input, reference.label()));
        display
            .attachments()
            .forEach(attachment -> appendTitleLabel(input, attachment.label()));
        return input.toString();
    }

    private static void appendTitleLabel(StringBuilder input, String label) {
        if (label.isBlank()) {
            return;
        }
        if (!input.isEmpty()) {
            input.append('\n');
        }
        input.append(label);
    }

    private static String storageKey(SessionId sessionId) {
        return SessionStorageKey.of(sessionId);
    }

    private static void forceUnpublishedDirectory(Path directory) {
        try {
            forceDirectory(directory);
        } catch (UnsupportedOperationException | IOException failure) {
            throw failure("session.catalog-stage-sync-failed", "Could not synchronize the unpublished Session package",
                    failure);
        }
    }

    private static <T> T join(CompletionStage<T> stage) {
        try {
            return stage.toCompletableFuture().join();
        } catch (CompletionException failure) {
            if (failure.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw failure;
        }
    }

    private record RetiredTask(SessionId sessionId, ProductExecutionEnvironment environment, Path path) {}

    public record TitleGenerationSeed(String provisionalTitle, String input) {
        public TitleGenerationSeed {
            provisionalTitle = Objects.requireNonNull(provisionalTitle, "provisionalTitle");
            input = Objects.requireNonNull(input, "input");
        }
    }

    /**
     * Exact task packages retired and managed execution environments no longer referenced by any task.
     */
    public record TaskDeletion(Map<SessionId, ProductExecutionEnvironment> generations,
            List<ProductExecutionEnvironment> releasedExecutionEnvironments) {
        public TaskDeletion {
            generations = Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(generations,
                    "generations")));
            generations.forEach((session, environment) -> {
                Objects.requireNonNull(session, "session");
                Objects.requireNonNull(environment, "environment");
            });
            releasedExecutionEnvironments = List.copyOf(Objects.requireNonNull(releasedExecutionEnvironments,
                    "releasedExecutionEnvironments"));
            if (!generations.values().containsAll(releasedExecutionEnvironments)) {
                throw new IllegalArgumentException("Released workspaces must belong to the original retired generations");
            }
        }

        public List<SessionId> sessionIds() {
            return List.copyOf(generations.keySet());
        }
    }

    private record Candidate(CatalogMetadata metadata, Instant updatedAt, long dataBytes) {}

    private record SessionListCursor(Instant updatedAt, String storageKey) {}

}
