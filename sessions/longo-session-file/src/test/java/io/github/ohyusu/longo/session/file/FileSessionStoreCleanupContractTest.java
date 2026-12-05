package io.github.ohyusu.longo.session.file;

import io.github.ohyusu.longo.harness.session.SessionCursor;
import io.github.ohyusu.longo.harness.session.SessionCommit;
import io.github.ohyusu.longo.harness.session.SessionConflictException;
import io.github.ohyusu.longo.harness.session.SessionId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import static io.github.ohyusu.longo.session.file.FileSessionFixtures.*;
import static io.github.ohyusu.longo.session.file.FileIo.Point.*;
import static org.assertj.core.api.Assertions.assertThat;

class FileSessionStoreCleanupContractTest {
    @TempDir
    Path directory;

    private void initial(Path root) throws Exception {
        write(root, SESSION_ID, version5Record(SESSION_ID, 1, "m", "hello") + "\n");
    }

    private FileSessionStore store(Path root, FileBFaults io, FileBFaults.Reports reports) {
        return new FileSessionStore(root, MAX_SESSION_BYTES, io, reports);
    }

    private SessionCommit append(FileSessionStore store) {
        return store.append(SESSION_ID, 1, List.of(entry(2, "m2", "second"))).toCompletableFuture().join();
    }

    private static void assertOriginalCommit(SessionCommit commit) {
        assertThat(commit.head().sessionId()).isEqualTo(SESSION_ID);
        assertThat(commit.head().version()).isEqualTo(2);
        assertThat(commit.previousVersion()).isEqualTo(1);
        assertThat(commit.appendedEntryCount()).isEqualTo(1);
    }

    @Test
    void cleanupFailureAfterHeadPageOrEmptyAppendIsStorageFailureWithoutCommitAmbiguity() throws Exception {
        for (int operation = 0; operation < 3; operation++) {
            Path root = directory.resolve("read-cleanup-" + operation);
            initial(root);
            FileBFaults io = new FileBFaults();
            io.failBefore = LOCK_RELEASE;
            var store = store(root, io, new FileBFaults.Reports());
            int selected = operation;
            fileCode("session.storage-failed", () -> {
                if (selected == 0) {
                    store.head(SESSION_ID).toCompletableFuture().join();
                } else if (selected == 1) {
                    store.page(SessionCursor.start(SESSION_ID), 1).toCompletableFuture().join();
                } else {
                    store.append(SESSION_ID, 1, List.of()).toCompletableFuture().join();
                }
            });
            assertThat(new FileSessionStore(root).head(SESSION_ID).toCompletableFuture().join().version()).isEqualTo(1);
        }
    }

    @Test
    void releaseFailureFollowedByNormalCloseDoesNotPoisonOrEraseCommit() throws Exception {
        int index = 0;
        for (boolean after : List.of(false, true)) {
            Path root = directory.resolve("release-" + index++);
            initial(root);
            FileBFaults io = new FileBFaults();
            if (after) {
                io.failAfter = LOCK_RELEASE;
            } else {
                io.failBefore = LOCK_RELEASE;
            }
            FileBFaults.Reports reports = new FileBFaults.Reports();
            assertOriginalCommit(append(store(root, io, reports)));
            assertThat(io.beforeCount(LOCK_CLOSE)).isEqualTo(1);
            assertThat(reports.values).anySatisfy(report -> assertThat(report.committed()).isTrue());
            assertThat(new FileSessionStore(root).head(SESSION_ID).toCompletableFuture().join().version()).isEqualTo(2);
        }
    }

    @Test
    void closeAfterHookFailureKeepsTrustedCompletionAndDoesNotPoison() throws Exception {
        initial(directory);
        FileBFaults io = new FileBFaults();
        io.failAfter = LOCK_CLOSE;
        FileBFaults.Reports reports = new FileBFaults.Reports();
        reports.throwRuntime = true;
        assertOriginalCommit(append(store(directory, io, reports)));
        assertThat(reports.values).isNotEmpty();
        assertThat(new FileSessionStore(directory).head(SESSION_ID).toCompletableFuture().join().version()).isEqualTo(2);
    }

    @Test
    void closedFlagAndLaterNormalNoopCannotResolveUncertainRetirement() throws Exception {
        int index = 0;
        for (boolean releaseAlsoFails : List.of(false, true)) {
            Path root = directory.resolve("uncertain-" + index++);
            initial(root);
            LockIo io = new LockIo();
            if (releaseAlsoFails) {
                io.failBefore = LOCK_RELEASE;
            }
            FileBFaults.Reports reports = new FileBFaults.Reports();
            try {
                assertOriginalCommit(append(store(root, io, reports)));
                assertThat(io.channel.isOpen()).isFalse();
                assertThat(io.channel.delegate.isOpen()).isTrue();
                assertThat(io.lock.isValid()).isEqualTo(releaseAlsoFails);
                assertThat(io.channel.closeAttempts).isEqualTo(1);
                // AbstractInterruptibleChannel returns normally without implCloseChannel.
                io.channel.close();
                assertThat(io.channel.closeAttempts).isEqualTo(1);
                FileBFaults secondIo = new FileBFaults();
                fileCode("session.lock-recovery-required", () -> store(root, secondIo, new FileBFaults.Reports())
                    .head(SESSION_ID)
                    .toCompletableFuture()
                    .join());
                assertThat(secondIo.beforeCount(LOCK_OPEN)).isZero();
                fileCode("session.lock-recovery-required", () -> new FileSessionStore(root)
                    .head(SESSION_ID)
                    .toCompletableFuture()
                    .join());
                assertThat(reports.values).anySatisfy(report -> assertThat(report.committed()).isTrue());
            } finally {
                io.closeUnderlyingForTestOnly();
            }
        }
    }

    @Test
    void alreadyClosedBeforeFirstExplicitCleanupCannotBeCountedAsSuccessfulClose() throws Exception {
        int index = 0;
        for (FileIo.Point closingPoint : List.of(LOCK_RELEASE, LOCK_CLOSE)) {
            Path root = directory.resolve("preclosed-" + index++);
            initial(root);
            LockIo io = new LockIo() {
                private void failCloseOutsideConfirmedOwner() {
                    try {
                        channel.close();
                        throw new AssertionError("Expected the modeled close implementation to fail");
                    } catch (IOException expected) {
                        // Model an unobserved prior close failure; the owner sees only the closed flag.
                    }
                }

                @Override
                void before(Point point, Path path) throws IOException {
                    super.before(point, path);
                    if (closingPoint == LOCK_CLOSE && point == LOCK_CLOSE) {
                        failCloseOutsideConfirmedOwner();
                    }
                }

                @Override
                void after(Point point, Path path) throws IOException {
                    super.after(point, path);
                    if (closingPoint == LOCK_RELEASE && point == LOCK_RELEASE) {
                        failCloseOutsideConfirmedOwner();
                    }
                }
            };
            try {
                assertOriginalCommit(append(store(root, io, new FileBFaults.Reports())));
                assertThat(io.channel.closeAttempts).isEqualTo(1);
                assertThat(io.beforeCount(LOCK_CLOSE)).isEqualTo(closingPoint == LOCK_CLOSE ? 1 : 0);
                assertThat(io.lock.isValid()).isFalse();
                fileCode("session.lock-recovery-required", () -> new FileSessionStore(root)
                    .head(SESSION_ID)
                    .toCompletableFuture()
                    .join());
            } finally {
                io.closeUnderlyingForTestOnly();
            }
        }
    }

    @Test
    void primaryCasFailureSurvivesTheSameUncertainCleanup() throws Exception {
        initial(directory);
        LockIo io = new LockIo();
        FileBFaults.Reports reports = new FileBFaults.Reports();
        reports.throwRuntime = true;
        try {
            Throwable primary = failure(() -> store(directory, io, reports)
                .append(SESSION_ID, 99, List.of(entry(2, "m2", "second")))
                .toCompletableFuture()
                .join());
            assertThat(primary).isInstanceOf(SessionConflictException.class);
            assertThat(reports.values).anySatisfy(report -> assertThat(report.committed()).isFalse());
            fileCode("session.lock-recovery-required", () -> new FileSessionStore(directory)
                .head(SESSION_ID)
                .toCompletableFuture()
                .join());
        } finally {
            io.closeUnderlyingForTestOnly();
        }
    }

    @Test
    void registeredWaiterChecksPoisonBeforeOpeningAnotherOsChannel() throws Exception {
        initial(directory);
        CountDownLatch writerAtClose = new CountDownLatch(1);
        CountDownLatch waiterRegistered = new CountDownLatch(1);
        CountDownLatch releaseWriter = new CountDownLatch(1);
        LockIo writerIo = new LockIo() {
            @Override
            void before(Point point, Path path) throws IOException {
                super.before(point, path);
                if (point == LOCK_CLOSE) {
                    writerAtClose.countDown();
                    await(releaseWriter);
                }
            }
        };
        FileBFaults waiterIo = new FileBFaults() {
            @Override
            void before(Point point, Path path) throws IOException {
                super.before(point, path);
                if (point == JVM_LOCK_ACQUIRE) {
                    waiterRegistered.countDown();
                }
            }
        };
        var executor = Executors.newFixedThreadPool(2);
        try {
            var writer = executor.submit(() -> append(store(directory, writerIo, new FileBFaults.Reports())));
            assertThat(writerAtClose.await(10, TimeUnit.SECONDS)).isTrue();
            var waiter = executor.submit(() -> failure(() -> store(directory, waiterIo, new FileBFaults.Reports())
                .head(SESSION_ID)
                .toCompletableFuture()
                .join()));
            assertThat(waiterRegistered.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(waiterIo.beforeCount(LOCK_OPEN)).isZero();
            releaseWriter.countDown();
            assertOriginalCommit(writer.get(10, TimeUnit.SECONDS));
            Throwable rejected = waiter.get(10, TimeUnit.SECONDS);
            assertThat(rejected).isInstanceOf(FileSessionStoreException.class);
            assertThat(((FileSessionStoreException) rejected).code()).isEqualTo("session.lock-recovery-required");
            assertThat(waiterIo.beforeCount(LOCK_OPEN)).isZero();
            FileBFaults laterIo = new FileBFaults();
            fileCode("session.lock-recovery-required", () -> store(directory, laterIo, new FileBFaults.Reports())
                .head(SESSION_ID)
                .toCompletableFuture()
                .join());
            assertThat(laterIo.beforeCount(LOCK_OPEN)).isZero();
        } finally {
            releaseWriter.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
            writerIo.closeUnderlyingForTestOnly();
        }
    }

    @Test
    void partialLockAcquisitionClosesItsChannelAndAllowsRecovery() throws Exception {
        SessionId malformed = SessionId.of("\uD800");
        FileBFaults io = new FileBFaults();
        io.failBefore = LOCK_ACQUIRE;
        io.failOccurrence = 1;
        var store = store(directory, io, new FileBFaults.Reports());
        fileFailure(() -> store.append(malformed, 0, List.of(entry(1, "m", "value"))).toCompletableFuture().join());
        List<Path> opened =
                io.events
            .stream()
            .filter(e -> !e.after() && e.point() == LOCK_OPEN)
            .map(FileBFaults.Event::path)
            .toList();
        List<Path> closed =
                io.events
            .stream()
            .filter(e -> !e.after() && e.point() == LOCK_CLOSE)
            .map(FileBFaults.Event::path)
            .toList();
        assertThat(opened).hasSize(1);
        assertThat(closed).containsExactlyElementsOf(opened);
        assertThat(io.beforeCount(LOCK_RELEASE)).isZero();
        FileBFaults recoveredIo = new FileBFaults();
        assertThat(store(directory, recoveredIo, new FileBFaults.Reports())
            .append(malformed, 0, List.of(entry(1, "m", "value")))
            .toCompletableFuture()
            .join()
            .head()
            .version())
            .isEqualTo(1);
        assertThat(recoveredIo.events
            .stream()
            .filter(e -> !e.after() && e.point() == LOCK_OPEN)
            .map(FileBFaults.Event::path)
            .toList())
            .containsExactlyElementsOf(opened);
    }

    @Test
    void jvmAcquireHookFailureUnregistersExactlyOnceAndLeavesNoPhantomOwner() throws Exception {
        int index = 0;
        for (boolean after : List.of(false, true)) {
            Path root = directory.resolve("jvm-" + index++);
            initial(root);
            FileBFaults io = new FileBFaults();
            if (after) {
                io.failAfter = JVM_LOCK_ACQUIRE;
            } else {
                io.failBefore = JVM_LOCK_ACQUIRE;
            }
            fileFailure(() -> store(root, io, new FileBFaults.Reports()).head(SESSION_ID).toCompletableFuture().join());
            assertThat(io.beforeCount(LOCK_OPEN)).isZero();
            assertThat(new FileSessionStore(root).head(SESSION_ID).toCompletableFuture().join().version()).isEqualTo(1);
        }
    }

    private static void await(CountDownLatch latch) throws IOException {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IOException("test barrier timed out");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("test barrier interrupted", interrupted);
        }
    }

    private static class LockIo extends FileBFaults {
        CloseFaultChannel channel;
        FileLock lock;

        @Override
        void openLock(Path path, Consumer<FileChannel> acquired) throws IOException {
            before(LOCK_OPEN, path);
            FileChannel underlying =
                    FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                            LinkOption.NOFOLLOW_LINKS);
            channel = new CloseFaultChannel(underlying, true);
            acquired.accept(channel);
            after(LOCK_OPEN, path);
        }

        @Override
        void acquireLock(FileChannel channel, Path path, Consumer<FileLock> acquired) throws IOException {
            super.acquireLock(channel, path, value -> {
                lock = value;
                acquired.accept(value);
            });
        }

        void closeUnderlyingForTestOnly() throws IOException {
            if (channel != null) {
                channel.delegate.close();
            }
        }
    }
}
