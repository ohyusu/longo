package io.github.ohyusu.longo.harness.session.input;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.session.SessionPage;
import io.github.ohyusu.longo.harness.session.SessionStore;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Thread-safe reference implementation of the Harness Session input inbox.
 */
public final class InMemorySessionInputInbox implements SessionInputInbox {
    private static final int HARD_MAX_ITEMS_PER_SESSION = 10_000;
    private static final int DEFAULT_MAX_ITEMS_PER_SESSION = 1_024;
    private static final int RECONCILIATION_PAGE_SIZE = 100_000;
    private final Clock clock;
    private final int maxItemsPerSession;
    private final Map<SessionId, LinkedHashMap<MessageId, SessionInputItem>> sessions = new LinkedHashMap<>();

    /**
     * Uses the system clock and a bounded 1024-item history per Session.
     */
    public InMemorySessionInputInbox() {
        this(Clock.systemUTC(), DEFAULT_MAX_ITEMS_PER_SESSION, List.of());
    }

    /**
     * Uses an explicit clock with the default per-Session bound.
     *
     * @param clock mutation clock
     */
    public InMemorySessionInputInbox(Clock clock) {
        this(clock, DEFAULT_MAX_ITEMS_PER_SESSION, List.of());
    }

    /**
     * Restores immutable items for an embedding or transactional file wrapper.
     *
     * @param clock mutation clock
     * @param maxItemsPerSession hard capacity for each Session
     * @param restored previously validated authoritative items
     */
    public InMemorySessionInputInbox(Clock clock, int maxItemsPerSession, List<SessionInputItem> restored) {
        this.clock = Objects.requireNonNull(clock, "clock");
        if (maxItemsPerSession < 1 || maxItemsPerSession > HARD_MAX_ITEMS_PER_SESSION) {
            throw new IllegalArgumentException("maxItemsPerSession must be in [1, 10000]");
        }
        this.maxItemsPerSession = maxItemsPerSession;
        for (SessionInputItem item : List.copyOf(Objects.requireNonNull(restored, "restored"))) {
            LinkedHashMap<MessageId, SessionInputItem> items =
                    sessions.computeIfAbsent(item.sessionId(), ignored -> new LinkedHashMap<>());
            if (items.size() >= maxItemsPerSession || items.putIfAbsent(item.message().id(), item) != null) {
                throw new IllegalArgumentException("Restored Session inputs exceed capacity or repeat identity");
            }
        }
        sessions.values().forEach(items -> {
            long previous = 0;
            for (SessionInputItem item : items.values()) {
                if (item.ordinal() <= previous) {
                    throw new IllegalArgumentException("Restored Session input ordinals must increase");
                }
                previous = item.ordinal();
            }
        });
    }

    @Override
    public synchronized void offer(SessionId sessionId, RunId targetRunId, SessionInputPlacement placement,
            AgentMessage message) {
        SessionId exactSession = Objects.requireNonNull(sessionId, "sessionId");
        RunId exactRun = Objects.requireNonNull(targetRunId, "targetRunId");
        SessionInputPlacement exactPlacement = Objects.requireNonNull(placement, "placement");
        AgentMessage exactMessage = requireUser(message);
        LinkedHashMap<MessageId, SessionInputItem> items =
                sessions.computeIfAbsent(exactSession, ignored -> new LinkedHashMap<>());
        SessionInputItem existing = items.get(exactMessage.id());
        if (existing != null) {
            if (existing.targetRunId().equals(exactRun) && existing.placement() == exactPlacement
                    && existing.message().equals(exactMessage) && existing.status() == SessionInputStatus.PENDING) {
                return;
            }
            throw new IllegalStateException("Session input identity is already bound to another fact");
        }
        if (items.size() >= maxItemsPerSession) {
            throw new IllegalStateException("Session input inbox capacity was exhausted");
        }
        long ordinal = items.isEmpty() ? 1L : Math.addExact(last(items).ordinal(), 1L);
        Instant now = clock.instant();
        items.put(exactMessage.id(),
                new SessionInputItem(exactSession, exactRun, exactPlacement, exactMessage, SessionInputStatus.PENDING,
                        ordinal, 1L, now, now));
    }

    @Override
    public synchronized List<AgentMessage> claim(SessionId sessionId, RunId targetRunId,
            SessionInputPlacement placement) {
        LinkedHashMap<MessageId, SessionInputItem> items = items(sessionId);
        if (items == null) {
            return List.of();
        }
        RunId exactRun = Objects.requireNonNull(targetRunId, "targetRunId");
        SessionInputPlacement exactPlacement = Objects.requireNonNull(placement, "placement");
        ArrayList<AgentMessage> claimed = new ArrayList<>();
        Map<MessageId, SessionInputItem> updates = new LinkedHashMap<>();
        for (Map.Entry<MessageId, SessionInputItem> entry : items.entrySet()) {
            SessionInputItem item = entry.getValue();
            if (item.targetRunId().equals(exactRun) && item.placement() == exactPlacement
                    && item.status() == SessionInputStatus.PENDING) {
                SessionInputItem updated =
                        transition(item, SessionInputStatus.CLAIMED, item.placement(), item.message());
                updates.put(entry.getKey(), updated);
                claimed.add(updated.message());
            }
        }
        items.putAll(updates);
        return List.copyOf(claimed);
    }

    @Override
    public synchronized void markConsumed(SessionId sessionId, RunId targetRunId, List<AgentMessage> messages) {
        SessionId exactSession = Objects.requireNonNull(sessionId, "sessionId");
        RunId exactRun = Objects.requireNonNull(targetRunId, "targetRunId");
        List<AgentMessage> exactMessages = List.copyOf(Objects.requireNonNull(messages, "messages"));
        if (exactMessages.isEmpty()) {
            return;
        }
        LinkedHashMap<MessageId, SessionInputItem> items = sessions.get(exactSession);
        Map<MessageId, SessionInputItem> updates = new LinkedHashMap<>();
        for (AgentMessage message : exactMessages) {
            AgentMessage exact = requireUser(message);
            SessionInputItem item = items == null ? null : items.get(exact.id());
            if (item == null || !item.targetRunId().equals(exactRun) || item.status() != SessionInputStatus.CLAIMED
                    || !item.message().equals(exact) || updates.containsKey(exact.id())) {
                throw new IllegalStateException("Only distinct, exact claimed Session inputs can be consumed");
            }
            updates.put(exact.id(), transition(item, SessionInputStatus.CONSUMED, item.placement(), item.message()));
        }
        items.putAll(updates);
    }

    @Override
    public synchronized void settleRun(SessionId sessionId, RunId targetRunId, RunTermination termination) {
        Objects.requireNonNull(termination, "termination");
        LinkedHashMap<MessageId, SessionInputItem> items = items(sessionId);
        if (items == null) {
            return;
        }
        RunId exactRun = Objects.requireNonNull(targetRunId, "targetRunId");
        Map<MessageId, SessionInputItem> updates = new LinkedHashMap<>();
        for (Map.Entry<MessageId, SessionInputItem> entry : items.entrySet()) {
            SessionInputItem item = entry.getValue();
            if (!item.targetRunId().equals(exactRun)) {
                continue;
            }
            SessionInputStatus next = switch (item.status()) {
                case PENDING -> item.placement() == SessionInputPlacement.FOLLOW_UP
                        ? SessionInputStatus.PAUSED
                        : SessionInputStatus.NOT_APPLIED;
                case CLAIMED -> SessionInputStatus.RECONCILING;
                default -> item.status();
            };
            if (next != item.status()) {
                updates.put(entry.getKey(), transition(item, next, item.placement(), item.message()));
            }
        }
        items.putAll(updates);
    }

    @Override
    public synchronized List<SessionInputItem> snapshot(SessionId sessionId) {
        LinkedHashMap<MessageId, SessionInputItem> items = items(sessionId);
        return items == null ? List.of() : List.copyOf(items.values());
    }

    @Override
    public synchronized SessionInputMutationResult replace(SessionId sessionId, MessageId messageId,
            long expectedRevision, AgentMessage replacement) {
        SessionInputItem item = find(sessionId, messageId);
        SessionInputMutationResult rejected = mutationGate(item, expectedRevision, false);
        if (rejected != null) {
            return rejected;
        }
        AgentMessage exact = requireUser(replacement);
        if (!exact.id().equals(item.message().id())) {
            return result(SessionInputMutationOutcome.INVALID_TRANSITION, item);
        }
        SessionInputItem updated = transition(item, item.status(), item.placement(), exact);
        sessions.get(item.sessionId()).put(exact.id(), updated);
        return result(SessionInputMutationOutcome.APPLIED, updated);
    }

    @Override
    public synchronized SessionInputMutationResult discard(SessionId sessionId, MessageId messageId,
            long expectedRevision) {
        SessionInputItem item = find(sessionId, messageId);
        SessionInputMutationResult rejected = mutationGate(item, expectedRevision, true);
        if (rejected != null) {
            return rejected;
        }
        SessionInputItem updated = transition(item, SessionInputStatus.DISCARDED, item.placement(), item.message());
        sessions.get(item.sessionId()).put(item.message().id(), updated);
        return result(SessionInputMutationOutcome.APPLIED, updated);
    }

    @Override
    public synchronized SessionInputMutationResult promote(SessionId sessionId, MessageId messageId,
            long expectedRevision) {
        SessionInputItem item = find(sessionId, messageId);
        if (item == null) {
            return new SessionInputMutationResult(SessionInputMutationOutcome.NOT_FOUND, Optional.empty());
        }
        if (item.status() != SessionInputStatus.PENDING) {
            return result(SessionInputMutationOutcome.NOT_EDITABLE, item);
        }
        if (item.revision() != expectedRevision) {
            return result(SessionInputMutationOutcome.REVISION_CONFLICT, item);
        }
        if (item.placement() != SessionInputPlacement.FOLLOW_UP) {
            return result(SessionInputMutationOutcome.INVALID_TRANSITION, item);
        }
        SessionInputItem updated =
                transition(item, SessionInputStatus.PENDING, SessionInputPlacement.STEERING, item.message());
        sessions.get(item.sessionId()).put(item.message().id(), updated);
        return result(SessionInputMutationOutcome.APPLIED, updated);
    }

    @Override
    public CompletionStage<List<SessionInputItem>> reconcileStoppedRun(SessionId sessionId, RunId targetRunId,
            SessionStore sessionStore) {
        SessionId exactSession = Objects.requireNonNull(sessionId, "sessionId");
        RunId exactRun = Objects.requireNonNull(targetRunId, "targetRunId");
        SessionStore exactStore = Objects.requireNonNull(sessionStore, "sessionStore");
        Map<MessageId, SessionInputItem> candidates = reconciliationCandidates(exactSession, exactRun);
        if (candidates.isEmpty()) {
            return CompletableFuture.completedFuture(snapshot(exactSession));
        }
        return scan(exactStore, SessionCursor.start(exactSession), candidates, new HashSet<>())
            .thenApply(committed -> reconcile(exactSession, exactRun, candidates, committed));
    }

    private synchronized Map<MessageId, SessionInputItem> reconciliationCandidates(SessionId sessionId, RunId targetRunId) {
        LinkedHashMap<MessageId, SessionInputItem> items = sessions.get(sessionId);
        if (items == null) {
            return Map.of();
        }
        LinkedHashMap<MessageId, SessionInputItem> candidates = new LinkedHashMap<>();
        for (SessionInputItem item : items.values()) {
            if (item.targetRunId().equals(targetRunId)
                    && switch (item.status()) {
                case PENDING, CLAIMED, RECONCILING -> true;
                default -> false;
            }) {
                candidates.put(item.message().id(), item);
            }
        }
        return Map.copyOf(candidates);
    }

    private synchronized List<SessionInputItem> reconcile(SessionId sessionId, RunId targetRunId,
            Map<MessageId, SessionInputItem> candidates, Set<MessageId> committed) {
        LinkedHashMap<MessageId, SessionInputItem> items = sessions.get(sessionId);
        if (items == null) {
            return List.of();
        }
        Map<MessageId, SessionInputItem> updates = new LinkedHashMap<>();
        for (Map.Entry<MessageId, SessionInputItem> candidate : candidates.entrySet()) {
            SessionInputItem item = items.get(candidate.getKey());
            if (item == null || !item.targetRunId().equals(targetRunId) || item.revision() != candidate.getValue().revision()
                    || switch (item.status()) {
                case PENDING, CLAIMED, RECONCILING -> false;
                default -> true;
            }) {
                continue;
            }
            SessionInputStatus next = committed.contains(candidate.getKey())
                    ? SessionInputStatus.CONSUMED
                    : item.placement() == SessionInputPlacement.FOLLOW_UP
                    ? SessionInputStatus.PAUSED
                    : SessionInputStatus.NOT_APPLIED;
            updates.put(candidate.getKey(), transition(item, next, item.placement(), item.message()));
        }
        items.putAll(updates);
        return List.copyOf(items.values());
    }

    private static CompletionStage<Set<MessageId>> scan(SessionStore store, SessionCursor cursor,
            Map<MessageId, SessionInputItem> wanted, Set<MessageId> found) {
        final class Scan {
            final CompletableFuture<Set<MessageId>> result = new CompletableFuture<>();
            final AtomicInteger work = new AtomicInteger();
            SessionCursor next = cursor;
            volatile SessionPage completed;
            volatile Throwable failure;

            void drain() {
                // Inline page completions enqueue work; they never recursively request another page.
                if (work.getAndIncrement() != 0) return;
                do {
                    try {
                        if (failure != null) {
                            result.completeExceptionally(failure);
                            return;
                        }
                        SessionPage page = completed;
                        completed = null;
                        if (page != null) {
                            SessionCursor observed = page.cursor();
                            // A self-consistent page is evidence only for the exact requested cursor.
                            if (!observed.sessionId().equals(next.sessionId())
                                    || observed.nextSequence() != next.nextSequence()
                                    || next.bound() && observed.snapshotVersion() != next.snapshotVersion()) {
                                throw new IllegalStateException("Session store returned a page outside the requested cursor");
                            }
                            for (SessionEntry entry : page.entries()) {
                                SessionInputItem candidate = wanted.get(entry.message().id());
                                if (candidate != null && entry.runId().equals(candidate.targetRunId())
                                        && entry.message().equals(candidate.message())) {
                                    found.add(entry.message().id());
                                }
                            }
                            if (page.nextCursor().isEmpty()) {
                                result.complete(Set.copyOf(found));
                                return;
                            }
                            next = page.nextCursor().orElseThrow();
                        }
                        Objects.requireNonNull(store.page(next, RECONCILIATION_PAGE_SIZE), "Session page stage")
                                .whenComplete((value, error) -> {
                                    completed = value;
                                    failure = error != null ? error : value == null
                                            ? new NullPointerException("Session store returned no page") : null;
                                    drain();
                                });
                    } catch (Throwable rejected) {
                        result.completeExceptionally(rejected);
                        return;
                    }
                } while (work.decrementAndGet() != 0);
            }
        }
        Scan scan = new Scan();
        scan.drain();
        return scan.result;
    }

    private SessionInputMutationResult mutationGate(SessionInputItem item, long expectedRevision,
            boolean allowNotApplied) {
        if (item == null) {
            return new SessionInputMutationResult(SessionInputMutationOutcome.NOT_FOUND, Optional.empty());
        }
        if (item.status() != SessionInputStatus.PENDING && item.status() != SessionInputStatus.PAUSED
                && !(allowNotApplied && item.status() == SessionInputStatus.NOT_APPLIED)) {
            return result(SessionInputMutationOutcome.NOT_EDITABLE, item);
        }
        if (item.revision() != expectedRevision) {
            return result(SessionInputMutationOutcome.REVISION_CONFLICT, item);
        }
        return null;
    }

    private SessionInputItem transition(SessionInputItem item, SessionInputStatus status,
            SessionInputPlacement placement, AgentMessage message) {
        Instant now = clock.instant();
        if (now.isBefore(item.updatedAt())) {
            now = item.updatedAt();
        }
        return new SessionInputItem(item.sessionId(), item.targetRunId(), placement, message, status, item.ordinal(),
                Math.addExact(item.revision(), 1L), item.createdAt(), now);
    }

    private static SessionInputMutationResult result(SessionInputMutationOutcome outcome, SessionInputItem item) {
        return new SessionInputMutationResult(outcome, Optional.of(item));
    }

    private synchronized SessionInputItem find(SessionId sessionId, MessageId messageId) {
        LinkedHashMap<MessageId, SessionInputItem> items = items(sessionId);
        return items == null ? null : items.get(Objects.requireNonNull(messageId, "messageId"));
    }

    private LinkedHashMap<MessageId, SessionInputItem> items(SessionId sessionId) {
        return sessions.get(Objects.requireNonNull(sessionId, "sessionId"));
    }

    private static AgentMessage requireUser(AgentMessage message) {
        AgentMessage exact = Objects.requireNonNull(message, "message");
        if (exact.role() != MessageRole.USER) {
            throw new IllegalArgumentException("Session input message must have USER role");
        }
        return exact;
    }

    private static SessionInputItem last(LinkedHashMap<MessageId, SessionInputItem> items) {
        SessionInputItem last = null;
        for (SessionInputItem item : items.values()) {
            last = item;
        }
        return Objects.requireNonNull(last, "last item");
    }
}
