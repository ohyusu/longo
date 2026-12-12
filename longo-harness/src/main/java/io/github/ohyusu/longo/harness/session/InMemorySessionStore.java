package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import io.github.ohyusu.longo.api.tool.ToolCall;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Thread-safe, bounded append-only session store for embedding and tests.
 */
public final class InMemorySessionStore implements SessionStore {
    private static final int MAX_SESSIONS = 10_000;
    private static final int MAX_ENTRIES = 1_000_000;
    private static final long MAX_CHARACTERS = 268_435_456;
    private final Map<SessionId, Journal> sessions = new HashMap<>();
    private final int maxSessions;
    private final int maxEntries;
    private final long maxCharacters;
    private int entryCount;
    private long characters;

    /**
     * Uses conservative local defaults: 1024 sessions, 100k entries, and
     * 67,108,864 approximate payload accounting units across all sessions.
     */
    public InMemorySessionStore() {
        this(1_024, 100_000, 67_108_864);
    }

    /**
     * Configures capacities within the implementation's hard accounting limits.
     * Capacity exhaustion rejects the append atomically; entries are never
     * evicted because silent eviction would corrupt conversation semantics.
     * Payload accounting retains UTF-16 code units and raw embedded bytes for
     * the existing message fields, including repeated fields. It is not an
     * exact measurement of heap usage or persisted bytes.
     *
     * @param maxSessions maximum distinct session identities retained
     * @param maxEntries maximum entries retained across all sessions
     * @param maxCharacters maximum approximate payload accounting units retained
     */
    public InMemorySessionStore(int maxSessions, int maxEntries, long maxCharacters) {
        if (maxSessions < 1 || maxSessions > MAX_SESSIONS) {
            throw new IllegalArgumentException("maxSessions must be in [1, 10000]");
        }
        if (maxEntries < 1 || maxEntries > MAX_ENTRIES) {
            throw new IllegalArgumentException("maxEntries must be in [1, 1000000]");
        }
        if (maxCharacters < 1_024 || maxCharacters > MAX_CHARACTERS) {
            throw new IllegalArgumentException("maxCharacters must be in [1 KiB, 256 MiB]");
        }
        this.maxSessions = maxSessions;
        this.maxEntries = maxEntries;
        this.maxCharacters = maxCharacters;
    }

    @Override
    public synchronized CompletionStage<SessionHead> head(SessionId sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        Journal journal = sessions.get(sessionId);
        List<SessionEntry> entries = journal == null ? List.of() : journal.entries;
        return CompletableFuture.completedFuture(new SessionHead(sessionId, entries.size()));
    }

    @Override
    public synchronized CompletionStage<SessionPage> page(SessionCursor cursor, int maxEntries) {
        Objects.requireNonNull(cursor, "cursor");
        if (maxEntries < 1 || maxEntries > SessionStore.MAX_PAGE_ENTRIES) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("maxEntries must be in [1, 100000]"));
        }
        Journal journal = sessions.get(cursor.sessionId());
        List<SessionEntry> current = journal == null ? List.of() : journal.entries;
        SessionCursor bound = cursor.bound() ? cursor : cursor.bind(current.size());
        if (bound.snapshotVersion() > current.size()) {
            return CompletableFuture.failedFuture(
                    new IllegalArgumentException("cursor snapshot is newer than the session head"));
        }
        int from = Math.toIntExact(bound.nextSequence() - 1);
        int snapshotSize = Math.toIntExact(bound.snapshotVersion());
        int to = Math.min(snapshotSize, from + maxEntries);
        List<SessionEntry> page = List.copyOf(current.subList(from, to));
        Optional<SessionCursor> next = to < snapshotSize
                ? Optional.of(new SessionCursor(bound.sessionId(), bound.snapshotVersion(), to + 1L))
                : Optional.empty();
        return CompletableFuture.completedFuture(
                new SessionPage(new SessionHead(bound.sessionId(), bound.snapshotVersion()), bound, page, next));
    }

    @Override
    public synchronized CompletionStage<SessionCommit> append(SessionId sessionId, long expectedVersion,
            List<SessionEntry> entries) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(entries, "entries");
        if (entries.size() > maxEntries) {
            return rejected("session.capacity-entries", "In-memory session entry capacity was exhausted");
        }
        List<SessionEntry> appended = new ArrayList<>();
        var iterator = entries.iterator();
        while (iterator.hasNext()) {
            if (appended.size() == maxEntries) {
                return rejected("session.capacity-entries", "In-memory session entry capacity was exhausted");
            }
            appended.add(Objects.requireNonNull(iterator.next(), "entry"));
        }
        Journal journal = sessions.get(sessionId);
        List<SessionEntry> current = journal == null ? List.of() : journal.entries;
        if (current.size() != expectedVersion) {
            return CompletableFuture.failedFuture(
                    new SessionConflictException(
                            "Session " + sessionId + " expected version " + expectedVersion + " but was " + current.size()));
        }
        long next = expectedVersion + 1;
        for (SessionEntry entry : appended) {
            if (entry.sequence() != next) {
                return CompletableFuture.failedFuture(
                        new IllegalArgumentException("Session entry sequence must be " + next));
            }
            next++;
        }
        if (appended.isEmpty()) {
            return CompletableFuture.completedFuture(
                    new SessionCommit(new SessionHead(sessionId, current.size()), expectedVersion, 0));
        }
        Set<MessageId> addedIds = new HashSet<>();
        for (SessionEntry entry : appended) {
            MessageId messageId = entry.message().id();
            if (!addedIds.add(messageId) || (journal != null && journal.messageIds.contains(messageId))) {
                return rejected("session.duplicate-message-id", "Session message identities must be unique");
            }
        }
        if (!sessions.containsKey(sessionId) && sessions.size() >= maxSessions) {
            return rejected("session.capacity-sessions", "In-memory session count capacity was exhausted");
        }
        long projectedEntries = (long) entryCount + appended.size();
        if (projectedEntries > maxEntries) {
            return rejected("session.capacity-entries", "In-memory session entry capacity was exhausted");
        }
        long addedCharacters = 0;
        try {
            for (SessionEntry entry : appended) {
                addedCharacters = Math.addExact(addedCharacters, entryCharacters(entry));
            }
            if (Math.addExact(characters, addedCharacters) > maxCharacters) {
                return rejected("session.capacity-characters", "In-memory session character capacity was exhausted");
            }
        } catch (ArithmeticException overflow) {
            return rejected("session.capacity-characters", "In-memory session character accounting overflowed");
        }
        Journal committed = journal == null ? new Journal() : journal;
        committed.entries.addAll(appended);
        committed.messageIds.addAll(addedIds);
        if (journal == null) {
            sessions.put(sessionId, committed);
        }
        entryCount = (int) projectedEntries;
        characters += addedCharacters;
        return CompletableFuture.completedFuture(
                new SessionCommit(new SessionHead(sessionId, committed.entries.size()), expectedVersion, appended.size()));
    }

    private static final class Journal {
        private final List<SessionEntry> entries = new ArrayList<>();
        private final Set<MessageId> messageIds = new HashSet<>();
    }

    private static CompletionStage<SessionCommit> rejected(String reasonCode, String message) {
        return CompletableFuture.failedFuture(new SessionAppendRejectedException(reasonCode, message));
    }

    private static long entryCharacters(SessionEntry entry) {
        AgentMessage message = entry.message();
        long count = entry.runId().value().length() + message.id().value().length() + message.role().name().length()
                + contentCharacters(message.content());
        if (message.toolResultPayload().isPresent()) {
            ToolResultPayload payload = message.toolResultPayload().orElseThrow();
            for (ToolResultPayload.Part part : payload.parts()) {
                count += part instanceof ToolResultPayload.Text text
                        ? text.value().length()
                        : resourceCharacters(((ToolResultPayload.Resource) part).descriptor());
            }
            count += payload.structuredJson().map(String::length).orElse(0);
        }
        if (message.inResponseTo().isPresent()) {
            count += message.inResponseTo().orElseThrow().value().length();
        }
        if (message.toolResult().isPresent()) {
            var fact = message.toolResult().orElseThrow();
            count += fact.toolName().length() + fact.outcome().name().length() + fact.disposition().name().length()
                    + fact.errorCode().length() + fact.admission().name().length() + fact.admissionCode().length();
        }
        if (message.providerContinuation().isPresent()) {
            var continuation = message.providerContinuation().orElseThrow();
            count += continuation.providerId().length() + continuation.protocol().length()
                    + continuation.payload().length() + continuation.modelId().map(String::length).orElse(0)
                    + continuation.routeFingerprint().map(String::length).orElse(0);
        }
        for (ToolCall call : message.toolCalls()) {
            count += call.id().value().length() + call.toolName().length() + call.input().raw().length();
            count += mapCharacters(call.metadata());
        }
        return count + mapCharacters(message.metadata()) + mapCharacters(entry.metadata());
    }

    private static long contentCharacters(List<MessageContent> parts) {
        long count = 0;
        for (MessageContent part : parts) {
            count += part instanceof MessageContent.Text text
                    ? text.value().length()
                    : resourceCharacters(((MessageContent.Resource) part).descriptor());
        }
        return count;
    }

    private static long resourceCharacters(ResourceDescriptor descriptor) {
        long count = descriptor.mediaType().length() + descriptor.name().map(String::length).orElse(0);
        if (descriptor instanceof ResourceDescriptor.Embedded embedded) {
            return count + embedded.byteLength();
        }
        if (descriptor instanceof ResourceDescriptor.Reference reference) {
            return count + reference.uri().toString().length()
                    + reference.expiresAt().map(value -> value.toString().length()).orElse(0);
        }
        ResourceDescriptor.ProviderOwned provider = (ResourceDescriptor.ProviderOwned) descriptor;
        return count + provider.providerId().length() + provider.resourceId().length();
    }

    private static long mapCharacters(Map<String, String> values) {
        long count = 0;
        for (Map.Entry<String, String> entry : values.entrySet()) {
            count += entry.getKey().length() + entry.getValue().length();
        }
        return count;
    }
}
