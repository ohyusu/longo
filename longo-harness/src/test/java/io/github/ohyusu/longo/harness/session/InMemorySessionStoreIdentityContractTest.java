package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import java.time.Instant;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

class InMemorySessionStoreIdentityContractTest {
    private static final String DUPLICATE = "session.duplicate-message-id";
    private static final String PRIVATE_ID = "private-message-identity-42";
    private static final String PRIVATE_TEXT = "private-message-content-43";

    @Test
    void rejectsDifferentMessagesWithTheSameIdentityInOneBatch() {
        var store = new InMemorySessionStore();
        var session = SessionId.of("batch-duplicate");

        assertDuplicate(() -> append(store, session, 0,
                List.of(entry(1, PRIVATE_ID, PRIVATE_TEXT), entry(2, PRIVATE_ID, "different-private-content"))));

        assertEmpty(store, session);
    }

    @Test
    void identicalContentDoesNotMakeHistoricalIdentityReuseIdempotent() {
        var store = new InMemorySessionStore();
        var session = SessionId.of("historical-identical");
        SessionEntry original = entry(1, PRIVATE_ID, PRIVATE_TEXT);
        append(store, session, 0, List.of(original));

        assertDuplicate(() -> append(store, session, 1, List.of(entry(2, PRIVATE_ID, PRIVATE_TEXT))));

        assertHistory(store, session, List.of(original));
    }

    @Test
    void historicalIdentityCannotBeOverwrittenWithDifferentContent() {
        var store = new InMemorySessionStore();
        var session = SessionId.of("historical-changed");
        SessionEntry original = entry(1, PRIVATE_ID, PRIVATE_TEXT);
        append(store, session, 0, List.of(original));

        assertDuplicate(() -> append(store, session, 1, List.of(entry(2, PRIVATE_ID, "replacement"))));

        assertHistory(store, session, List.of(original));
    }

    @Test
    void duplicateRejectionPrecedesPayloadCapacityAndLeaksNeitherFactsNorIdentity() {
        var store = new InMemorySessionStore(1, 3, 1_024);
        var session = SessionId.of("atomic-duplicate");
        SessionEntry original = entry(1, PRIVATE_ID, PRIVATE_TEXT);
        append(store, session, 0, List.of(original));

        assertDuplicate(() -> append(store, session, 1,
                List.of(entry(2, "fresh-after-failure", "x".repeat(10_000)), entry(3, PRIVATE_ID, PRIVATE_TEXT))));
        assertHistory(store, session, List.of(original));

        SessionEntry second = entry(2, "fresh-after-failure", "small");
        SessionEntry third = entry(3, "third", "small");
        SessionCommit proof = append(store, session, 1, List.of(second, third));
        assertThat(proof).isEqualTo(new SessionCommit(new SessionHead(session, 3), 1, 2));
        assertHistory(store, session, List.of(original, second, third));
    }

    @Test
    void rejectedFirstBatchDoesNotConsumeTheOnlySessionSlot() {
        var store = new InMemorySessionStore(1, 3, 1_024);
        var rejected = SessionId.of("rejected-first-session");
        var accepted = SessionId.of("accepted-second-session");

        assertDuplicate(() -> append(store, rejected, 0,
                List.of(entry(1, PRIVATE_ID, PRIVATE_TEXT), entry(2, PRIVATE_ID, "another"))));
        SessionEntry only = entry(1, PRIVATE_ID, "permitted-in-distinct-session");
        append(store, accepted, 0, List.of(only));

        assertEmpty(store, rejected);
        assertHistory(store, accepted, List.of(only));
    }

    @Test
    void distinctSessionsAndCopiedHistoryMayReuseTheSameMessageIdentities() {
        var store = new InMemorySessionStore(3, 6, 4_096);
        var source = SessionId.of("source-session");
        var fork = SessionId.of("fork-session");
        var unrelated = SessionId.of("unrelated-session");
        List<SessionEntry> original = List.of(entry(1, "shared-one", "one"), entry(2, "shared-two", "two"));
        append(store, source, 0, original);
        append(store, fork, 0, page(store, source).entries());
        List<SessionEntry> different =
                List.of(entry(1, "shared-one", "different-one"), entry(2, "shared-two", "different-two"));
        append(store, unrelated, 0, different);

        assertHistory(store, source, original);
        assertHistory(store, fork, original);
        assertHistory(store, unrelated, different);
    }

    @Test
    void malformedUtf16IdentitiesRemainDistinctFromEachOtherAndQuestionMark() {
        var store = new InMemorySessionStore();
        var session = SessionId.of("exact-identities");
        String[] identities = {"\uD800", "\uD801", "\uDC00", "?"};
        List<SessionEntry> expected = List.of(entry(1, identities[0], "high-one"), entry(2, identities[1], "high-two"),
                entry(3, identities[2], "low"), entry(4, identities[3], "literal-question-mark"));
        append(store, session, 0, expected);

        assertHistory(store, session, expected);
        assertThat(page(store, session).entries())
            .extracting(value -> value.message().id().value())
            .containsExactly(identities);
        for (String identity : identities) {
            assertRejected(() -> append(store, session, 4, List.of(entry(5, identity, "repeat"))), DUPLICATE);
        }
        assertHistory(store, session, expected);
    }

    @Test
    void oversizedDeclaredSizeIsRejectedBeforeAnyElementAccessOrCasCheck() {
        var store = new InMemorySessionStore(1, 2, 1_024);
        var session = SessionId.of("oversized-declaration");
        var source = new ObservedList(3, List.of());

        assertRejected(() -> append(store, session, 7, source), "session.capacity-entries");

        assertThat(source.iteratorCalls).isZero();
        assertThat(source.nextCalls).isZero();
        assertThat(source.hasNextCalls).isZero();
        assertEmpty(store, session);
        append(store, session, 0, List.of(entry(1, "still-free", "small")));
    }

    @Test
    void underreportedSizeCannotMakeTheCopyReadBeyondTheEntryBound() {
        var store = new InMemorySessionStore(1, 2, 1_024);
        var session = SessionId.of("underreported-too-large");
        var source = new ObservedList(0,
                List.of(entry(1, "first", "one"), entry(2, "second", "two"), entry(3, "must-not-be-read", "three")));

        assertRejected(() -> append(store, session, 0, source), "session.capacity-entries");

        assertThat(source.iteratorCalls).isEqualTo(1);
        assertThat(source.nextCalls).isEqualTo(2);
        assertThat(source.lastHasNextIndex).isEqualTo(2);
        assertEmpty(store, session);
        List<SessionEntry> retry = List.of(entry(1, "first", "one"), entry(2, "second", "two"));
        append(store, session, 0, retry);
        assertHistory(store, session, retry);
    }

    @Test
    void exactlyBoundedIteratorIsCopiedWithoutTrustingSizeOrCallingToArray() {
        var store = new InMemorySessionStore(1, 2, 1_024);
        var session = SessionId.of("underreported-exactly-bounded");
        List<SessionEntry> expected = List.of(entry(1, "first", "one"), entry(2, "second", "two"));
        var source = new ObservedList(0, expected);

        SessionCommit proof = append(store, session, 0, source);

        assertThat(source.iteratorCalls).isEqualTo(1);
        assertThat(source.nextCalls).isEqualTo(2);
        assertThat(source.lastHasNextIndex).isEqualTo(2);
        assertThat(proof).isEqualTo(new SessionCommit(new SessionHead(session, 2), 0, 2));
        assertHistory(store, session, expected);
    }

    @Test
    void lateNullRejectsTheWholeBatchWithoutReservingEarlierIdentities() {
        var store = new InMemorySessionStore(1, 2, 1_024);
        var session = SessionId.of("late-null");
        SessionEntry first = entry(1, "reusable-after-null", "small");

        assertThat(failure(() -> append(store, session, 0, Arrays.asList(first, null))))
            .isInstanceOf(NullPointerException.class);

        assertEmpty(store, session);
        append(store, session, 0, List.of(first));
        assertHistory(store, session, List.of(first));
    }

    @Test
    void nullParametersDoNotConsumeSessionCapacity() {
        var store = new InMemorySessionStore(1, 1, 1_024);
        var session = SessionId.of("after-null-parameters");
        SessionEntry only = entry(1, "valid", "small");

        assertThat(failure(() -> append(store, null, 0, List.of(only)))).isInstanceOf(NullPointerException.class);
        assertThat(failure(() -> append(store, session, 0, null))).isInstanceOf(NullPointerException.class);

        assertEmpty(store, session);
        append(store, session, 0, List.of(only));
        assertHistory(store, session, List.of(only));
    }

    @Test
    void emptyBatchChecksCasButCreatesNoFactsOrSession() {
        var store = new InMemorySessionStore(1, 1, 1_024);
        var empty = SessionId.of("empty-session");
        var real = SessionId.of("real-session");

        assertThat(append(store, empty, 0, List.of())).isEqualTo(new SessionCommit(new SessionHead(empty, 0), 0, 0));
        assertThat(failure(() -> append(store, empty, 1, List.of()))).isInstanceOf(SessionConflictException.class);
        SessionEntry only = entry(1, "only", "small");
        append(store, real, 0, List.of(only));
        assertThat(failure(() -> append(store, real, 0, List.of()))).isInstanceOf(SessionConflictException.class);
        assertThat(append(store, real, 1, List.of())).isEqualTo(new SessionCommit(new SessionHead(real, 1), 1, 0));

        assertEmpty(store, empty);
        assertHistory(store, real, List.of(only));
    }

    @Test
    void changingTheSourceListAfterAppendCannotRewriteCommittedHistory() {
        var store = new InMemorySessionStore();
        var session = SessionId.of("defensive-input-list");
        SessionEntry first = entry(1, "first", "original");
        SessionEntry second = entry(2, "second", "original");
        var source = new ArrayList<>(List.of(first, second));
        append(store, session, 0, source);

        source.set(0, entry(1, "replacement", "mutated"));
        source.clear();

        assertHistory(store, session, List.of(first, second));
        List<SessionEntry> retained = page(store, session).entries();
        assertThatThrownBy(retained::clear).isInstanceOf(UnsupportedOperationException.class);
        assertHistory(store, session, List.of(first, second));
    }

    @Test
    void payloadCapacityRejectionDoesNotReserveTheMessageIdentity() {
        var store = new InMemorySessionStore(1, 2, 1_024);
        var session = SessionId.of("payload-capacity");

        assertRejected(() -> append(store, session, 0, List.of(entry(1, "reusable", "x".repeat(10_000)))),
                "session.capacity-characters");
        assertEmpty(store, session);
        SessionEntry retry = entry(1, "reusable", "small");
        append(store, session, 0, List.of(retry));

        assertHistory(store, session, List.of(retry));
    }

    @Test
    void globalEntryCapacityRejectsTheWholeBatchWithoutReservingItsIdentities() {
        var store = new InMemorySessionStore(2, 3, 4_096);
        var first = SessionId.of("global-capacity-first");
        var second = SessionId.of("global-capacity-second");
        SessionEntry original = entry(1, "original", "one");
        SessionEntry other = entry(1, "other", "two");
        append(store, first, 0, List.of(original));
        append(store, second, 0, List.of(other));

        assertRejected(() -> append(store, first, 1,
                        List.of(entry(2, "reusable", "three"), entry(3, "too-many", "four"))),
                "session.capacity-entries");
        assertHistory(store, first, List.of(original));
        assertHistory(store, second, List.of(other));
        SessionEntry retry = entry(2, "reusable", "three");
        append(store, first, 1, List.of(retry));

        assertHistory(store, first, List.of(original, retry));
        assertHistory(store, second, List.of(other));
    }

    @Test
    void rejectedNewSessionDoesNotReserveIdentityInTheExistingSession() {
        var store = new InMemorySessionStore(1, 2, 1_024);
        var first = SessionId.of("only-allowed-session");
        var rejected = SessionId.of("over-session-capacity");
        SessionEntry original = entry(1, "original", "one");
        append(store, first, 0, List.of(original));

        assertRejected(() -> append(store, rejected, 0, List.of(entry(1, "reusable", "two"))),
                "session.capacity-sessions");
        assertEmpty(store, rejected);
        SessionEntry retry = entry(2, "reusable", "two");
        append(store, first, 1, List.of(retry));

        assertHistory(store, first, List.of(original, retry));
    }

    @Test
    void casThenSequenceValidationPrecedeDuplicateIdentityValidation() {
        var store = new InMemorySessionStore();
        var session = SessionId.of("failure-precedence");
        SessionEntry original = entry(1, PRIVATE_ID, PRIVATE_TEXT);
        append(store, session, 0, List.of(original));

        assertThat(failure(() -> append(store, session, 0, List.of(entry(1, PRIVATE_ID, PRIVATE_TEXT)))))
            .isInstanceOf(SessionConflictException.class);
        assertThat(failure(() -> append(store, session, 1, List.of(entry(3, PRIVATE_ID, PRIVATE_TEXT)))))
            .isInstanceOf(IllegalArgumentException.class);

        assertHistory(store, session, List.of(original));
    }

    @Test
    @Timeout(15)
    void concurrentCasHasOneWinnerAndDoesNotReserveTheLosersIdentity() throws Exception {
        var store = new InMemorySessionStore(1, 2, 1_024);
        var session = SessionId.of("concurrent-cas");
        SessionEntry left = entry(1, "left", "left-content");
        SessionEntry right = entry(1, "right", "right-content");
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<Object> leftResult = workers.submit(() -> raceAppend(store, session, left, ready, start));
            Future<Object> rightResult = workers.submit(() -> raceAppend(store, session, right, ready, start));
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            Object leftOutcome = leftResult.get(5, TimeUnit.SECONDS);
            Object rightOutcome = rightResult.get(5, TimeUnit.SECONDS);
            List<Object> outcomes = List.of(leftOutcome, rightOutcome);
            assertThat(outcomes.stream().filter(SessionCommit.class::isInstance).count()).isEqualTo(1);
            assertThat(outcomes.stream().filter(SessionConflictException.class::isInstance).count()).isEqualTo(1);
            SessionEntry winner = leftOutcome instanceof SessionCommit ? left : right;
            SessionEntry loser = leftOutcome instanceof SessionCommit ? right : left;
            assertHistory(store, session, List.of(winner));
            SessionEntry retry = entry(2, loser.message().id().value(), loser.message().requireTextOnly());
            append(store, session, 1, List.of(retry));
            assertHistory(store, session, List.of(winner, retry));
        } finally {
            start.countDown();
            workers.shutdownNow();
            assertThat(workers.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void rejectedDuplicateAndLaterAppendDoNotChangeAnExistingPageSnapshot() {
        var store = new InMemorySessionStore();
        var session = SessionId.of("snapshot-after-rejection");
        SessionEntry first = entry(1, "first", "one");
        SessionEntry second = entry(2, "second", "two");
        append(store, session, 0, List.of(first, second));
        SessionPage initial = store.page(SessionCursor.start(session), 1).toCompletableFuture().join();

        assertRejected(() -> append(store, session, 2, List.of(entry(3, "second", "repeat"))), DUPLICATE);
        SessionEntry third = entry(3, "third", "three");
        append(store, session, 2, List.of(third));
        SessionPage continuation = store.page(initial.nextCursor().orElseThrow(), 1).toCompletableFuture().join();

        assertThat(initial.head()).isEqualTo(new SessionHead(session, 2));
        assertThat(initial.entries()).containsExactly(first);
        assertThat(continuation.head()).isEqualTo(initial.head());
        assertThat(continuation.entries()).containsExactly(second);
        assertThat(continuation.complete()).isTrue();
        assertHistory(store, session, List.of(first, second, third));
    }

    private static Object raceAppend(InMemorySessionStore store, SessionId session, SessionEntry value,
            CountDownLatch ready, CountDownLatch start) throws InterruptedException {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS)) {
            throw new AssertionError("Race start was not released");
        }
        try {
            return append(store, session, 0, List.of(value));
        } catch (CompletionException failure) {
            return failure.getCause();
        } catch (SessionConflictException failure) {
            return failure;
        }
    }

    private static SessionEntry entry(long sequence, String messageId, String text) {
        return new SessionEntry(sequence, RunId.of("identity-run"), AgentMessage.user(MessageId.of(messageId), text),
                Instant.EPOCH, Map.of());
    }

    private static SessionCommit append(InMemorySessionStore store, SessionId session, long expectedVersion,
            List<SessionEntry> entries) {
        return store.append(session, expectedVersion, entries).toCompletableFuture().join();
    }

    private static SessionPage page(InMemorySessionStore store, SessionId session) {
        return store.page(SessionCursor.start(session), 100).toCompletableFuture().join();
    }

    private static void assertEmpty(InMemorySessionStore store, SessionId session) {
        assertHistory(store, session, List.of());
    }

    private static void assertHistory(InMemorySessionStore store, SessionId session, List<SessionEntry> expected) {
        SessionHead head = store.head(session).toCompletableFuture().join();
        SessionPage page = page(store, session);
        assertThat(head).isEqualTo(new SessionHead(session, expected.size()));
        assertThat(page.head()).isEqualTo(head);
        assertThat(page.entries()).containsExactlyElementsOf(expected);
        assertThat(page.complete()).isTrue();
    }

    private static Throwable failure(Runnable operation) {
        Throwable failure = catchThrowable(operation::run);
        assertThat(failure).as("The contract requires rejection").isNotNull();
        return failure instanceof CompletionException ? failure.getCause() : failure;
    }

    private static void assertRejected(Runnable operation, String reason) {
        Throwable failure = failure(operation);
        assertThat(failure).isInstanceOf(SessionAppendRejectedException.class);
        assertThat(((SessionAppendRejectedException) failure).reasonCode()).isEqualTo(reason);
    }

    private static void assertDuplicate(Runnable operation) {
        Throwable failure = failure(operation);
        assertThat(failure).isInstanceOf(SessionAppendRejectedException.class);
        assertThat(((SessionAppendRejectedException) failure).reasonCode()).isEqualTo(DUPLICATE);
        assertThat(failure.getMessage()).doesNotContain(PRIVATE_ID, PRIVATE_TEXT, "different-private-content");
        assertThat(failure.getCause()).isNull();
        assertThat(failure.getSuppressed()).isEmpty();
    }

    /**
     * A finite list with observable copying, independent from the store's implementation.
     */
    private static final class ObservedList extends AbstractList<SessionEntry> {
        private final int declaredSize;
        private final List<SessionEntry> actual;
        private int iteratorCalls;
        private int hasNextCalls;
        private int lastHasNextIndex = -1;
        private int nextCalls;

        private ObservedList(int declaredSize, List<SessionEntry> actual) {
            this.declaredSize = declaredSize;
            this.actual = actual;
        }

        @Override
        public int size() {
            return declaredSize;
        }

        @Override
        public SessionEntry get(int index) {
            throw new AssertionError("Input copying must not use indexed access");
        }

        @Override
        public Object[] toArray() {
            throw new AssertionError("Input copying must not use toArray");
        }

        @Override
        public <T> T[] toArray(T[] target) {
            throw new AssertionError("Input copying must not use typed toArray");
        }

        @Override
        public Iterator<SessionEntry> iterator() {
            iteratorCalls++;
            return new Iterator<>() {
                private int index;

                @Override
                public boolean hasNext() {
                    hasNextCalls++;
                    lastHasNextIndex = index;
                    return index < actual.size();
                }

                @Override
                public SessionEntry next() {
                    nextCalls++;
                    if (index >= actual.size()) {
                        throw new NoSuchElementException();
                    }
                    return actual.get(index++);
                }
            };
        }
    }
}
