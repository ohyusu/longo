package io.github.ohyusu.longo.session.file;

import java.nio.file.AccessDeniedException;
import io.github.ohyusu.longo.harness.session.SessionCommit;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import static io.github.ohyusu.longo.session.file.FileSessionFixtures.*;
import static io.github.ohyusu.longo.session.file.FileIo.Point.*;
import static org.assertj.core.api.Assertions.assertThat;

class FileSessionStorePublicationContractTest {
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

    @Test
    void sourceIoFailuresNeverMasqueradeAsAnEmptyOrPartialJournal() throws Exception {
        int index = 0;
        for (FileIo.Point point : List.of(SOURCE_ATTRIBUTES, SOURCE_OPEN, SOURCE_READ, SOURCE_CLOSE)) {
            Path root = directory.resolve("read-" + index++);
            initial(root);
            byte[] before = Files.readAllBytes(data(root, SESSION_ID));
            FileBFaults io = new FileBFaults() {
                @Override
                void before(Point current, Path path) throws IOException {
                    super.before(current, path);
                    if (current == point) {
                        throw new AccessDeniedException("injected-source");
                    }
                }
            };
            fileFailure(() -> store(root, io, new FileBFaults.Reports()).head(SESSION_ID).toCompletableFuture().join());
            assertThat(Files.readAllBytes(data(root, SESSION_ID))).isEqualTo(before);
            assertThat(new FileSessionStore(root).head(SESSION_ID).toCompletableFuture().join().version()).isEqualTo(1);
        }
    }

    @Test
    void sourceGrowthAfterInitialAttributesStillHonorsTheActualBPlusOneReadLimit() throws Exception {
        initial(directory);
        class GrowingIo extends FileBFaults {
            long consumed;

            @Override
            void before(Point point, Path path) throws IOException {
                super.before(point, path);
                if (point == SOURCE_OPEN && beforeCount(point) == 1) {
                    String record = version5Record(SESSION_ID, 1, "m", "hello");
                    Files.writeString(path, record + " ".repeat(1030 - record.length() - 1) + "\n");
                }
            }

            @Override
            int readSource(InputStream source, Path path, byte[] bytes, int offset, int length) throws IOException {
                int read = super.readSource(source, path, bytes, offset, length);
                if (read > 0) {
                    consumed += read;
                }
                return read;
            }
        }
        GrowingIo io = new GrowingIo();
        var store = new FileSessionStore(directory, 1024, io, new FileBFaults.Reports());
        fileFailure(() -> store.head(SESSION_ID).toCompletableFuture().join());
        assertThat(io.consumed).isLessThanOrEqualTo(1025);
        assertThat(Files.size(data(directory, SESSION_ID))).isEqualTo(1030);
    }

    @Test
    void reusingTheSameReadAndCloseFailureDoesNotReplacePrimaryWithSelfSuppressionError() throws Exception {
        initial(directory);
        IOException same = new IOException("same primary and cleanup instance");
        FileBFaults io = new FileBFaults() {
            @Override
            void before(Point point, Path path) throws IOException {
                super.before(point, path);
                if (point == SOURCE_READ || point == SOURCE_CLOSE) {
                    throw same;
                }
            }
        };
        fileCode("session.storage-failed", () -> store(directory, io, new FileBFaults.Reports())
            .head(SESSION_ID)
            .toCompletableFuture()
            .join());
        assertThat(new FileSessionStore(directory).head(SESSION_ID).toCompletableFuture().join().version()).isEqualTo(1);
    }

    @Test
    void injectedErrorIsNotConvertedIntoARecoverableAppendRejection() throws Exception {
        initial(directory);
        AssertionError marker = new AssertionError("finite error boundary probe, not an actual OOM");
        FileBFaults io = new FileBFaults() {
            @Override
            void before(Point point, Path path) throws IOException {
                super.before(point, path);
                if (point == TEMP_FORCE) {
                    throw marker;
                }
            }
        };
        assertThat(failure(() -> append(store(directory, io, new FileBFaults.Reports())))).isSameAs(marker);
        assertThat(new FileSessionStore(directory).head(SESSION_ID).toCompletableFuture().join().version()).isEqualTo(1);
    }

    @Test
    void shortSourceReadsStillValidateAndPublishTheCompleteJournal() throws Exception {
        initial(directory);
        FileBFaults io = new FileBFaults() {
            @Override
            int readSource(InputStream source, Path path, byte[] bytes, int offset, int length) throws IOException {
                return super.readSource(source, path, bytes, offset, Math.min(length, 3));
            }
        };
        assertThat(append(store(directory, io, new FileBFaults.Reports())).head().version()).isEqualTo(2);
        assertThat(Files.readString(data(directory, SESSION_ID)))
            .isEqualTo(version5Record(SESSION_ID, 1, "m", "hello") + "\n" + version5Record(SESSION_ID, 2, "m2", "second") + "\n");
    }

    @Test
    void sameLengthSourceMutationBetweenScansPreventsPublication() throws Exception {
        initial(directory);
        FileBFaults io = new FileBFaults() {
            @Override
            void before(Point point, Path path) throws IOException {
                super.before(point, path);
                if (point == SOURCE_OPEN && beforeCount(point) == 2) {
                    Files.writeString(path, version5Record(SESSION_ID, 1, "m", "jello") + "\n");
                }
            }
        };
        fileFailure(() -> append(store(directory, io, new FileBFaults.Reports())));
        assertThat(io.beforeCount(ATOMIC_REPLACE)).isZero();
        assertThat(Files.readString(data(directory, SESSION_ID))).isEqualTo(version5Record(SESSION_ID, 1, "m", "jello") + "\n");
        assertThat(new FileSessionStore(directory).head(SESSION_ID).toCompletableFuture().join().version()).isEqualTo(1);
    }

    @Test
    void sourceDisappearanceBetweenScansIsNotTreatedAsAnEmptyFreshJournal() throws Exception {
        initial(directory);
        FileBFaults io = new FileBFaults() {
            @Override
            void before(Point point, Path path) throws IOException {
                super.before(point, path);
                if (point == SOURCE_OPEN && beforeCount(point) == 2) {
                    Files.delete(path);
                }
            }
        };
        fileFailure(() -> append(store(directory, io, new FileBFaults.Reports())));
        assertThat(io.beforeCount(ATOMIC_REPLACE)).isZero();
        assertThat(data(directory, SESSION_ID)).doesNotExist();
    }

    @Test
    void tempCreateWriteForceAndCloseFailuresCannotPublish() throws Exception {
        int index = 0;
        for (FileIo.Point point : List.of(TEMP_CREATE, TEMP_OPEN, TEMP_WRITE, TEMP_FORCE, TEMP_CLOSE)) {
            Path root = directory.resolve("temp-" + index++);
            initial(root);
            byte[] before = Files.readAllBytes(data(root, SESSION_ID));
            FileBFaults io = new FileBFaults();
            io.failBefore = point;
            fileFailure(() -> append(store(root, io, new FileBFaults.Reports())));
            assertThat(io.beforeCount(ATOMIC_REPLACE)).isZero();
            assertThat(Files.readAllBytes(data(root, SESSION_ID))).isEqualTo(before);
            assertThat(new FileSessionStore(root).head(SESSION_ID).toCompletableFuture().join().version()).isEqualTo(1);
        }
    }

    @Test
    void openAfterFailuresKeepAcquiredResourcesAvailableForCleanup() throws Exception {
        int index = 0;
        for (FileIo.Point point : List.of(SOURCE_OPEN, TEMP_CREATE, TEMP_OPEN, LOCK_OPEN, LOCK_ACQUIRE)) {
            Path root = directory.resolve("acquired-" + index++);
            initial(root);
            FileBFaults io = new FileBFaults();
            io.failAfter = point;
            fileFailure(() -> append(store(root, io, new FileBFaults.Reports())));
            if (point == SOURCE_OPEN) {
                assertThat(io.beforeCount(SOURCE_CLOSE)).isGreaterThanOrEqualTo(1);
            }
            if (point == TEMP_CREATE) {
                assertThat(io.beforeCount(TEMP_DELETE)).isGreaterThanOrEqualTo(1);
            }
            if (point == TEMP_OPEN) {
                assertThat(io.beforeCount(TEMP_CLOSE)).isGreaterThanOrEqualTo(1);
            }
            if (point == LOCK_OPEN || point == LOCK_ACQUIRE) {
                assertThat(io.beforeCount(LOCK_CLOSE)).isEqualTo(1);
            }
            if (point == LOCK_ACQUIRE) {
                assertThat(io.beforeCount(LOCK_RELEASE)).isEqualTo(1);
            }
            assertThat(new FileSessionStore(root).head(SESSION_ID).toCompletableFuture().join().version()).isEqualTo(1);
        }
    }

    @Test
    void genericMoveFailureBeforeAndAfterActualReplaceBothRemainUncertain() throws Exception {
        int index = 0;
        for (boolean after : List.of(false, true)) {
            Path root = directory.resolve("move-" + index++);
            initial(root);
            FileBFaults io = new FileBFaults();
            if (after) {
                io.failAfter = ATOMIC_REPLACE;
            } else {
                io.failBefore = ATOMIC_REPLACE;
            }
            fileCode("session.commit-uncertain", () -> append(store(root, io, new FileBFaults.Reports())));
            assertThat(io.beforeCount(ATOMIC_REPLACE)).isEqualTo(1);
            long observed = new FileSessionStore(root).head(SESSION_ID).toCompletableFuture().join().version();
            assertThat(observed).isEqualTo(after ? 2 : 1);
        }
    }

    @Test
    void unsupportedAtomicMoveHasNoNonAtomicFallback() throws Exception {
        initial(directory);
        FileBFaults io = new FileBFaults() {
            @Override
            void before(Point point, Path path) throws IOException {
                super.before(point, path);
                if (point == ATOMIC_REPLACE) {
                    throw new AtomicMoveNotSupportedException("test-source", "test-target", "unsupported");
                }
            }
        };
        fileCode("session.atomic-move-unsupported", () -> append(store(directory, io, new FileBFaults.Reports())));
        assertThat(io.beforeCount(ATOMIC_REPLACE)).isEqualTo(1);
        assertThat(new FileSessionStore(directory).head(SESSION_ID).toCompletableFuture().join().version()).isEqualTo(1);
    }

    @Test
    void directoryOpenOrUnconfirmedForceAfterReplacementRemainUncertain() throws Exception {
        int index = 0;
        for (FileIo.Point point : List.of(DIRECTORY_OPEN, DIRECTORY_FORCE)) {
            for (boolean after : List.of(false, true)) {
                Path root = directory.resolve("directory-" + index++);
                initial(root);
                FileBFaults io = new FileBFaults();
                if (after) {
                    io.failAfter = point;
                } else {
                    io.failBefore = point;
                }
                fileCode("session.commit-uncertain", () -> append(store(root, io, new FileBFaults.Reports())));
                assertThat(new FileSessionStore(root).head(SESSION_ID).toCompletableFuture().join().version()).isEqualTo(2);
                if (after && point == DIRECTORY_OPEN) {
                    assertThat(io.beforeCount(DIRECTORY_CLOSE)).isGreaterThanOrEqualTo(1);
                }
            }
        }
    }

    @Test
    void directoryCloseFailureAfterSuccessfulForcePreservesOriginalCommit() throws Exception {
        initial(directory);
        FileBFaults io = new FileBFaults();
        io.failAfter = DIRECTORY_CLOSE;
        FileBFaults.Reports reports = new FileBFaults.Reports();
        SessionCommit committed = append(store(directory, io, reports));
        assertThat(committed.previousVersion()).isEqualTo(1);
        assertThat(committed.appendedEntryCount()).isEqualTo(1);
        assertThat(committed.head().version()).isEqualTo(2);
        assertThat(reports.values).anySatisfy(report -> {
            assertThat(report.committed()).isTrue();
            assertThat(report.version()).isEqualTo(2);
        });
        assertThat(new FileSessionStore(directory)
            .page(SessionCursor.start(SESSION_ID), 2)
            .toCompletableFuture()
            .join()
            .entries())
            .containsExactly(entry(1, "m", "hello"), entry(2, "m2", "second"));
    }

    @Test
    void cleanupAndReporterFailureCannotRewriteAnAlreadyUncertainMove() throws Exception {
        initial(directory);
        FileBFaults io = new FileBFaults() {
            @Override
            void before(Point point, Path path) throws IOException {
                super.before(point, path);
                if (point == LOCK_RELEASE) {
                    throw new IOException("release failed before delegate");
                }
            }
        };
        io.failAfter = ATOMIC_REPLACE;
        FileBFaults.Reports reports = new FileBFaults.Reports();
        reports.throwRuntime = true;
        fileCode("session.commit-uncertain", () -> append(store(directory, io, reports)));
        assertThat(io.beforeCount(LOCK_CLOSE)).isEqualTo(1);
        assertThat(new FileSessionStore(directory).head(SESSION_ID).toCompletableFuture().join().version()).isEqualTo(2);
    }
}
