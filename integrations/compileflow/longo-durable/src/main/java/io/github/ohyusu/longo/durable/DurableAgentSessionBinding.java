package io.github.ohyusu.longo.durable;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.core.causal.AgentTranscript;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionHead;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.session.SessionPage;
import io.github.ohyusu.longo.harness.session.SessionStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationFeature;

/**
 * Host-retained Session snapshot and borrowed projection destination for one Run.
 *
 * <p>The Process remains execution authority. Session appends project only a
 * committed continuation and must never repair, retry or infer external work.
 * The Host retains this binding and excludes competing Session writers until
 * terminal projection and workspace settlement complete.</p>
 */
public record DurableAgentSessionBinding(SessionId sessionId, SessionStore store, long baseVersion,
        List<AgentMessage> priorMessages) {
    private static final int MAX_MESSAGES = 65_536;

    /**
     * Copies and validates the retained snapshot without acquiring write authority.
     *
     * @param sessionId Session owning the retained prefix
     * @param store borrowed Session store used for exact reads and projection
     * @param baseVersion immutable snapshot version below {@link Long#MAX_VALUE}
     * @param priorMessages bounded closed causal suffix at that version
     */
    public DurableAgentSessionBinding {
        sessionId = Objects.requireNonNull(sessionId, "sessionId");
        store = Objects.requireNonNull(store, "store");
        priorMessages = Objects.requireNonNull(priorMessages, "priorMessages");
        if (baseVersion < priorMessages.size() || baseVersion == Long.MAX_VALUE || priorMessages.size() > MAX_MESSAGES) {
            throw new IllegalArgumentException("Session binding has an invalid snapshot bound");
        }
        priorMessages = List.copyOf(priorMessages);
        new DurableAgentInvocationHistory(sessionId, baseVersion, priorMessages);
    }

    /**
     * Captures a closed bounded suffix of the current immutable Session snapshot.
     *
     * @param id Session identity to capture
     * @param store borrowed snapshot source and projection destination
     * @param maximumMessages maximum retained suffix size, from zero through 65,536
     * @return binding to the captured head, unaffected by later appends
     */
    public static DurableAgentSessionBinding capture(SessionId id, SessionStore store, int maximumMessages) {
        SessionHead head = await(store.head(id));
        if (!head.sessionId().equals(id)) {
            throw new IllegalStateException("Session head belongs to another Session");
        }
        return atSnapshot(id, store, head.version(), maximumMessages);
    }

    /**
     * Reconstructs a retained binding from its exact snapshot, never the current head.
     *
     * @param id Session identity owning the retained snapshot
     * @param store borrowed snapshot source and projection destination
     * @param version exact retained snapshot version
     * @param maximumMessages maximum retained suffix size, from zero through 65,536
     * @return binding to the largest closed suffix with unique Provider-visible ToolCall identifiers
     */
    public static DurableAgentSessionBinding atSnapshot(SessionId id, SessionStore store, long version,
            int maximumMessages) {
        if (maximumMessages < 0 || maximumMessages > MAX_MESSAGES) {
            throw new IllegalArgumentException("Session history message bound is invalid");
        }
        if (version == 0 || maximumMessages == 0) {
            return new DurableAgentSessionBinding(id, store, version, List.of());
        }
        long first = Math.max(1, version - maximumMessages + 1);
        SessionCursor cursor = new SessionCursor(id, version, first);
        List<SessionEntry> entries = readEntries(store, cursor, (int) (version - first + 1));
        Set<MessageId> identities = new HashSet<>();
        Map<RunId, Set<ToolCallId>> callsByRun = new HashMap<>();
        for (SessionEntry entry : entries) {
            AgentMessage message = entry.message();
            if (!identities.add(message.id())) {
                throw new IllegalArgumentException("Duplicate message ID: " + message.id().value());
            }
            if (!message.toolCalls().isEmpty()) {
                // A recovery TOOL can be written by another Run. Only its declaring
                // ASSISTANT owns the provider's original call identifier.
                Set<ToolCallId> calls = callsByRun.computeIfAbsent(entry.runId(), ignored -> new HashSet<>());
                for (var call : message.toolCalls()) {
                    if (!calls.add(call.id())) {
                        throw new IllegalArgumentException("Persisted Run contains a duplicate Tool call ID");
                    }
                }
            }
        }
        List<AgentMessage> messages = entries.stream().map(SessionEntry::message).toList();
        int start = 0;
        // A bounded tail may begin in the middle of an already settled Tool batch.
        while (first > 1 && start < messages.size() && messages.get(start).role() == MessageRole.TOOL) {
            start++;
        }
        return new DurableAgentSessionBinding(id, store, version,
                AgentTranscript.closedHistorySuffix(messages.subList(start, messages.size()), maximumMessages));
    }

    /**
     * Canonical frozen history identity; no resource object participates.
     *
     * @return SHA-256 of the canonical encoded prior messages
     */
    public String historyDigest() {
        return EvidenceDigests.sha256(JsonMapper
            .builder()
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .build()
            .writeValueAsBytes(AgentObservationCodec.encodeMessages(priorMessages)));
    }

    /**
     * Idempotently projects the causal prefix in one committed Process frame.
     * Response loss is resolved by comparing exact entries before another append.
     *
     * @param runId Run that owns every newly projected entry
     * @param transcript committed transcript beginning with SYSTEM and the frozen history
     * @param acceptedAt retained admission timestamp for newly projected entries
     */
    public void project(RunId runId, List<AgentMessage> transcript, Instant acceptedAt) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(acceptedAt, "acceptedAt");
        List<AgentMessage> exact = List.copyOf(transcript);
        int first = priorMessages.size() + 1;
        if (exact.size() < first || exact.get(0).role() != MessageRole.SYSTEM
                || !exact.subList(1, first).equals(priorMessages)) {
            throw new IllegalStateException("Committed transcript does not match the frozen Session history");
        }
        int end = exact.size();
        if (!AgentTranscript.inFlight(exact).pendingToolCallIds().isEmpty()) {
            while (end > first && exact.get(end - 1).role() == MessageRole.TOOL) {
                end--;
            }
            if (end <= first || exact.get(end - 1).role() != MessageRole.ASSISTANT
                    || exact.get(end - 1).toolCalls().isEmpty()) {
                throw new IllegalStateException("Open Tool batch crosses the frozen Session history");
            }
            // The Process retains the open intent. Session is a reusable closed
            // prefix, so cancellation never requires fabricated Tool results.
            end--;
        }
        List<AgentMessage> projected = exact.subList(first, end);
        if (projected.size() > SessionStore.MAX_PAGE_ENTRIES) {
            throw new IllegalStateException("Run Session projection exceeds its message bound");
        }
        if (projected.isEmpty()) {
            return;
        }
        SessionHead head = await(store.head(sessionId));
        if (!head.sessionId().equals(sessionId) || head.version() < baseVersion) {
            throw new IllegalStateException("Session no longer contains its admitted snapshot");
        }
        int existing = (int) Math.min(head.version() - baseVersion, projected.size());
        if (existing > 0) {
            SessionCursor cursor = new SessionCursor(sessionId, head.version(), baseVersion + 1);
            List<SessionEntry> retained = readEntries(store, cursor, existing);
            for (int index = 0; index < existing; index++) {
                SessionEntry entry = retained.get(index);
                if (!entry.runId().equals(runId) || !entry.message().equals(projected.get(index))) {
                    throw new IllegalStateException("Session projection conflicts with the committed Run prefix");
                }
            }
        }
        if (existing == projected.size()) {
            return;
        }
        List<SessionEntry> append = new ArrayList<>();
        for (int index = existing; index < projected.size(); index++) {
            append.add(
                    new SessionEntry(Math.addExact(baseVersion, index + 1L), runId, projected.get(index), acceptedAt,
                            Map.of("boundary", "durable-projection")));
        }
        var commit = await(store.append(sessionId, head.version(), append));
        if (!commit.head().sessionId().equals(sessionId) || commit.head().version() != baseVersion + projected.size()
                || commit.previousVersion() != head.version() || commit.appendedEntryCount() != append.size()) {
            throw new IllegalStateException("Session returned a different projection commit");
        }
    }

    private static List<SessionEntry> readEntries(SessionStore store, SessionCursor cursor, int count) {
        List<SessionEntry> entries = new ArrayList<>();
        while (entries.size() < count) {
            int remaining = count - entries.size();
            SessionPage page = await(store.page(cursor, remaining));
            if (!page.cursor().equals(cursor)) {
                throw new IllegalStateException("Session returned a different immutable snapshot");
            }
            if (page.entries().isEmpty() || page.entries().size() > remaining) {
                throw new IllegalStateException("Session returned an incomplete or oversized page");
            }
            entries.addAll(page.entries());
            if (entries.size() < count) {
                cursor = page.nextCursor().orElseThrow(
                        () -> new IllegalStateException("Session snapshot prefix is incomplete"));
            }
        }
        return List.copyOf(entries);
    }

    private static <T> T await(CompletionStage<T> operation) {
        try {
            return Objects
                .requireNonNull(operation, "Session operation")
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Session projection was interrupted", interrupted);
        } catch (ExecutionException | TimeoutException failure) {
            throw new IllegalStateException("Session projection outcome requires reconciliation", failure);
        }
    }

    @Override
    public String toString() {
        return "DurableAgentSessionBinding[sessionId=" + sessionId + ", baseVersion=" + baseVersion + ", priorMessages="
                + priorMessages.size() + "]";
    }
}
