package io.github.ohyusu.longo.appserver.protocol;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

@Timeout(10)
class SessionListSnapshotContractTest {
    @Test
    void rejectsAnOwnedPageThatGrewPastThePageLimit() throws Exception {
        rejectsChangedSnapshot(sessions(100), values -> values.add(session(100)), "", 101,
                "at most 100");
    }

    @Test
    void rejectsAnOwnedPageThatGrewPastTheReportedTotal() throws Exception {
        rejectsChangedSnapshot(sessions(1), values -> values.add(session(1)), "", 1,
                "totalSessions");
    }

    @Test
    void rejectsAnEmptyOwnedPageWithAContinuationCursor() throws Exception {
        rejectsChangedSnapshot(sessions(1), List::clear, "next_page", 1,
                "empty page cannot continue");
    }

    @Test
    void acceptsStableBoundaryPagesAndOwnsTheirContents() {
        var supplied = new CopyOnWriteArrayList<>(sessions(100));
        var page = new AppProtocol.SessionListResult(supplied, "next_page", 101);
        supplied.clear();
        assertThat(page.sessions()).hasSize(100);
        assertThat(page.totalSessions()).isEqualTo(101);
        assertThat(page.nextCursor()).isEqualTo("next_page");
        assertThatThrownBy(() -> page.sessions().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThat(new AppProtocol.SessionListResult(List.of(), "", 0).sessions()).isEmpty();
        assertThatThrownBy(() -> new AppProtocol.SessionListResult(sessions(101), "", 101))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("at most 100");
    }

    private static void rejectsChangedSnapshot(List<AppProtocol.SessionSummary> initial,
            Consumer<List<AppProtocol.SessionSummary>> mutation, String cursor, int total, String reason)
            throws Exception {
        CountDownLatch copyEntered = new CountDownLatch(1);
        CountDownLatch changed = new CountDownLatch(1);
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        var supplied = new CopyOnWriteArrayList<AppProtocol.SessionSummary>(initial) {
            @Override
            public Object[] toArray() {
                copyEntered.countDown();
                await(changed);
                return super.toArray();
            }
        };
        Thread writer = new Thread(() -> {
            try {
                await(copyEntered);
                mutation.accept(supplied);
            } catch (Throwable failure) {
                workerFailure.set(failure);
            } finally {
                changed.countDown();
            }
        }, "session-list-snapshot-writer");
        Throwable rejected;
        writer.start();
        try {
            rejected = catchThrowable(() -> new AppProtocol.SessionListResult(supplied, cursor, total));
        } finally {
            copyEntered.countDown();
            changed.countDown();
            writer.join(5_000);
            if (writer.isAlive()) {
                writer.interrupt();
                writer.join(1_000);
            }
            assertThat(writer.isAlive()).as("fixture writer exited").isFalse();
        }
        assertThat(workerFailure.get()).as("fixture mutation completed").isNull();
        assertThat(rejected).isInstanceOf(IllegalArgumentException.class).hasMessageContaining(reason);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("Fixture barrier was not reached");
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Fixture barrier was interrupted", failure);
        }
    }

    private static List<AppProtocol.SessionSummary> sessions(int count) {
        return IntStream.range(0, count).mapToObj(SessionListSnapshotContractTest::session).toList();
    }

    private static AppProtocol.SessionSummary session(int number) {
        return new AppProtocol.SessionSummary("session-%03d".formatted(number), "Session",
                "2026-10-28T00:00:00Z", 1, "provider", "model", "", 100,
                AppProtocol.SessionCompletion.COMPLETED, AppProtocol.SessionContinuation.NORMAL, "", 0,
                AppProtocol.ProductTaskOutcome.UNAVAILABLE, AppProtocol.ExecutionEnvironmentKind.LOCAL);
    }
}
