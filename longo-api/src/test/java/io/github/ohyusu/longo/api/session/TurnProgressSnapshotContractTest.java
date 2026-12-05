package io.github.ohyusu.longo.api.session;

import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class TurnProgressSnapshotContractTest {
    private static final InteractionRef INTERACTION =
            InteractionRef.of(TurnRef.of(SessionRef.of("scope", "session"), "turn"), "interaction");

    @Test
    void waitingCannotBorrowAnInteractionAddedAfterItsSnapshot() throws Exception {
        assertInvalidSnapshot(TurnView.Progress.State.WAITING, List.of(), refs -> refs.add(INTERACTION));
    }

    @Test
    void runningCannotRetainAnInteractionRemovedAfterItsSnapshot() throws Exception {
        assertInvalidSnapshot(TurnView.Progress.State.RUNNING, List.of(INTERACTION), List::clear);
    }

    private static void assertInvalidSnapshot(TurnView.Progress.State state, List<InteractionRef> initial,
            Consumer<List<InteractionRef>> mutateOriginal) throws Exception {
        var snapshotTaken = new CountDownLatch(1);
        var snapshotAllowed = new CountDownLatch(1);
        var interactions = new CopyOnWriteArrayList<InteractionRef>(initial) {
            @Override
            public Iterator<InteractionRef> iterator() {
                Iterator<InteractionRef> captured = super.iterator();
                snapshotTaken.countDown();
                try {
                    if (!snapshotAllowed.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("Interaction snapshot was not released");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("Interaction snapshot was interrupted", interrupted);
                }
                return captured;
            }
        };
        var task = new FutureTask<>(() -> TurnView.Progress.of(
                state, interactions, Optional.empty(), Optional.empty()));
        var worker = new Thread(task, "turn-progress-snapshot");
        worker.start();
        try {
            assertTrue(snapshotTaken.await(5, TimeUnit.SECONDS), "Interaction copy did not capture its iterator");
            mutateOriginal.accept(interactions);
            snapshotAllowed.countDown();
            var failed = assertThrows(ExecutionException.class, () -> task.get(5, TimeUnit.SECONDS));
            var cause = assertInstanceOf(IllegalArgumentException.class, failed.getCause());
            assertEquals("Inconsistent observation declaration", cause.getMessage());
        } finally {
            snapshotAllowed.countDown();
            worker.interrupt();
            worker.join(2_000);
            assertFalse(worker.isAlive(), "Interaction snapshot worker did not terminate");
        }
    }
}
