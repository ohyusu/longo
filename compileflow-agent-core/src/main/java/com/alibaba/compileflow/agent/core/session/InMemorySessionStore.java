package com.alibaba.compileflow.agent.core.session;

import com.alibaba.compileflow.agent.api.identity.SessionId;
import com.alibaba.compileflow.agent.api.session.SessionConflictException;
import com.alibaba.compileflow.agent.api.session.SessionAppendRejectedException;
import com.alibaba.compileflow.agent.api.session.SessionEntry;
import com.alibaba.compileflow.agent.api.session.SessionSnapshot;
import com.alibaba.compileflow.agent.api.session.SessionStore;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.tool.ToolCall;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** Thread-safe, bounded append-only session store for embedding and tests. */
public final class InMemorySessionStore implements SessionStore {

    private static final int MAX_SESSIONS = 10_000;
    private static final int MAX_ENTRIES = 1_000_000;
    private static final long MAX_CHARACTERS = 268_435_456;

    private final Map<SessionId, List<SessionEntry>> sessions = new HashMap<>();
    private final int maxSessions;
    private final int maxEntries;
    private final long maxCharacters;
    private int entryCount;
    private long characters;

    /** Uses conservative local defaults: 1024 sessions, 100k entries, 64 MiB. */
    public InMemorySessionStore() {
        this(1_024, 100_000, 67_108_864);
    }

    /**
     * Configures capacities within the implementation's hard memory ceiling.
     * Capacity exhaustion rejects the append atomically; entries are never
     * evicted because silent eviction would corrupt conversation semantics.
     */
    public InMemorySessionStore(
            int maxSessions, int maxEntries, long maxCharacters) {
        if (maxSessions < 1 || maxSessions > MAX_SESSIONS) {
            throw new IllegalArgumentException(
                    "maxSessions must be in [1, 10000]");
        }
        if (maxEntries < 1 || maxEntries > MAX_ENTRIES) {
            throw new IllegalArgumentException(
                    "maxEntries must be in [1, 1000000]");
        }
        if (maxCharacters < 1_024 || maxCharacters > MAX_CHARACTERS) {
            throw new IllegalArgumentException(
                    "maxCharacters must be in [1 KiB, 256 MiB]");
        }
        this.maxSessions = maxSessions;
        this.maxEntries = maxEntries;
        this.maxCharacters = maxCharacters;
    }

    @Override
    public synchronized CompletionStage<SessionSnapshot> load(
            SessionId sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        List<SessionEntry> entries = sessions.getOrDefault(
                sessionId, List.of());
        return CompletableFuture.completedFuture(
                new SessionSnapshot(
                        sessionId, entries.size(), List.copyOf(entries)));
    }

    @Override
    public synchronized CompletionStage<SessionSnapshot> append(
            SessionId sessionId,
            long expectedVersion,
            List<SessionEntry> entries) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(entries, "entries");
        List<SessionEntry> appended = List.copyOf(entries);
        List<SessionEntry> current = sessions.get(sessionId);
        if (current == null) {
            current = List.of();
        }
        if (current.size() != expectedVersion) {
            return CompletableFuture.failedFuture(
                    new SessionConflictException(
                            "Session " + sessionId + " expected version "
                                    + expectedVersion + " but was "
                                    + current.size()));
        }
        long next = expectedVersion + 1;
        for (SessionEntry entry : appended) {
            if (entry.sequence() != next) {
                return CompletableFuture.failedFuture(
                        new IllegalArgumentException(
                                "Session entry sequence must be " + next));
            }
            next++;
        }
        if (appended.isEmpty()) {
            return CompletableFuture.completedFuture(
                    new SessionSnapshot(
                            sessionId, current.size(), List.copyOf(current)));
        }
        if (!sessions.containsKey(sessionId)
                && sessions.size() >= maxSessions) {
            return rejected(
                    "session.capacity-sessions",
                    "In-memory session count capacity was exhausted");
        }
        long projectedEntries = (long) entryCount + appended.size();
        if (projectedEntries > maxEntries) {
            return rejected(
                    "session.capacity-entries",
                    "In-memory session entry capacity was exhausted");
        }
        long addedCharacters = 0;
        try {
            for (SessionEntry entry : appended) {
                addedCharacters = Math.addExact(
                        addedCharacters, entryCharacters(entry));
            }
            if (Math.addExact(characters, addedCharacters) > maxCharacters) {
                return rejected(
                        "session.capacity-characters",
                        "In-memory session character capacity was exhausted");
            }
        } catch (ArithmeticException overflow) {
            return rejected(
                    "session.capacity-characters",
                    "In-memory session character accounting overflowed");
        }
        List<SessionEntry> mutable = sessions.computeIfAbsent(
                sessionId, ignored -> new ArrayList<>());
        mutable.addAll(appended);
        entryCount = (int) projectedEntries;
        characters += addedCharacters;
        return CompletableFuture.completedFuture(
                new SessionSnapshot(
                        sessionId, mutable.size(), List.copyOf(mutable)));
    }

    private static CompletionStage<SessionSnapshot> rejected(
            String reasonCode, String message) {
        return CompletableFuture.failedFuture(
                new SessionAppendRejectedException(reasonCode, message));
    }

    private static long entryCharacters(SessionEntry entry) {
        AgentMessage message = entry.message();
        long count = entry.runId().value().length()
                + message.id().value().length()
                + message.role().name().length()
                + message.text().length();
        if (message.structuredJson().isPresent()) {
            count += message.structuredJson().orElseThrow().length();
        }
        if (message.inResponseTo().isPresent()) {
            count += message.inResponseTo().orElseThrow().value().length();
        }
        for (ToolCall call : message.toolCalls()) {
            count += call.id().value().length()
                    + call.toolName().length()
                    + call.argumentsJson().length();
            count += mapCharacters(call.metadata());
        }
        return count
                + mapCharacters(message.metadata())
                + mapCharacters(entry.metadata());
    }

    private static long mapCharacters(Map<String, String> values) {
        long count = 0;
        for (Map.Entry<String, String> entry : values.entrySet()) {
            count += entry.getKey().length() + entry.getValue().length();
        }
        return count;
    }
}
