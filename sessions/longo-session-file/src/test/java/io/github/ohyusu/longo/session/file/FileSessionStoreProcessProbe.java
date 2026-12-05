package io.github.ohyusu.longo.session.file;

import java.util.concurrent.TimeUnit;
import io.github.ohyusu.longo.harness.session.SessionConflictException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import static io.github.ohyusu.longo.session.file.FileSessionFixtures.*;
import static io.github.ohyusu.longo.session.file.FileIo.Point.ATOMIC_REPLACE;

/**
 * Executed only by the independent process contract tests; no native power-loss claim.
 */
public final class FileSessionStoreProcessProbe {
    public static void main(String[] arguments) throws Exception {
        String mode = arguments[0];
        Path directory = Path.of(arguments[1]);
        Path ready = Path.of(arguments[2]);
        Path start = Path.of(arguments[3]);
        String id = arguments[4];
        if (mode.equals("cas")) {
            var store = new FileSessionStore(directory);
            Files.writeString(ready, "ready");
            awaitFile(start);
            try {
                var commit = store.append(SESSION_ID, 0, List.of(entry(1, id, id))).toCompletableFuture().join();
                System.out.println("COMMITTED:" + commit.head().version());
            } catch (CompletionException failure) {
                if (!(failure.getCause() instanceof SessionConflictException)) {
                    throw failure;
                }
                System.out.println("CONFLICT");
            }
            return;
        }
        FileIo io = new FileIo() {
            @Override
            void before(Point point, Path path) throws IOException {
                if (mode.equals("kill-before-move") && point == ATOMIC_REPLACE) {
                    stopAtWindow(ready);
                }
            }

            @Override
            void after(Point point, Path path) throws IOException {
                if (mode.equals("kill-after-move") && point == ATOMIC_REPLACE) {
                    stopAtWindow(ready);
                }
            }
        };
        var store = new FileSessionStore(directory, MAX_SESSION_BYTES, io, (stage, operation, committed, version, failure) -> {});
        store.append(SESSION_ID, 1, List.of(entry(2, "m2", "second"))).toCompletableFuture().join();
        throw new AssertionError("Kill-window probe unexpectedly returned");
    }

    private static void stopAtWindow(Path ready) throws IOException {
        Files.writeString(ready, "at-window");
        try {
            new CountDownLatch(1).await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("probe interrupted", interrupted);
        }
    }

    private static void awaitFile(Path start) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!Files.exists(start)) {
            if (System.nanoTime() > deadline) {
                throw new IOException("start barrier timed out");
            }
            Thread.sleep(10);
        }
    }
}
