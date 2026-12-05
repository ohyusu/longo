package io.github.ohyusu.longo.session.file;

import io.github.ohyusu.longo.harness.session.SessionAppendRejectedException;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.AbstractList;
import java.util.Iterator;
import static io.github.ohyusu.longo.session.file.FileSessionFixtures.*;
import static io.github.ohyusu.longo.session.file.FileIo.Point.LOCK_OPEN;
import static org.assertj.core.api.Assertions.assertThat;

class FileSessionStoreInputBoundContractTest {
    @TempDir
    Path directory;

    @Test
    void declaredOversizedBatchIsRejectedBeforeIterationAllocationOrLocks() {
        ObservedEntries entries = new ObservedEntries(100_001);
        FileBFaults io = new FileBFaults();
        var store = new FileSessionStore(directory, MAX_SESSION_BYTES, io, new FileBFaults.Reports());
        Throwable rejected = failure(() -> store.append(SESSION_ID, 0, entries).toCompletableFuture().join());
        assertThat(rejected).isInstanceOf(SessionAppendRejectedException.class);
        assertThat(((SessionAppendRejectedException) rejected).reasonCode()).isEqualTo("session.capacity-entries");
        assertThat(entries.iteratorCreated).isFalse();
        assertThat(entries.nextCount).isZero();
        assertThat(io.beforeCount(LOCK_OPEN)).isZero();
    }

    @Test
    void misleadingSmallSizeOnlyProbesHasNextAfterTheLastAllowedElement() {
        ObservedEntries entries = new ObservedEntries(1);
        FileBFaults io = new FileBFaults();
        var store = new FileSessionStore(directory, MAX_SESSION_BYTES, io, new FileBFaults.Reports());
        Throwable rejected = failure(() -> store.append(SESSION_ID, 0, entries).toCompletableFuture().join());
        assertThat(rejected).isInstanceOf(SessionAppendRejectedException.class);
        assertThat(((SessionAppendRejectedException) rejected).reasonCode()).isEqualTo("session.capacity-entries");
        assertThat(entries.nextCount).isEqualTo(100_000);
        assertThat(entries.lastHasNextIndex).isEqualTo(100_000);
        assertThat(io.beforeCount(LOCK_OPEN)).isZero();
    }

    private static final class ObservedEntries extends AbstractList<SessionEntry> {
        final int declaredSize;
        boolean iteratorCreated;
        int nextCount;
        int lastHasNextIndex = -1;

        ObservedEntries(int declaredSize) {
            this.declaredSize = declaredSize;
        }

        @Override
        public int size() {
            return declaredSize;
        }

        @Override
        public SessionEntry get(int index) {
            throw new AssertionError("unexpected indexed copy");
        }

        @Override
        public Object[] toArray() {
            throw new AssertionError("bulk copy must not trust a hostile list");
        }

        @Override
        public <T> T[] toArray(T[] target) {
            throw new AssertionError("bulk copy must not trust a hostile list");
        }

        @Override
        public Iterator<SessionEntry> iterator() {
            iteratorCreated = true;
            return new Iterator<>() {
                @Override
                public boolean hasNext() {
                    lastHasNextIndex = nextCount;
                    return true;
                }

                @Override
                public SessionEntry next() {
                    if (nextCount == 100_000) {
                        throw new AssertionError("consumed the forbidden excess element");
                    }
                    nextCount++;
                    return entry(nextCount, "m" + nextCount, "");
                }
            };
        }
    }
}
