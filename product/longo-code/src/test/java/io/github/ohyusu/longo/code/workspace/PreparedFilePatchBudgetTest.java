package io.github.ohyusu.longo.code.workspace;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.AbstractList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class PreparedFilePatchBudgetTest {
    @TempDir Path root;

    @Test
    void retainedRejectsOversizedListBeforeReadingElements() {
        var reads = new AtomicInteger();
        assertThrows(IllegalArgumentException.class,
                () -> PreparedFilePatch.retained(oversizedChanges(reads), List.of()));
        assertEquals(0, reads.get(), "The declared count must be checked before making a snapshot");
    }

    @Test
    void preparationRejectsOversizedListBeforeReadingElements() throws Exception {
        var reads = new AtomicInteger();
        var paths = WorkspacePaths.open(root);
        assertThrows(IllegalArgumentException.class,
                () -> PreparedFilePatch.prepare(paths, oversizedChanges(reads)));
        assertEquals(0, reads.get(), "The declared count must be checked before making a snapshot");
        try (var entries = Files.list(root)) {
            assertEquals(0, entries.count());
        }
    }

    @Test
    void imageRejectsOversizedBytesBeforeCloning() throws Exception {
        Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xint", "-Xms16m", "-Xmx48m", "-XX:+UseG1GC", "-cp", System.getProperty("java.class.path"),
                ImageProbe.class.getName()).redirectErrorStream(true).start();
        boolean finished = process.waitFor(30, TimeUnit.SECONDS);
        if (!finished) process.destroyForcibly().waitFor();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(finished, output);
        assertTrue(output.contains("INPUT_READY:33554432"), output);
        assertEquals(0, process.exitValue(), output);
        assertTrue(output.contains("REJECTED_BEFORE_COPY"), output);
    }

    private static List<PreparedFilePatch.Change> oversizedChanges(AtomicInteger reads) {
        var change = new PreparedFilePatch.Change("file.txt", PreparedFilePatch.Image.absent(),
                PreparedFilePatch.Image.regular(new byte[]{1}, Set.of(PosixFilePermission.OWNER_READ)));
        return new AbstractList<>() {
            @Override public int size() { return 33; }
            @Override public PreparedFilePatch.Change get(int index) {
                java.util.Objects.checkIndex(index, size());
                reads.incrementAndGet();
                return change;
            }
        };
    }

    public static final class ImageProbe {
        private static byte[] input;
        public static void main(String[] args) {
            input = new byte[32 * 1024 * 1024];
            System.out.println("INPUT_READY:" + input.length);
            System.out.flush();
            try {
                PreparedFilePatch.Image.regular(input, Set.of(PosixFilePermission.OWNER_READ));
                throw new AssertionError("Oversized image was accepted");
            } catch (IllegalArgumentException expected) {
                System.out.println("REJECTED_BEFORE_COPY");
            } catch (OutOfMemoryError allocationBeforeBudget) {
                allocationBeforeBudget.printStackTrace();
                System.exit(2);
            }
        }
    }
}
