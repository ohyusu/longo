package io.github.ohyusu.longo.producthost.statefile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class OwnerPrivateStateFilesPublicationTest {
    @TempDir Path temporary;

    @Test
    void atomicCreatePreservesAnExistingOriginal() throws Exception {
        Path target = temporary.resolve("original.json");
        OwnerPrivateStateFiles.atomicCreate(target, "Original", out -> out.write(bytes("first")));
        assertThrows(FileAlreadyExistsException.class,
                () -> OwnerPrivateStateFiles.atomicCreate(target, "Replacement", out -> out.write(bytes("second"))));
        assertEquals("first", Files.readString(target));
        try (var files = Files.list(temporary)) { assertEquals(1, files.count()); }
    }

    @Test
    void concurrentCreatorsPublishExactlyOneOriginal() throws Exception {
        Path target = temporary.resolve("original.json");
        var ready = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> create(target, "first", ready, release));
            var second = executor.submit(() -> create(target, "second", ready, release));
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            release.countDown();
            String a = first.get(5, TimeUnit.SECONDS);
            String b = second.get(5, TimeUnit.SECONDS);
            assertEquals(1, (a.isEmpty() ? 0 : 1) + (b.isEmpty() ? 0 : 1));
            assertEquals(a.isEmpty() ? b : a, Files.readString(target));
            try (var files = Files.list(temporary)) { assertEquals(1, files.count()); }
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void explicitReplaceStillPublishesTheNewVersion() throws Exception {
        Path target = temporary.resolve("version.json");
        OwnerPrivateStateFiles.atomicCreate(target, "Original", out -> out.write(bytes("first")));
        OwnerPrivateStateFiles.atomicReplace(target, "Next version", out -> out.write(bytes("second")));
        assertEquals("second", Files.readString(target));
    }

    @Test
    void failedWriterNeverPublishesPartialState() throws Exception {
        Path target = temporary.resolve("original.json");
        assertThrows(IOException.class, () -> OwnerPrivateStateFiles.atomicCreate(target, "Original", out -> {
            out.write(bytes("partial"));
            throw new IOException("writer failed");
        }));
        assertFalse(Files.exists(target));
        try (var files = Files.list(temporary)) { assertEquals(0, files.count()); }
    }

    private static String create(Path target, String content, CountDownLatch ready, CountDownLatch release)
            throws Exception {
        try {
            OwnerPrivateStateFiles.atomicCreate(target, "Concurrent original", out -> {
                out.write(bytes(content));
                ready.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("publication barrier timed out");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException(interrupted);
                }
            });
            return content;
        } catch (FileAlreadyExistsException lost) {
            return "";
        }
    }

    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
}
