package io.github.ohyusu.longo.session.file;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileSessionStoreProcessOwnershipTest {
    @TempDir
    Path directory;

    @Test
    void secondLaunchFailureRetiresFirstJvmBeforeReturning() throws Exception {
        // ProcessBuilder cannot open this directory as the second child's redirected stdout.
        Files.createDirectory(directory.resolve("output-b"));
        var contract = new FileSessionStoreProcessContractTest();
        contract.directory = directory;
        Set<Long> existing = childPids();
        try {
            assertThrows(IOException.class, contract::twoRealJvmProcessesProduceOneCommitAndOneCasConflict);
            assertTrue(Files.isRegularFile(directory.resolve("output-a")),
                    "The first launch must have opened its distinct redirected output");
            List<ProcessHandle> remaining = ownedChildren(existing);
            System.out.println("FILE_PROCESS_OWNERSHIP alive_after_launch_failure=" + remaining.size());
            assertTrue(remaining.isEmpty(),
                    "Second launch failed while the first owned JVM was still alive: "
                            + remaining.stream().map(ProcessHandle::pid).toList());
        } finally {
            // Baseline rescue happens after the oracle; no unrelated pre-existing child is touched.
            List<ProcessHandle> remaining = ownedChildren(existing);
            for (ProcessHandle child : remaining) {
                child.destroyForcibly();
            }
            for (ProcessHandle child : remaining) {
                child.onExit().get(15, TimeUnit.SECONDS);
            }
            assertTrue(ownedChildren(existing).isEmpty(), "Test-owned children must be reaped after rescue");
            System.out.println("FILE_PROCESS_OWNERSHIP fixture_cleanup_complete=true");
        }
    }

    private static Set<Long> childPids() {
        try (var children = ProcessHandle.current().children()) {
            return children.map(ProcessHandle::pid).collect(Collectors.toSet());
        }
    }

    private static List<ProcessHandle> ownedChildren(Set<Long> existing) {
        try (var children = ProcessHandle.current().children()) {
            return children.filter(child -> !existing.contains(child.pid()) && child.isAlive()).toList();
        }
    }
}
