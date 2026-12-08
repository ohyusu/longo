package io.github.ohyusu.longo.session.file;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.stream.Stream;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.channels.FileLockInterruptionException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import static io.github.ohyusu.longo.session.file.FileSessionFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

class FileSessionStoreProcessContractTest {
    @TempDir
    Path directory;

    @Test
    void twoRealJvmProcessesProduceOneCommitAndOneCasConflict() throws Exception {
        Path journal = directory.resolve("journal");
        Path start = directory.resolve("start");
        Path readyA = directory.resolve("ready-a");
        Path readyB = directory.resolve("ready-b");
        Path outputA = directory.resolve("output-a");
        Path outputB = directory.resolve("output-b");
        Process first = launch("cas", journal, readyA, start, "a", outputA);
        try (AutoCloseable firstOwner = () -> terminate(first)) {
            Process second = launch("cas", journal, readyB, start, "b", outputB);
            try (AutoCloseable secondOwner = () -> terminate(second)) {
                awaitReady(readyA, first);
                awaitReady(readyB, second);
                Files.writeString(start, "go");
                assertThat(first.waitFor(15, TimeUnit.SECONDS)).isTrue();
                assertThat(second.waitFor(15, TimeUnit.SECONDS)).isTrue();
                assertThat(first.exitValue()).as(Files.readString(outputA)).isZero();
                assertThat(second.exitValue()).as(Files.readString(outputB)).isZero();
                List<String> statuses = Stream
                    .of(outputA, outputB)
                    .flatMap(path -> {
                        try {
                            return Files.readString(path).lines();
                        } catch (IOException failure) {
                            throw new UncheckedIOException(failure);
                        }
                    })
                    .filter(line -> line.startsWith("COMMITTED:") || line.equals("CONFLICT"))
                    .toList();
                assertThat(statuses).containsExactlyInAnyOrder("COMMITTED:1", "CONFLICT");
                var page = new FileSessionStore(journal).page(SessionCursor.start(SESSION_ID), 1).toCompletableFuture().join();
                assertThat(page.head().version()).isEqualTo(1);
                assertThat(page.entries()).hasSize(1);
                assertThat(page.entries().get(0)).isIn(entry(1, "a", "a"), entry(1, "b", "b"));
            }
        }
    }

    @Test
    void processTerminationAroundActualAtomicMoveRecoversVisibleOldOrNewFacts() throws Exception {
        int index = 0;
        for (boolean after : List.of(false, true)) {
            Path root = directory.resolve("kill-" + index++);
            Path journal = root.resolve("journal");
            write(journal, SESSION_ID, version5Record(SESSION_ID, 1, "m", "hello") + "\n");
            Path ready = root.resolve("ready");
            Process process = launch(after ? "kill-after-move" : "kill-before-move", journal, ready,
                    root.resolve("unused-start"), "unused", root.resolve("output"));
            try {
                awaitReady(ready, process);
                process.destroyForcibly();
                assertThat(process.waitFor(15, TimeUnit.SECONDS)).isTrue();
                var page = new FileSessionStore(journal).page(SessionCursor.start(SESSION_ID), 2).toCompletableFuture().join();
                assertThat(page.head().version()).isEqualTo(after ? 2 : 1);
                if (after) {
                    assertThat(page.entries()).containsExactly(entry(1, "m", "hello"), entry(2, "m2", "second"));
                } else {
                    assertThat(page.entries()).containsExactly(entry(1, "m", "hello"));
                }
            } finally {
                terminate(process);
            }
        }
    }

    @Test
    void cancellingReadersWaitingOnJvmAndProcessLocksLeavesTheSessionUsable() throws Exception {
        Path journal = directory.resolve("journal");
        var original = entry(1, "m", "消息 😀");
        var store = new FileSessionStore(journal);
        store.append(SESSION_ID, 0, List.of(original)).toCompletableFuture().join();
        var cursor = store.page(SessionCursor.start(SESSION_ID), 1).toCompletableFuture().join().cursor();

        Path ready = directory.resolve("ready");
        CountDownLatch processLock = new CountDownLatch(1);
        CountDownLatch jvmLocks = new CountDownLatch(2);
        var io = new FileIo() {
            @Override
            void before(Point point, Path path) {
                if (point == Point.LOCK_ACQUIRE) {
                    processLock.countDown();
                } else if (point == Point.JVM_LOCK_ACQUIRE) {
                    jvmLocks.countDown();
                }
            }
        };
        var readers = new FileSessionStore(journal, MAX_SESSION_BYTES, io, new FileBFaults.Reports());
        var processResult = interruptedRead(readers);
        var jvmResult = interruptedRead(readers);
        Thread processWaiter = new Thread(processResult);
        Thread jvmWaiter = new Thread(jvmResult);
        Process writer = launch("kill-before-move", journal, ready, directory.resolve("unused"), "unused",
                directory.resolve("output"));
        try {
            awaitReady(ready, writer);
            processWaiter.start();
            assertThat(processLock.await(10, TimeUnit.SECONDS)).isTrue();
            jvmWaiter.start();
            assertThat(jvmLocks.await(10, TimeUnit.SECONDS)).isTrue();
            jvmWaiter.interrupt();
            assertThat(jvmResult.get(5, TimeUnit.SECONDS)).isTrue();
            processWaiter.interrupt();
            assertThat(processResult.get(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            processWaiter.interrupt();
            jvmWaiter.interrupt();
            terminate(writer);
            processWaiter.join(5_000);
            jvmWaiter.join(5_000);
        }

        var reopened = new FileSessionStore(journal);
        reopened.append(SESSION_ID, 1, List.of(entry(2, "m2", "下一条"))).toCompletableFuture().join();
        assertThat(reopened.page(cursor, 1).toCompletableFuture().join().entries()).containsExactly(original);
        assertThat(reopened.head(SESSION_ID).toCompletableFuture().join().version()).isEqualTo(2);
    }

    private static FutureTask<Boolean> interruptedRead(FileSessionStore store) {
        return new FutureTask<>(() -> {
            Throwable error = failure(() -> store.head(SESSION_ID).toCompletableFuture().join());
            assertThat(error).isInstanceOf(FileSessionStoreException.class)
                    .hasCauseInstanceOf(FileLockInterruptionException.class);
            return Thread.currentThread().isInterrupted();
        });
    }

    private static Process launch(String mode, Path journal, Path ready, Path start, String id, Path output)
            throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        return new ProcessBuilder(java, "-cp", classpath, FileSessionStoreProcessProbe.class.getName(), mode,
                journal.toString(), ready.toString(), start.toString(), id)
            .redirectErrorStream(true)
            .redirectOutput(output.toFile())
            .start();
    }

    private static void awaitReady(Path ready, Process process) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!Files.exists(ready)) {
            assertThat(process.isAlive()).as("child exited before its barrier").isTrue();
            assertThat(System.nanoTime()).as("child barrier timed out").isLessThan(deadline);
            Thread.sleep(10);
        }
    }

    private static void terminate(Process process) throws Exception {
        if (process.isAlive()) {
            process.destroyForcibly();
        }
        assertThat(process.waitFor(15, TimeUnit.SECONDS)).isTrue();
    }
}
