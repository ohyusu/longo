package io.github.ohyusu.longo.harness.session.input;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.harness.session.InMemorySessionStore;
import io.github.ohyusu.longo.harness.session.SessionAppendRejectedException;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.session.SessionCommit;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import io.github.ohyusu.longo.harness.session.SessionHead;
import io.github.ohyusu.longo.harness.session.SessionPage;
import io.github.ohyusu.longo.harness.session.SessionStore;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.ArrayList;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InMemorySessionInputInboxTest {
    private static final SessionId SESSION = SessionId.of("session-input");
    private static final RunId RUN = RunId.of("run-input");
    private static final Instant NOW = Instant.parse("2026-08-17T00:00:00Z");

    @Test
    void editPromoteClaimAndConsumePreserveExactOccurrenceIdentity() {
        InMemorySessionInputInbox inbox = inbox();
        AgentMessage first = user("first", "original");
        AgentMessage second = user("second", "later");
        inbox.offer(SESSION, RUN, SessionInputPlacement.FOLLOW_UP, first);
        inbox.offer(SESSION, RUN, SessionInputPlacement.FOLLOW_UP, second);

        SessionInputItem original = inbox.snapshot(SESSION).get(0);
        AgentMessage edited = user("first", "edited");
        assertThat(inbox.replace(SESSION, first.id(), original.revision(), edited).outcome())
            .isEqualTo(SessionInputMutationOutcome.APPLIED);
        SessionInputItem afterEdit = inbox.snapshot(SESSION).get(0);
        assertThat(inbox.promote(SESSION, first.id(), afterEdit.revision()).outcome())
            .isEqualTo(SessionInputMutationOutcome.APPLIED);
        SessionInputItem pendingSecond = inbox.snapshot(SESSION).get(1);
        assertThat(inbox.discard(SESSION, second.id(), pendingSecond.revision()).outcome())
            .isEqualTo(SessionInputMutationOutcome.APPLIED);

        List<AgentMessage> claimed = inbox.claim(SESSION, RUN, SessionInputPlacement.STEERING);
        assertThat(claimed).containsExactly(edited);
        assertThat(inbox
            .replace(SESSION, first.id(), inbox.snapshot(SESSION).get(0).revision(), user("first", "too late"))
            .outcome())
            .isEqualTo(SessionInputMutationOutcome.NOT_EDITABLE);

        inbox.markConsumed(SESSION, RUN, claimed);
        assertThat(inbox.snapshot(SESSION))
            .extracting(SessionInputItem::status)
            .containsExactly(SessionInputStatus.CONSUMED, SessionInputStatus.DISCARDED);
        assertThat(inbox.snapshot(SESSION).get(0).message().id()).isEqualTo(first.id());
    }

    @Test
    void repeatedConsumptionIdentityRejectsTheEntireBatch() {
        var inbox = inbox();
        AgentMessage first = user("first", "first claimed input");
        AgentMessage second = user("second", "second claimed input");
        inbox.offer(SESSION, RUN, SessionInputPlacement.STEERING, first);
        inbox.offer(SESSION, RUN, SessionInputPlacement.STEERING, second);
        var claimed = inbox.claim(SESSION, RUN, SessionInputPlacement.STEERING);
        var before = inbox.snapshot(SESSION);

        assertThatThrownBy(() -> inbox.markConsumed(SESSION, RUN, List.of(first, second, first)))
            .isInstanceOf(IllegalStateException.class);
        assertThat(inbox.snapshot(SESSION)).isEqualTo(before);

        inbox.markConsumed(SESSION, RUN, claimed);
        assertThat(inbox.snapshot(SESSION)).extracting(SessionInputItem::status)
            .containsExactly(SessionInputStatus.CONSUMED, SessionInputStatus.CONSUMED);
        assertThat(inbox.snapshot(SESSION)).extracting(SessionInputItem::revision)
            .containsExactly(3L, 3L);
    }

    @Test
    void failedBatchTransitionsLeaveAllInputOccurrencesUnchanged() {
        for (SessionInputStatus status : List.of(SessionInputStatus.PENDING, SessionInputStatus.CLAIMED,
                SessionInputStatus.RECONCILING)) {
            AgentMessage first = user("first", "first input");
            AgentMessage second = user("second", "second input");
            var restored = List.of(
                    new SessionInputItem(SESSION, RUN, SessionInputPlacement.STEERING, first, status, 1L, 2L, NOW, NOW),
                    new SessionInputItem(SESSION, RUN, SessionInputPlacement.STEERING, second, status, 2L, 2L, NOW, NOW));
            var clock = new Clock() {
                private final AtomicInteger observations = new AtomicInteger();

                @Override
                public java.time.ZoneId getZone() { return ZoneOffset.UTC; }

                @Override
                public Clock withZone(java.time.ZoneId zone) { throw new UnsupportedOperationException(); }

                @Override
                public Instant instant() {
                    if (observations.incrementAndGet() == 2) {
                        throw new IllegalStateException("transition clock failed");
                    }
                    return NOW;
                }
            };
            var inbox = new InMemorySessionInputInbox(clock, 10, restored);

            switch (status) {
                case PENDING -> assertThatThrownBy(() -> inbox.claim(SESSION, RUN, SessionInputPlacement.STEERING))
                    .isInstanceOf(IllegalStateException.class).hasMessage("transition clock failed");
                case CLAIMED -> assertThatThrownBy(() -> inbox.markConsumed(SESSION, RUN, List.of(first, second)))
                    .isInstanceOf(IllegalStateException.class).hasMessage("transition clock failed");
                case RECONCILING -> assertThatThrownBy(() -> inbox.reconcileStoppedRun(SESSION, RUN,
                        new InMemorySessionStore()).toCompletableFuture().join())
                    .hasCauseInstanceOf(IllegalStateException.class);
                default -> throw new AssertionError(status);
            }
            assertThat(inbox.snapshot(SESSION)).isEqualTo(restored);
        }
    }

    @Test
    void failedSettlementDoesNotPartiallyChangeTheRunInputs() {
        var restored = List.of(
                new SessionInputItem(SESSION, RUN, SessionInputPlacement.STEERING, user("first", "pending"),
                        SessionInputStatus.PENDING, 1L, 1L, NOW, NOW),
                new SessionInputItem(SESSION, RUN, SessionInputPlacement.FOLLOW_UP, user("second", "claimed"),
                        SessionInputStatus.CLAIMED, 2L, Long.MAX_VALUE, NOW, NOW));
        var inbox = new InMemorySessionInputInbox(Clock.fixed(NOW, ZoneOffset.UTC), 10, restored);

        assertThatThrownBy(() -> inbox.settleRun(SESSION, RUN, RunTermination.CANCELLED))
            .isInstanceOf(ArithmeticException.class);
        assertThat(inbox.snapshot(SESSION)).isEqualTo(restored);
    }

    @Test
    void stoppedRunUsesExactSessionOccurrenceToReconcileClaims() {
        InMemorySessionInputInbox inbox = inbox();
        AgentMessage committedSteer = user("committed", "apply now");
        AgentMessage absentFollowUp = user("paused", "afterward");
        inbox.offer(SESSION, RUN, SessionInputPlacement.STEERING, committedSteer);
        inbox.offer(SESSION, RUN, SessionInputPlacement.FOLLOW_UP, absentFollowUp);
        assertThat(inbox.claim(SESSION, RUN, SessionInputPlacement.STEERING)).containsExactly(committedSteer);
        inbox.settleRun(SESSION, RUN, RunTermination.HOST_FAILURE);

        assertThat(inbox.snapshot(SESSION))
            .extracting(SessionInputItem::status)
            .containsExactly(SessionInputStatus.RECONCILING, SessionInputStatus.PAUSED);

        InMemorySessionStore sessions = new InMemorySessionStore();
        sessions
            .append(SESSION, 0, List.of(new SessionEntry(1, RUN, committedSteer, NOW, Map.of())))
            .toCompletableFuture()
            .join();
        List<SessionInputItem> reconciled =
                inbox.reconcileStoppedRun(SESSION, RUN, sessions).toCompletableFuture().join();

        assertThat(reconciled)
            .extracting(SessionInputItem::status)
            .containsExactly(SessionInputStatus.CONSUMED, SessionInputStatus.PAUSED);
    }

    @Test
    void restartProvesUncommittedSteeringWasNotApplied() {
        InMemorySessionInputInbox inbox = inbox();
        inbox.offer(SESSION, RUN, SessionInputPlacement.STEERING, user("not_applied", "change direction"));

        List<SessionInputItem> reconciled =
                inbox.reconcileStoppedRun(SESSION, RUN, new InMemorySessionStore()).toCompletableFuture().join();

        assertThat(reconciled).singleElement().extracting(SessionInputItem::status).isEqualTo(
                SessionInputStatus.NOT_APPLIED);
    }

    @Test
    void reconciliationDoesNotConsumeSameMessageIdentityFromAnotherRun() {
        InMemorySessionInputInbox inbox = inbox();
        InMemorySessionStore sessions = new InMemorySessionStore();
        AgentMessage message = user("reused", "same exact content");
        sessions.append(SESSION, 0, List.of(new SessionEntry(1, RunId.of("earlier-run"), message, NOW, Map.of())))
            .toCompletableFuture().join();
        inbox.offer(SESSION, RUN, SessionInputPlacement.STEERING, message);
        assertThat(inbox.claim(SESSION, RUN, SessionInputPlacement.STEERING)).containsExactly(message);
        assertThatThrownBy(() -> sessions.append(SESSION, 1,
                List.of(new SessionEntry(2, RUN, message, NOW, Map.of()))).toCompletableFuture().join())
            .hasCauseInstanceOf(SessionAppendRejectedException.class);
        inbox.settleRun(SESSION, RUN, RunTermination.HOST_FAILURE);

        var reconciled = inbox.reconcileStoppedRun(SESSION, RUN, sessions).toCompletableFuture().join();

        assertThat(reconciled).singleElement().satisfies(item -> {
            assertThat(item.status()).isEqualTo(SessionInputStatus.NOT_APPLIED);
            assertThat(item.targetRunId()).isEqualTo(RUN);
            assertThat(item.message()).isEqualTo(message);
        });
        assertThat(sessions.head(SESSION).toCompletableFuture().join().version()).isEqualTo(1);
    }

    @Test
    void reconciliationDoesNotConsumeDifferentMessageContentInTheSameRun() {
        InMemorySessionInputInbox inbox = inbox();
        InMemorySessionStore sessions = new InMemorySessionStore();
        AgentMessage previous = user("reused", "previous content");
        AgentMessage replacement = user("reused", "different requested content");
        sessions.append(SESSION, 0, List.of(new SessionEntry(1, RUN, previous, NOW, Map.of())))
            .toCompletableFuture().join();
        inbox.offer(SESSION, RUN, SessionInputPlacement.FOLLOW_UP, replacement);
        assertThat(inbox.claim(SESSION, RUN, SessionInputPlacement.FOLLOW_UP)).containsExactly(replacement);
        assertThatThrownBy(() -> sessions.append(SESSION, 1,
                List.of(new SessionEntry(2, RUN, replacement, NOW, Map.of()))).toCompletableFuture().join())
            .hasCauseInstanceOf(SessionAppendRejectedException.class);
        inbox.settleRun(SESSION, RUN, RunTermination.HOST_FAILURE);

        var reconciled = inbox.reconcileStoppedRun(SESSION, RUN, sessions).toCompletableFuture().join();

        assertThat(reconciled).singleElement().satisfies(item -> {
            assertThat(item.status()).isEqualTo(SessionInputStatus.PAUSED);
            assertThat(item.message()).isEqualTo(replacement);
        });
        assertThat(sessions.head(SESSION).toCompletableFuture().join().version()).isEqualTo(1);
    }

    @Test
    void reconciliationConsumesTheExactMessageCommittedByItsTargetRun() {
        InMemorySessionInputInbox inbox = inbox();
        InMemorySessionStore sessions = new InMemorySessionStore();
        AgentMessage message = user("original", "exact committed content");
        inbox.offer(SESSION, RUN, SessionInputPlacement.FOLLOW_UP, message);
        assertThat(inbox.claim(SESSION, RUN, SessionInputPlacement.FOLLOW_UP)).containsExactly(message);
        sessions.append(SESSION, 0, List.of(new SessionEntry(1, RUN, message, NOW, Map.of())))
            .toCompletableFuture().join();
        inbox.settleRun(SESSION, RUN, RunTermination.HOST_FAILURE);

        var reconciled = inbox.reconcileStoppedRun(SESSION, RUN, sessions).toCompletableFuture().join();

        assertThat(reconciled).singleElement().satisfies(item -> {
            assertThat(item.status()).isEqualTo(SessionInputStatus.CONSUMED);
            assertThat(item.targetRunId()).isEqualTo(RUN);
            assertThat(item.message()).isEqualTo(message);
        });
    }

    @Test
    void editAndClaimRaceHasOnlyLinearizedOutcomes() throws Exception {
        var racers = Executors.newFixedThreadPool(2);
        try {
            for (int iteration = 0; iteration < 200; iteration++) {
                InMemorySessionInputInbox inbox = inbox();
                AgentMessage original = user("race_" + iteration, "original");
                AgentMessage edited = user("race_" + iteration, "edited");
                inbox.offer(SESSION, RUN, SessionInputPlacement.FOLLOW_UP, original);
                long revision = inbox.snapshot(SESSION).get(0).revision();
                CountDownLatch start = new CountDownLatch(1);
                var mutation = racers.submit(() -> {
                    start.await();
                    return inbox.replace(SESSION, original.id(), revision, edited);
                });
                var claim = racers.submit(() -> {
                    start.await();
                    return inbox.claim(SESSION, RUN, SessionInputPlacement.FOLLOW_UP);
                });
                start.countDown();

                SessionInputMutationResult result = mutation.get(1, TimeUnit.SECONDS);
                List<AgentMessage> claimed = claim.get(1, TimeUnit.SECONDS);
                assertThat(claimed).hasSize(1);
                if (result.outcome() == SessionInputMutationOutcome.APPLIED) {
                    assertThat(claimed).containsExactly(edited);
                } else {
                    assertThat(result.outcome()).isEqualTo(SessionInputMutationOutcome.NOT_EDITABLE);
                    assertThat(claimed).containsExactly(original);
                }
            }
        } finally {
            racers.shutdownNow();
        }
    }

    @Test
    void reconciliationReadsDeepSynchronousPartialPagesWithoutGrowingStack() throws Exception {
        AgentMessage wanted = user("deep-original", "exact committed input");
        var inbox = stopped(wanted);
        var entries = new ArrayList<SessionEntry>();
        for (int sequence = 1; sequence <= 12_000; sequence++) {
            AgentMessage message = sequence == 12_000 ? wanted
                    : AgentMessage.assistant(MessageId.of("history-" + sequence), "earlier", List.of());
            entries.add(new SessionEntry(sequence, RUN, message, NOW, Map.of()));
        }
        var calls = new AtomicInteger();
        SessionStore store = new ReadOnlyStore() {
            public CompletionStage<SessionPage> page(SessionCursor cursor, int maximum) {
                calls.incrementAndGet();
                assertThat(maximum).isEqualTo(SessionStore.MAX_PAGE_ENTRIES);
                return CompletableFuture.completedFuture(partial(cursor, entries));
            }
        };
        var reconciled = inbox.reconcileStoppedRun(SESSION, RUN, store).toCompletableFuture()
                .get(5, TimeUnit.SECONDS);
        assertThat(calls.get()).isEqualTo(entries.size());
        assertThat(reconciled).singleElement().satisfies(item -> {
            assertThat(item.status()).isEqualTo(SessionInputStatus.CONSUMED);
            assertThat(item.message()).isEqualTo(wanted);
            assertThat(item.targetRunId()).isEqualTo(RUN);
        });
    }

    @Test
    void reconciliationAwaitsEachAsyncPageInTheOriginalSnapshot() throws Exception {
        AgentMessage wanted = user("async-original", "last input");
        var inbox = stopped(wanted);
        var entries = List.of(
                new SessionEntry(1, RUN, AgentMessage.assistant(MessageId.of("prior-1"), "one", List.of()), NOW, Map.of()),
                new SessionEntry(2, RUN, AgentMessage.assistant(MessageId.of("prior-2"), "two", List.of()), NOW, Map.of()),
                new SessionEntry(3, RUN, wanted, NOW, Map.of()));
        var requested = new ArrayList<SessionCursor>();
        var first = new CompletableFuture<SessionPage>();
        var second = new CompletableFuture<SessionPage>();
        SessionStore store = new ReadOnlyStore() {
            public CompletionStage<SessionPage> page(SessionCursor cursor, int maximum) {
                requested.add(cursor);
                return switch (requested.size()) {
                    case 1 -> first;
                    case 2 -> second;
                    case 3 -> CompletableFuture.completedFuture(partial(cursor, entries));
                    default -> throw new AssertionError("Read beyond the original snapshot");
                };
            }
        };
        var result = inbox.reconcileStoppedRun(SESSION, RUN, store).toCompletableFuture();
        assertThat(requested).containsExactly(SessionCursor.start(SESSION));
        assertThat(result.isDone()).isFalse();
        first.complete(partial(requested.get(0), entries));
        assertThat(requested).containsExactly(SessionCursor.start(SESSION), new SessionCursor(SESSION, 3, 2));
        assertThat(result.isDone()).isFalse();
        assertThat(inbox.snapshot(SESSION).get(0).status()).isEqualTo(SessionInputStatus.RECONCILING);
        second.complete(partial(requested.get(1), entries));
        assertThat(result.get(5, TimeUnit.SECONDS).get(0).status()).isEqualTo(SessionInputStatus.CONSUMED);
        assertThat(requested).containsExactly(SessionCursor.start(SESSION),
                new SessionCursor(SESSION, 3, 2), new SessionCursor(SESSION, 3, 3));
    }

    @Test
    void failedPageCannotPartiallyConsumeAnAlreadyFoundOriginalInput() {
        for (boolean synchronous : List.of(false, true)) {
            AgentMessage wanted = user("found-before-failure", "exact input");
            var inbox = stopped(wanted);
            var entries = List.of(new SessionEntry(1, RUN, wanted, NOW, Map.of()),
                    new SessionEntry(2, RUN, AgentMessage.assistant(MessageId.of("later"), "tail", List.of()), NOW, Map.of()));
            var failure = new IllegalStateException("Original journal read failed");
            var calls = new AtomicInteger();
            SessionStore store = new ReadOnlyStore() {
                public CompletionStage<SessionPage> page(SessionCursor cursor, int maximum) {
                    if (calls.incrementAndGet() == 1) return CompletableFuture.completedFuture(partial(cursor, entries));
                    if (synchronous) throw failure;
                    return CompletableFuture.failedFuture(failure);
                }
            };
            var result = inbox.reconcileStoppedRun(SESSION, RUN, store).toCompletableFuture();
            assertThatThrownBy(result::join).hasCause(failure);
            assertThat(calls.get()).isEqualTo(2);
            assertThat(inbox.snapshot(SESSION).get(0).status()).isEqualTo(SessionInputStatus.RECONCILING);
        }
    }

    @Test
    void nullPageFailsWithoutHangingOrSettlingTheClaim() {
        var inbox = stopped(user("null-page", "unproven"));
        SessionStore store = new ReadOnlyStore() {
            public CompletionStage<SessionPage> page(SessionCursor cursor, int maximum) {
                return CompletableFuture.completedFuture(null);
            }
        };
        assertThatThrownBy(() -> inbox.reconcileStoppedRun(SESSION, RUN, store).toCompletableFuture()
                .get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(NullPointerException.class);
        assertThat(inbox.snapshot(SESSION).get(0).status()).isEqualTo(SessionInputStatus.RECONCILING);
    }

    @Test
    void reconciliationRejectsAnotherSessionsSelfConsistentPage() {
        AgentMessage wanted = user("other-session-original", "same run and exact input");
        var inbox = stopped(wanted);
        var before = inbox.snapshot(SESSION);
        SessionId other = SessionId.of("other-session");
        SessionStore store = new ReadOnlyStore() {
            public CompletionStage<SessionPage> page(SessionCursor cursor, int maximum) {
                return CompletableFuture.completedFuture(new SessionPage(new SessionHead(other, 1),
                        new SessionCursor(other, 1, 1),
                        List.of(new SessionEntry(1, RUN, wanted, NOW, Map.of())), Optional.empty()));
            }
        };

        assertThatThrownBy(() -> inbox.reconcileStoppedRun(SESSION, RUN, store).toCompletableFuture().join())
                .hasCauseInstanceOf(IllegalStateException.class);
        assertThat(inbox.snapshot(SESSION)).isEqualTo(before);
    }

    @Test
    void reconciliationRejectsPageThatSkipsTheRequestedSequence() {
        AgentMessage wanted = user("skipped-original", "committed before returned page");
        var inbox = stopped(wanted);
        var before = inbox.snapshot(SESSION);
        var tail = AgentMessage.assistant(MessageId.of("skipping-tail"), "later", List.of());
        var entries = List.of(new SessionEntry(1, RUN, wanted, NOW, Map.of()),
                new SessionEntry(2, RUN, tail, NOW, Map.of()));
        SessionStore store = new ReadOnlyStore() {
            public CompletionStage<SessionPage> page(SessionCursor cursor, int maximum) {
                return CompletableFuture.completedFuture(partial(new SessionCursor(SESSION, 2, 2), entries));
            }
        };

        assertThatThrownBy(() -> inbox.reconcileStoppedRun(SESSION, RUN, store).toCompletableFuture().join())
                .hasCauseInstanceOf(IllegalStateException.class);
        assertThat(inbox.snapshot(SESSION)).isEqualTo(before);
    }

    @Test
    void laterSnapshotDriftCannotPartiallySettleFoundOrAbsentInputs() {
        AgentMessage found = user("found-before-drift", "exact input on first page");
        AgentMessage absentSteering = user("absent-steering", "unproven steering");
        AgentMessage absentFollowUp = user("absent-follow-up", "unproven follow-up");
        var inbox = inbox();
        inbox.offer(SESSION, RUN, SessionInputPlacement.STEERING, found);
        inbox.offer(SESSION, RUN, SessionInputPlacement.STEERING, absentSteering);
        inbox.offer(SESSION, RUN, SessionInputPlacement.FOLLOW_UP, absentFollowUp);
        inbox.claim(SESSION, RUN, SessionInputPlacement.STEERING);
        inbox.claim(SESSION, RUN, SessionInputPlacement.FOLLOW_UP);
        inbox.settleRun(SESSION, RUN, RunTermination.HOST_FAILURE);
        var before = inbox.snapshot(SESSION);
        var tail = AgentMessage.assistant(MessageId.of("drift-tail"), "later", List.of());
        var entries = List.of(new SessionEntry(1, RUN, found, NOW, Map.of()),
                new SessionEntry(2, RUN, tail, NOW, Map.of()),
                new SessionEntry(3, RUN, AgentMessage.assistant(MessageId.of("drift-last"), "last", List.of()),
                        NOW, Map.of()));
        var calls = new AtomicInteger();
        SessionStore store = new ReadOnlyStore() {
            public CompletionStage<SessionPage> page(SessionCursor cursor, int maximum) {
                if (calls.incrementAndGet() == 1) {
                    return CompletableFuture.completedFuture(partial(cursor, entries));
                }
                assertThat(cursor).isEqualTo(new SessionCursor(SESSION, 3, 2));
                assertThat(inbox.snapshot(SESSION)).isEqualTo(before);
                return CompletableFuture.completedFuture(new SessionPage(new SessionHead(SESSION, 2),
                        new SessionCursor(SESSION, 2, 2), List.of(entries.get(1)), Optional.empty()));
            }
        };

        assertThatThrownBy(() -> inbox.reconcileStoppedRun(SESSION, RUN, store).toCompletableFuture().join())
                .hasCauseInstanceOf(IllegalStateException.class);
        assertThat(calls.get()).isEqualTo(2);
        assertThat(inbox.snapshot(SESSION)).isEqualTo(before);
    }

    private static InMemorySessionInputInbox stopped(AgentMessage wanted) {
        var inbox = inbox();
        inbox.offer(SESSION, RUN, SessionInputPlacement.STEERING, wanted);
        inbox.claim(SESSION, RUN, SessionInputPlacement.STEERING);
        inbox.settleRun(SESSION, RUN, RunTermination.CANCELLED);
        return inbox;
    }

    private static SessionPage partial(SessionCursor cursor, List<SessionEntry> entries) {
        SessionCursor bound = cursor.bound() ? cursor : cursor.bind(entries.size());
        int at = Math.toIntExact(bound.nextSequence() - 1);
        Optional<SessionCursor> next = at + 1 == entries.size() ? Optional.empty()
                : Optional.of(new SessionCursor(SESSION, bound.snapshotVersion(), at + 2L));
        return new SessionPage(new SessionHead(SESSION, entries.size()), bound,
                List.of(entries.get(at)), next);
    }

    private abstract static class ReadOnlyStore implements SessionStore {
        public CompletionStage<SessionHead> head(SessionId session) { throw new AssertionError("Page chooses snapshot"); }
        public CompletionStage<SessionCommit> append(SessionId session, long expected, List<SessionEntry> entries) {
            throw new AssertionError("Reconciliation must only read");
        }
    }

    private static InMemorySessionInputInbox inbox() {
        return new InMemorySessionInputInbox(Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static AgentMessage user(String id, String text) {
        return AgentMessage.user(MessageId.of(id), text);
    }
}
