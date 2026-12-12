package io.github.ohyusu.longo.producthost.session;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.github.ohyusu.longo.harness.session.input.SessionInputMutationOutcome;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import io.github.ohyusu.longo.api.identity.ExactTextDigests;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.atomicReplace;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.forceDirectory;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.privateDirectory;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.prospectiveRealPath;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.requirePrivateRegularFile;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.session.CodeSessionInputBinding;
import io.github.ohyusu.longo.appserver.session.CodeSessionInputPrompt;
import io.github.ohyusu.longo.harness.session.input.InMemorySessionInputInbox;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.session.input.SessionInputInbox;
import io.github.ohyusu.longo.harness.session.input.SessionInputItem;
import io.github.ohyusu.longo.harness.session.input.SessionInputMutationResult;
import io.github.ohyusu.longo.harness.session.input.SessionInputPlacement;
import io.github.ohyusu.longo.harness.session.input.SessionInputStatus;
import io.github.ohyusu.longo.harness.session.SessionStore;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

/**
 * Owner-private, restart-safe Harness input inbox for the first-party product.
 *
 * <p>Mutations use a fresh immutable file snapshot under an OS lock and are
 * atomically published before returning to the Core boundary. Journal reconciliation
 * reads outside that lock and only applies results to unchanged original items.
 * Repository-controlled state, links, permissive files and malformed content fail closed.</p>
 */
public final class ProductSessionInputInbox implements SessionInputInbox {
    private static final int SCHEMA_VERSION = 2;
    private static final int MAX_ITEMS_PER_SESSION = 1_024;
    private static final int MAX_TERMINAL_AUDIT_ITEMS = 256;
    private static final int MAX_STATE_BYTES = 16 * 1_024 * 1_024;
    private static final JsonFactory JSON = JsonFactory
        .builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .streamReadConstraints(StreamReadConstraints
            .builder()
            .maxNestingDepth(12)
            .maxDocumentLength(MAX_STATE_BYTES)
            .maxTokenCount(250_000)
            .maxNumberLength(32)
            .maxStringLength(4_194_304)
            .maxNameLength(256)
            .build())
        .build();
    private static final ObjectMapper MAPPER = JsonMapper
        .builder(JSON)
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
        .build();
    private final Clock clock;
    private final String workspace;
    private final Path directory;
    private final Path lockFile;

    public ProductSessionInputInbox(Path stateDirectory, Path configuredWorkspace, Clock clock) {
        Objects.requireNonNull(stateDirectory, "stateDirectory");
        Objects.requireNonNull(configuredWorkspace, "configuredWorkspace");
        this.clock = Objects.requireNonNull(clock, "clock");
        try {
            Path canonicalWorkspace = configuredWorkspace.toRealPath();
            workspace = canonicalWorkspace.toString();
            Path root = prospectiveRealPath(stateDirectory);
            if (root.startsWith(canonicalWorkspace)) {
                throw failure("Session input state must remain outside the workspace", null);
            }
            root = privateDirectory(root, "Longo state");
            Path inboxRoot = privateDirectory(root.resolve("input-inbox-v2"), "Session input state");
            directory = privateDirectory(inboxRoot.resolve(sha256(workspace)), "Workspace Session input state");
            lockFile = directory.resolve("inbox.lock");
        } catch (IOException cause) {
            throw failure("Could not initialize Session input state", cause);
        }
    }

    public static boolean isWorkspaceControlled(Path stateDirectory, Path workspace) {
        try {
            return prospectiveRealPath(stateDirectory).startsWith(workspace.toRealPath());
        } catch (IOException cause) {
            throw failure("Could not resolve Session input state boundary", cause);
        }
    }

    @Override
    public void offer(SessionId sessionId, RunId targetRunId, SessionInputPlacement placement, AgentMessage message) {
        mutate(sessionId, inbox -> {
            inbox.offer(sessionId, targetRunId, placement, message);
            return null;
        });
    }

    @Override
    public List<AgentMessage> claim(SessionId sessionId, RunId targetRunId, SessionInputPlacement placement) {
        return mutate(sessionId, inbox -> inbox.claim(sessionId, targetRunId, placement));
    }

    @Override
    public void markConsumed(SessionId sessionId, RunId targetRunId, List<AgentMessage> messages) {
        mutate(sessionId, inbox -> {
            inbox.markConsumed(sessionId, targetRunId, messages);
            return null;
        });
    }

    @Override
    public void settleRun(SessionId sessionId, RunId targetRunId, RunTermination termination) {
        mutate(sessionId, inbox -> {
            inbox.settleRun(sessionId, targetRunId, termination);
            return null;
        });
    }

    @Override
    public List<SessionInputItem> snapshot(SessionId sessionId) {
        return withLock(sessionId, () -> readStateLocked(sessionId).items());
    }

    /**
     * Permanently removes retained steering/follow-up input for one Session.
     */
    public void delete(SessionId sessionId) {
        SessionId exact = Objects.requireNonNull(sessionId, "sessionId");
        withLock(exact, () -> {
            Path file = stateFile(exact);
            try {
                if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                    requirePrivateRegularFile(file, "Session input state");
                    Files.delete(file);
                    forceDirectory(directory);
                }
                return null;
            } catch (IOException cause) {
                throw failure("Could not delete Session input state", cause);
            }
        });
    }

    public void preparePrompt(SessionId sessionId, MessageId messageId, AppProtocol.ProductPromptSubmission prompt) {
        SessionId exactSession = Objects.requireNonNull(sessionId, "sessionId");
        MessageId exactMessage = Objects.requireNonNull(messageId, "messageId");
        AppProtocol.ProductPromptSubmission exactPrompt = Objects.requireNonNull(prompt, "prompt");
        withLock(exactSession, () -> {
            InboxState stored = readStateLocked(exactSession);
            InboxState before = compact(stored);
            LinkedHashMap<MessageId, AppProtocol.ProductPromptSubmission> prompts =
                    new LinkedHashMap<>(before.prompts());
            AppProtocol.ProductPromptSubmission existing = prompts.putIfAbsent(exactMessage, exactPrompt);
            if (existing != null && !existing.equals(exactPrompt)) {
                throw new IllegalStateException("Session input identity is already bound to another Product prompt");
            }
            if (existing == null || prompts.size() != before.prompts().size() || !before.equals(stored)) {
                writeLocked(exactSession, new InboxState(before.items(), prompts));
            }
            return null;
        });
    }

    public void abandonPreparedPrompt(SessionId sessionId, MessageId messageId) {
        SessionId exactSession = Objects.requireNonNull(sessionId, "sessionId");
        MessageId exactMessage = Objects.requireNonNull(messageId, "messageId");
        withLock(exactSession, () -> {
            InboxState before = readStateLocked(exactSession);
            if (before
                .items()
                .stream()
                .anyMatch(item -> item.message().id().equals(exactMessage))) {
                return null;
            }
            LinkedHashMap<MessageId, AppProtocol.ProductPromptSubmission> prompts =
                    new LinkedHashMap<>(before.prompts());
            if (prompts.remove(exactMessage) != null) {
                writeLocked(exactSession, new InboxState(before.items(), prompts));
            }
            return null;
        });
    }

    /** Projects all input bindings with one bounded read under the session lock. */
    public List<CodeSessionInputBinding> bindings(SessionId sessionId) {
        return withLock(sessionId, () -> {
            InboxState state = readStateLocked(sessionId);
            return state.items().stream().map(item -> new CodeSessionInputBinding(item,
                    Optional.ofNullable(state.prompts().get(item.message().id())))).toList();
        });
    }

    public Optional<CodeSessionInputBinding> binding(SessionId sessionId, MessageId messageId) {
        SessionId exactSession = Objects.requireNonNull(sessionId, "sessionId");
        MessageId exactMessage = Objects.requireNonNull(messageId, "messageId");
        return withLock(exactSession, () -> {
            InboxState state = readStateLocked(exactSession);
            return state.items().stream().filter(item -> item.message().id().equals(exactMessage))
                .findFirst()
                .map(item -> new CodeSessionInputBinding(item, Optional.ofNullable(state.prompts().get(exactMessage))));
        });
    }

    public Optional<CodeSessionInputPrompt> prompt(SessionId sessionId, MessageId messageId) {
        return binding(sessionId, messageId).flatMap(CodeSessionInputBinding::editablePrompt);
    }

    public SessionInputMutationResult replacePrompt(SessionId sessionId, MessageId messageId, long expectedRevision,
            AppProtocol.ProductPromptSubmission prompt, AgentMessage replacement) {
        return replacePrompt(sessionId, messageId, expectedRevision, prompt, replacement, () -> {});
    }

    public SessionInputMutationResult replacePrompt(SessionId sessionId, MessageId messageId, long expectedRevision,
            AppProtocol.ProductPromptSubmission prompt, AgentMessage replacement, Runnable beforePublication) {
        SessionId exactSession = Objects.requireNonNull(sessionId, "sessionId");
        MessageId exactMessage = Objects.requireNonNull(messageId, "messageId");
        AppProtocol.ProductPromptSubmission exactPrompt = Objects.requireNonNull(prompt, "prompt");
        AgentMessage exactReplacement = Objects.requireNonNull(replacement, "replacement");
        return withLock(exactSession, () -> {
            InboxState before = compact(readStateLocked(exactSession));
            InMemorySessionInputInbox inbox =
                    new InMemorySessionInputInbox(clock, MAX_ITEMS_PER_SESSION, before.items());
            SessionInputMutationResult result =
                    inbox.replace(exactSession, exactMessage, expectedRevision, exactReplacement);
            List<SessionInputItem> afterItems = inbox.snapshot(exactSession);
            LinkedHashMap<MessageId, AppProtocol.ProductPromptSubmission> prompts =
                    retainedPrompts(before.items(), afterItems, before.prompts());
            if (result.outcome() == SessionInputMutationOutcome.APPLIED) {
                prompts.put(exactMessage, exactPrompt);
            }
            InboxState after = new InboxState(afterItems, prompts);
            if (!after.equals(before)) {
                writeLocked(exactSession, after, result.outcome() == SessionInputMutationOutcome.APPLIED
                        ? beforePublication : () -> {});
            }
            return result;
        });
    }

    @Override
    public SessionInputMutationResult replace(SessionId sessionId, MessageId messageId, long expectedRevision,
            AgentMessage replacement) {
        return mutate(sessionId, inbox -> inbox.replace(sessionId, messageId, expectedRevision, replacement));
    }

    @Override
    public SessionInputMutationResult discard(SessionId sessionId, MessageId messageId, long expectedRevision) {
        return mutate(sessionId, inbox -> inbox.discard(sessionId, messageId, expectedRevision));
    }

    @Override
    public SessionInputMutationResult promote(SessionId sessionId, MessageId messageId, long expectedRevision) {
        return mutate(sessionId, inbox -> inbox.promote(sessionId, messageId, expectedRevision));
    }

    @Override
    public CompletionStage<List<SessionInputItem>> reconcileStoppedRun(SessionId sessionId, RunId targetRunId,
            SessionStore sessionStore) {
        try {
            SessionId exactSession = Objects.requireNonNull(sessionId, "sessionId");
            InboxState before = withLock(exactSession, () -> readStateLocked(exactSession));
            InMemorySessionInputInbox inbox =
                    new InMemorySessionInputInbox(clock, MAX_ITEMS_PER_SESSION, before.items());
            // The journal belongs to a different owner. Never wait for it while holding the
            // workspace inbox lock, even if the current journal implementation completes inline.
            return inbox.reconcileStoppedRun(exactSession, targetRunId, sessionStore)
                .thenApply(reconciled -> publishReconciled(exactSession, before, reconciled));
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    private List<SessionInputItem> publishReconciled(SessionId sessionId, InboxState before,
            List<SessionInputItem> reconciled) {
        Map<MessageId, SessionInputItem> original = before.items().stream()
            .collect(Collectors.toMap(item -> item.message().id(), Function.identity()));
        Map<MessageId, SessionInputItem> resolved = reconciled.stream()
            .collect(Collectors.toMap(item -> item.message().id(), Function.identity()));
        return withLock(sessionId, () -> {
            InboxState stored = readStateLocked(sessionId);
            InboxState current = compact(stored);
            List<SessionInputItem> items = current.items().stream().map(item -> {
                // Exact snapshot equality also protects edits, other runs, deletion and
                // compaction. Do not reinsert records removed while the journal was read.
                SessionInputItem result = resolved.get(item.message().id());
                return result != null && item.equals(original.get(item.message().id())) ? result : item;
            }).toList();
            InboxState after = new InboxState(items, retainedPrompts(current.items(), items, current.prompts()));
            if (!after.equals(stored)) {
                writeLocked(sessionId, after);
            }
            return after.items();
        });
    }

    private <T> T mutate(SessionId sessionId, Function<InMemorySessionInputInbox, T> operation) {
        SessionId exactSession = Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(operation, "operation");
        return withLock(exactSession, () -> {
            InboxState stored = readStateLocked(exactSession);
            InboxState before = compact(stored);
            InMemorySessionInputInbox inbox =
                    new InMemorySessionInputInbox(clock, MAX_ITEMS_PER_SESSION, before.items());
            T result = operation.apply(inbox);
            List<SessionInputItem> afterItems = inbox.snapshot(exactSession);
            InboxState after = new InboxState(afterItems, retainedPrompts(before.items(), afterItems, before.prompts()));
            if (!after.equals(stored)) {
                writeLocked(exactSession, after);
            }
            return result;
        });
    }

    private InboxState readStateLocked(SessionId sessionId) {
        Path stateFile = stateFile(sessionId);
        if (!Files.exists(stateFile, LinkOption.NOFOLLOW_LINKS)) {
            return InboxState.empty();
        }
        try {
            requirePrivateRegularFile(stateFile, "Session input state");
            long bytes = Files.size(stateFile);
            if (bytes < 1 || bytes > MAX_STATE_BYTES) {
                throw failure("Session input state exceeds its bounded size", null);
            }
            StoredInbox stored;
            try (InputStream input = Files.newInputStream(stateFile, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                stored = MAPPER.readValue(input, StoredInbox.class);
            }
            if (stored.schemaVersion() != SCHEMA_VERSION || !stored.workspace().equals(workspace)
                    || !stored.sessionId().equals(sessionId.value()) || stored.items().size() > MAX_ITEMS_PER_SESSION
                    || stored.prompts().size() > MAX_ITEMS_PER_SESSION) {
                throw failure("Session input state failed schema or ownership binding", null);
            }
            ArrayList<SessionInputItem> result = new ArrayList<>(stored.items().size());
            for (StoredItem item : stored.items()) {
                result.add(item.toItem(sessionId));
            }
            LinkedHashMap<MessageId, AppProtocol.ProductPromptSubmission> prompts = new LinkedHashMap<>();
            for (StoredPrompt prompt : stored.prompts()) {
                if (prompts.putIfAbsent(MessageId.of(prompt.messageId()), prompt.prompt()) != null) {
                    throw failure("Session input prompts repeat an identity", null);
                }
            }
            // Read-only projections must enforce the same identity/FIFO invariants as mutations.
            List<SessionInputItem> validated =
                    new InMemorySessionInputInbox(clock, MAX_ITEMS_PER_SESSION, result).snapshot(sessionId);
            return new InboxState(validated, prompts);
        } catch (IOException | RuntimeException cause) {
            if (cause instanceof ProductSessionInputException known) {
                throw known;
            }
            throw failure("Could not read Session input state", cause);
        }
    }

    private void writeLocked(SessionId sessionId, InboxState state) {
        writeLocked(sessionId, state, () -> {});
    }

    private void writeLocked(SessionId sessionId, InboxState state, Runnable beforePublication) {
        Path stateFile = stateFile(sessionId);
        try {
            StoredInbox stored = new StoredInbox(SCHEMA_VERSION, workspace, sessionId.value(),
                    state.items().stream().map(StoredItem::from).toList(),
                    state
                        .prompts()
                        .entrySet()
                        .stream()
                        .map(entry -> new StoredPrompt(entry.getKey().value(), entry.getValue()))
                        .toList());
            byte[] payload = MAPPER.writeValueAsBytes(stored);
            if (payload.length < 1 || payload.length > MAX_STATE_BYTES) {
                throw failure("Session input state exceeds its byte bound", null);
            }
            // A committed snapshot must be readable by the same bounded decoder after restart.
            if (!stored.equals(MAPPER.readValue(payload, StoredInbox.class))) {
                throw failure("Session input state failed exact round-trip validation", null);
            }
            beforePublication.run();
            atomicReplace(stateFile, "Session input state", output -> output.write(payload));
        } catch (IOException | JacksonException cause) {
            throw failure("Could not publish Session input state", cause);
        }
    }

    private <T> T withLock(SessionId sessionId, LockedOperation<T> operation) {
        Objects.requireNonNull(sessionId, "sessionId");
        try {
            return OwnerPrivateStateFiles.withLock(lockFile,
                    "Session input lock", operation::get);
        } catch (IOException cause) {
            throw failure("Could not lock Session input state", cause);
        }
    }

    private Path stateFile(SessionId sessionId) {
        return directory.resolve(sha256(sessionId.value()) + ".json");
    }

    private static String sha256(String value) {
        return ExactTextDigests.sha256(value);
    }

    private static ProductSessionInputException failure(String message, Throwable cause) {
        return cause == null
                ? new ProductSessionInputException(message)
                : new ProductSessionInputException(message, cause);
    }

    private static InboxState compact(InboxState state) {
        long terminal = state.items().stream().filter(ProductSessionInputInbox::terminalAuditItem).count();
        long remove = Math.max(terminal - MAX_TERMINAL_AUDIT_ITEMS,
                state.items().size() >= MAX_ITEMS_PER_SESSION && terminal > 0 ? 1L : 0L);
        if (remove == 0) {
            return state;
        }
        ArrayList<SessionInputItem> items = new ArrayList<>(state.items().size());
        for (SessionInputItem item : state.items()) {
            if (remove > 0 && terminalAuditItem(item)) {
                remove--;
            } else {
                items.add(item);
            }
        }
        return new InboxState(List.copyOf(items), retainedPrompts(state.items(), items, state.prompts()));
    }

    private static boolean terminalAuditItem(SessionInputItem item) {
        return item.status() == SessionInputStatus.CONSUMED || item.status() == SessionInputStatus.DISCARDED;
    }

    private static LinkedHashMap<MessageId, AppProtocol.ProductPromptSubmission> retainedPrompts(
            List<SessionInputItem> before, List<SessionInputItem> items,
            Map<MessageId, AppProtocol.ProductPromptSubmission> prompts) {
        Map<MessageId, AgentMessage> retained = items.stream()
            .map(SessionInputItem::message)
            .collect(Collectors.toMap(AgentMessage::id, Function.identity()));
        LinkedHashMap<MessageId, AppProtocol.ProductPromptSubmission> result = new LinkedHashMap<>(prompts);
        // Keep prepared material until offer or abandonment. An eviction or a canonical-only
        // replacement of a prior item invalidates the submitted document for that identity.
        for (SessionInputItem item : before) {
            if (!item.message().equals(retained.get(item.message().id()))) {
                result.remove(item.message().id());
            }
        }
        return result;
    }

    private record InboxState(List<SessionInputItem> items, Map<MessageId, AppProtocol.ProductPromptSubmission> prompts) {
        private InboxState {
            items = List.copyOf(Objects.requireNonNull(items, "items"));
            prompts = Map.copyOf(Objects.requireNonNull(prompts, "prompts"));
            if (items.size() > MAX_ITEMS_PER_SESSION || prompts.size() > MAX_ITEMS_PER_SESSION) {
                throw new IllegalArgumentException("Session input state exceeds its item bound");
            }
        }

        private static InboxState empty() {
            return new InboxState(List.of(), Map.of());
        }
    }

    private record StoredInbox(int schemaVersion, String workspace, String sessionId, List<StoredItem> items,
            List<StoredPrompt> prompts) {
        private StoredInbox {
            workspace = required(workspace, "workspace", 16_384);
            sessionId = required(sessionId, "sessionId", 160);
            items = List.copyOf(Objects.requireNonNull(items, "items"));
            // Persisted owner-private state is authoritative input material. A
            // missing prompt collection is malformed state, not an empty one:
            // silently normalizing it would drop prepared prompt bindings after
            // restart and could make a later offer lose its exact provenance.
            prompts = List.copyOf(Objects.requireNonNull(prompts, "prompts"));
            if (items.size() > MAX_ITEMS_PER_SESSION || prompts.size() > MAX_ITEMS_PER_SESSION
                    || items.stream().anyMatch(Objects::isNull) || prompts.stream().anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException("Stored Session input items exceed their bound");
            }
        }
    }

    private record StoredPrompt(String messageId, AppProtocol.ProductPromptSubmission prompt) {
        private StoredPrompt {
            messageId = required(messageId, "messageId", 160);
            prompt = Objects.requireNonNull(prompt, "prompt");
        }
    }

    private record StoredItem(String targetRunId, String placement, String messageId, String text,
            @JsonInclude(JsonInclude.Include.NON_NULL) List<String> textParts,
            Map<String, String> metadata, String status, long ordinal, long revision, String createdAt,
            String updatedAt) {
        private StoredItem {
            targetRunId = required(targetRunId, "targetRunId", 160);
            placement = required(placement, "placement", 32);
            messageId = required(messageId, "messageId", 160);
            if (textParts == null) {
                text = Objects.requireNonNull(text, "text");
            } else {
                textParts = List.copyOf(textParts);
                if (text != null || textParts.isEmpty() || textParts.size() > 256) {
                    throw new IllegalArgumentException("textParts must be one bounded, unambiguous content sequence");
                }
            }
            long textLength = textParts == null ? text.length() : textParts.stream().mapToLong(String::length).sum();
            if (textLength > 4_194_304) {
                throw new IllegalArgumentException("text exceeds its bounded length");
            }
            metadata = Map.copyOf(Objects.requireNonNull(metadata, "metadata"));
            status = required(status, "status", 32);
            createdAt = required(createdAt, "createdAt", 64);
            updatedAt = required(updatedAt, "updatedAt", 64);
        }

        private static StoredItem from(SessionInputItem item) {
            List<String> parts = item.message().content().stream().map(part -> {
                if (part instanceof MessageContent.Text value) return value.value();
                throw new IllegalStateException("Message contains non-text content");
            }).toList();
            return new StoredItem(item.targetRunId().value(), item.placement().name(), item.message().id().value(),
                    parts.size() == 1 ? parts.get(0) : null, parts.size() == 1 ? null : parts,
                    item.message().metadata(), item.status().name(), item.ordinal(),
                    item.revision(), item.createdAt().toString(), item.updatedAt().toString());
        }

        private SessionInputItem toItem(SessionId sessionId) {
            var builder = AgentMessage.builder(MessageId.of(messageId), MessageRole.USER).metadata(metadata);
            // Schema-2 snapshots without textParts retained exactly one text part.
            if (textParts == null) builder.text(text);
            else textParts.forEach(builder::text);
            return new SessionInputItem(sessionId, RunId.of(targetRunId), SessionInputPlacement.valueOf(placement),
                    builder.build(), SessionInputStatus.valueOf(status), ordinal, revision, Instant.parse(createdAt),
                    Instant.parse(updatedAt));
        }
    }

    private static String required(String value, String name, int max) {
        if (value == null || value.isBlank() || value.length() > max) {
            throw new IllegalArgumentException(name + " must contain between 1 and " + max + " characters");
        }
        return value;
    }

    @FunctionalInterface
    private interface LockedOperation<T> {
        T get();
    }

    private static final class ProductSessionInputException extends IllegalStateException {
        private ProductSessionInputException(String message) {
            super(message);
        }

        private ProductSessionInputException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
