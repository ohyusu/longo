package io.github.ohyusu.longo.code.workspace;

import com.sun.management.ThreadMXBean;
import static org.assertj.core.api.Assertions.assertThat;
import java.lang.management.ManagementFactory;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

class CanonicalPatchAllocationTest {
    @Test
    void ambiguityDoesNotRetainOneDocumentPerCandidate() {
        String anchor = "context-" + "x".repeat(56);
        String content = (anchor + "\n").repeat(1_024) + "old\n";
        var document = CanonicalPatchMaterializer.document(content);
        var chunk = CanonicalPatchParser
            .parse("*** Begin Patch\n*** Update File: source.txt\n@@ " + anchor + "\n-old\n+new\n*** End Patch\n")
            .get(0)
            .chunks()
            .get(0);
        assertBoundedRejection(document, chunk, "ambiguous", 16L * 1_024 * 1_024);
    }

    @Test
    void oversizedCandidateIsRejectedBeforeCopyingItsText() {
        String content = "outside\nanchor\n" + "unchanged".repeat(400_000) + "\nold\n";
        var document = CanonicalPatchMaterializer.document(content);
        var chunk = CanonicalPatchParser
            .parse("*** Begin Patch\n*** Update File: source.txt\n@@ anchor\n" + "-old\n+new\n*** End Patch\n")
            .get(0)
            .chunks()
            .get(0);
        assertBoundedRejection(document, chunk, "not found exactly and uniquely", 1_024L * 1_024);
    }

    private static void assertBoundedRejection(CanonicalPatchMaterializer.Document document,
            CanonicalPatchParser.Chunk chunk, String reason, long maximumBytes) {
        var allocations = allocationCounter();
        long thread = Thread.currentThread().getId();
        long before = allocations.getThreadAllocatedBytes(thread);
        IllegalArgumentException rejected = null;
        try {
            CanonicalPatchMaterializer.materialize("source.txt", document, chunk, 0);
        } catch (IllegalArgumentException failure) {
            rejected = failure;
        }
        long allocated = allocations.getThreadAllocatedBytes(thread) - before;
        System.out.printf("Patch preflight rejection (%s): %d allocated bytes%n", reason, allocated);
        assertThat(rejected).hasMessageContaining(reason);
        assertThat(allocated).as("bytes allocated while rejecting %s", reason).isLessThan(maximumBytes);
    }

    private static ThreadMXBean allocationCounter() {
        var counter = ManagementFactory.getThreadMXBean();
        Assumptions.assumeTrue(counter instanceof ThreadMXBean);
        var allocations = (ThreadMXBean) counter;
        Assumptions.assumeTrue(
                allocations.isThreadAllocatedMemorySupported() && allocations.isThreadAllocatedMemoryEnabled());
        return allocations;
    }
}
