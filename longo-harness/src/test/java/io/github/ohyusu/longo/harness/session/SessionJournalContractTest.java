package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.core.interpreter.CausalCommitException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Assertions;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.harness.session.SessionCommit;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionHead;
import io.github.ohyusu.longo.harness.session.SessionPage;
import io.github.ohyusu.longo.harness.session.SessionStore;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SessionJournalContractTest {
    private static final SessionId SESSION_ID = SessionId.of("session_1");

    @Test
    void initialCursorSelectsExactlyOneSnapshotVersion() {
        SessionCursor initial = SessionCursor.start(SESSION_ID);
        SessionCursor bound = initial.bind(2);

        assertThat(initial.bound()).isFalse();
        assertThat(bound.bound()).isTrue();
        assertThat(bound.snapshotVersion()).isEqualTo(2);
        assertThat(bound.nextSequence()).isEqualTo(1);
        assertThat(bound.bind(2)).isSameAs(bound);
        assertThatThrownBy(() -> bound.bind(3))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("already bound");
    }

    @Test
    void bindingRequiresACommittedSnapshotVersion() {
        SessionCursor initial = SessionCursor.start(SESSION_ID);
        assertThat(initial.bind(0).bound()).isTrue();
        assertThatThrownBy(() -> initial.bind(SessionCursor.UNBOUND_VERSION))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> initial.bind(-2)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> initial.bind(Long.MAX_VALUE)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void cursorsAndHeadsRejectUnrepresentableJournalPositions() {
        assertThatThrownBy(() -> new SessionCursor(SESSION_ID, SessionCursor.UNBOUND_VERSION, 2))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SessionCursor(SESSION_ID, 2, 4)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SessionHead(SESSION_ID, Long.MAX_VALUE))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Long.MAX_VALUE - 1");
    }

    @Test
    void pagesProveContiguousProgressAndImmutableCompletion() {
        SessionHead head = new SessionHead(SESSION_ID, 2);
        SessionCursor first = new SessionCursor(SESSION_ID, 2, 1);
        SessionCursor second = new SessionCursor(SESSION_ID, 2, 2);
        SessionPage page = new SessionPage(head, first, List.of(entry(1, "one")), Optional.of(second));

        assertThat(page.complete()).isFalse();
        assertThat(page.nextCursor()).contains(second);
        assertThatThrownBy(() -> page.entries().add(entry(2, "two"))).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> new SessionPage(head, first, List.of(entry(1, "one")), Optional.empty()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("complete the snapshot");
        assertThatThrownBy(() -> new SessionPage(head, first, List.of(), Optional.of(first)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("advance the cursor");
        assertThatThrownBy(() -> new SessionPage(new SessionHead(SESSION_ID, 1), new SessionCursor(SESSION_ID, 1, 1),
                Collections.nCopies(SessionStore.MAX_PAGE_ENTRIES + 1, entry(1, "one")), Optional.empty()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("at most 100000");
        assertThat(new SessionPage(head, second, List.of(entry(2, "two")), Optional.empty()).complete()).isTrue();
    }

    @Test
    void commitProofCannotDisagreeWithItsBoundary() {
        SessionCommit commit = new SessionCommit(new SessionHead(SESSION_ID, 5), 3, 2);

        assertThat(commit.previousVersion()).isEqualTo(3);
        assertThat(commit.appendedEntryCount()).isEqualTo(2);
        assertThatThrownBy(() -> new SessionCommit(new SessionHead(SESSION_ID, 4), 3, 2))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("does not match");
    }

    @Test
    void appendResultShapeCannotCarryPriorJournalHistory() {
        assertThat(Arrays
            .stream(SessionCommit.class.getRecordComponents())
            .map(component -> component.getName())
            .toList())
            .containsExactly("head", "previousVersion", "appendedEntryCount");
    }

    @Test
    void cancellationBeforeAppendRemainsCancellationAndDoesNotDispatch() {
        Clock clock = Clock.fixed(Instant.parse("2026-08-22T00:00:00Z"), ZoneOffset.UTC);
        InMemorySessionStore store = new InMemorySessionStore();
        SessionCausalCommitter committer = new SessionCausalCommitter(SESSION_ID, store, RunId.of("cancelled_run"),
                clock.instant().plusSeconds(5), () -> true, clock, new SessionBoundaryInvoker(Runnable::run), List.of());

        assertThatThrownBy(() -> committer.commitInput(List.of(AgentMessage.user(MessageId.of("cancelled_input"),
                "must not persist"))))
            .isExactlyInstanceOf(AgentCancellationException.class);
        assertThat(store.head(SESSION_ID).toCompletableFuture().join().version()).isZero();
    }

    @Test
    void expiredQueuedAppendIsKnownNotDispatchedAndCannotPersistLater() {
        Clock clock = Clock.fixed(Instant.parse("2026-08-22T00:00:00Z"), ZoneOffset.UTC);
        InMemorySessionStore store = new InMemorySessionStore();
        AtomicReference<Runnable> queued = new AtomicReference<>();
        SessionCausalCommitter committer = new SessionCausalCommitter(SESSION_ID, store, RunId.of("expired_run"),
                clock.instant().minusSeconds(1), () -> false, clock, new SessionBoundaryInvoker(queued::set), List.of());

        var failure = Assertions.assertThrows(
                CausalCommitException.class,
                () -> committer.commitInput(List.of(AgentMessage.user(MessageId.of("expired_input"), "must not persist"))));

        assertThat(queued.get()).isNotNull();
        queued.get().run();
        assertThat(store.head(SESSION_ID).toCompletableFuture().join().version()).isZero();
        assertThat(failure.outcomeUnknown()).isFalse();
        assertThat(failure.reasonCode()).isEqualTo("session.append-not-dispatched");
    }

    @Test
    void expiredStartedAppendWithoutCommitObservationRemainsUnknown() {
        Clock clock = Clock.fixed(Instant.parse("2026-08-22T00:00:00Z"), ZoneOffset.UTC);
        InMemorySessionStore persisted = new InMemorySessionStore();
        CompletableFuture<SessionCommit> unobserved = new CompletableFuture<>();
        SessionStore store = new SessionStore() {
            @Override
            public CompletionStage<SessionPage> page(SessionCursor cursor, int maxEntries) {
                return persisted.page(cursor, maxEntries);
            }

            @Override
            public CompletionStage<SessionCommit> append(
                    SessionId sessionId, long expectedVersion, List<SessionEntry> entries) {
                persisted.append(sessionId, expectedVersion, entries).toCompletableFuture().join();
                return unobserved;
            }
        };
        SessionCausalCommitter committer = new SessionCausalCommitter(SESSION_ID, store, RunId.of("started_run"),
                clock.instant().minusSeconds(1), () -> false, clock, new SessionBoundaryInvoker(Runnable::run), List.of());

        var failure = Assertions.assertThrows(
                CausalCommitException.class,
                () -> committer.commitInput(List.of(AgentMessage.user(MessageId.of("started_input"), "persisted"))));

        assertThat(persisted.head(SESSION_ID).toCompletableFuture().join().version()).isEqualTo(1);
        assertThat(unobserved).isCancelled();
        assertThat(failure.outcomeUnknown()).isTrue();
        assertThat(failure.reasonCode()).isEqualTo("session.append-outcome-unknown");
    }

    @Test
    void completedAppendProofWinsLateCancellationAndStopsTheNextAppend() {
        Clock clock = Clock.fixed(Instant.parse("2026-08-22T00:00:00Z"), ZoneOffset.UTC);
        InMemorySessionStore persisted = new InMemorySessionStore();
        var cancelled = new AtomicBoolean();
        var appends = new AtomicInteger();
        SessionStore store = new SessionStore() {
            @Override
            public CompletionStage<SessionPage> page(SessionCursor cursor, int maxEntries) {
                return persisted.page(cursor, maxEntries);
            }

            @Override
            public CompletionStage<SessionCommit> append(
                    SessionId sessionId, long expectedVersion, List<SessionEntry> entries) {
                appends.incrementAndGet();
                SessionCommit proof = persisted.append(sessionId, expectedVersion, entries).toCompletableFuture().join();
                cancelled.set(true);
                return CompletableFuture.completedFuture(proof);
            }
        };
        SessionCausalCommitter committer = new SessionCausalCommitter(SESSION_ID, store, RunId.of("completed_run"),
                clock.instant().plusSeconds(5), cancelled::get, clock, new SessionBoundaryInvoker(Runnable::run), List.of());

        committer.commitInput(List.of(AgentMessage.user(MessageId.of("completed_input"), "persisted")));

        assertThat(persisted.head(SESSION_ID).toCompletableFuture().join().version()).isEqualTo(1);
        assertThatThrownBy(() -> committer.commitInput(
                List.of(AgentMessage.user(MessageId.of("next_input"), "must not persist"))))
            .isExactlyInstanceOf(AgentCancellationException.class);
        assertThat(appends).hasValue(1);
        assertThat(persisted.head(SESSION_ID).toCompletableFuture().join().version()).isEqualTo(1);
    }

    @Test
    void appendProofCompletedDuringCancellationObservationStillWins() {
        Clock clock = Clock.fixed(Instant.parse("2026-08-22T00:00:00Z"), ZoneOffset.UTC);
        InMemorySessionStore persisted = new InMemorySessionStore();
        var pending = new CompletableFuture<SessionCommit>();
        var committed = new AtomicReference<SessionCommit>();
        var observations = new AtomicInteger();
        SessionStore store = new SessionStore() {
            @Override
            public CompletionStage<SessionPage> page(SessionCursor cursor, int maxEntries) {
                return persisted.page(cursor, maxEntries);
            }

            @Override
            public CompletionStage<SessionCommit> append(
                    SessionId sessionId, long expectedVersion, List<SessionEntry> entries) {
                committed.set(persisted.append(sessionId, expectedVersion, entries).toCompletableFuture().join());
                return pending;
            }
        };
        SessionCausalCommitter committer = new SessionCausalCommitter(SESSION_ID, store, RunId.of("racing_run"),
                clock.instant().plusSeconds(5), () -> {
                    if (observations.incrementAndGet() == 1) return false;
                    pending.complete(committed.get());
                    return true;
                }, clock, new SessionBoundaryInvoker(Runnable::run), List.of());

        committer.commitInput(List.of(AgentMessage.user(MessageId.of("racing_input"), "persisted")));

        assertThat(observations).hasValue(2);
        assertThat(pending).isCompletedWithValue(committed.get());
        assertThat(persisted.head(SESSION_ID).toCompletableFuture().join().version()).isEqualTo(1);
    }

    @Test
    void completedAppendRejectionRemainsKnownDespiteLateCancellation() {
        Clock clock = Clock.fixed(Instant.parse("2026-08-22T00:00:00Z"), ZoneOffset.UTC);
        InMemorySessionStore persisted = new InMemorySessionStore();
        var cancelled = new AtomicBoolean();
        SessionStore store = new SessionStore() {
            @Override
            public CompletionStage<SessionPage> page(SessionCursor cursor, int maxEntries) {
                return persisted.page(cursor, maxEntries);
            }

            @Override
            public CompletionStage<SessionCommit> append(
                    SessionId sessionId, long expectedVersion, List<SessionEntry> entries) {
                cancelled.set(true);
                return CompletableFuture.failedFuture(
                        new SessionAppendRejectedException("session.test-rejected", "Append was rejected before commit"));
            }
        };
        SessionCausalCommitter committer = new SessionCausalCommitter(SESSION_ID, store, RunId.of("rejected_run"),
                clock.instant().plusSeconds(5), cancelled::get, clock, new SessionBoundaryInvoker(Runnable::run), List.of());

        var failure = Assertions.assertThrows(
                CausalCommitException.class,
                () -> committer.commitInput(List.of(AgentMessage.user(MessageId.of("rejected_input"), "not persisted"))));

        assertThat(failure.outcomeUnknown()).isFalse();
        assertThat(failure.reasonCode()).isEqualTo("session.test-rejected");
        assertThat(persisted.head(SESSION_ID).toCompletableFuture().join().version()).isZero();
    }

    @Test
    void completedAppendProofWinsAnElapsedDeadline() {
        Clock clock = Clock.fixed(Instant.parse("2026-08-22T00:00:00Z"), ZoneOffset.UTC);
        InMemorySessionStore persisted = new InMemorySessionStore();
        SessionCausalCommitter committer = new SessionCausalCommitter(SESSION_ID, persisted,
                RunId.of("completed_deadline_run"), clock.instant().minusSeconds(1), () -> false,
                clock, new SessionBoundaryInvoker(Runnable::run), List.of());

        committer.commitInput(List.of(AgentMessage.user(MessageId.of("completed_deadline_input"), "persisted")));

        assertThat(persisted.head(SESSION_ID).toCompletableFuture().join().version()).isEqualTo(1);
    }

    private static SessionEntry entry(long sequence, String text) {
        return new SessionEntry(sequence, RunId.of("run_1"),
                AgentMessage.user(MessageId.of("message_" + sequence), text), Instant.EPOCH, Map.of());
    }
}
