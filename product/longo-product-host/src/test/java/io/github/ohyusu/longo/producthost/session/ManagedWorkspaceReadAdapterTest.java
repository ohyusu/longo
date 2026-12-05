package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.tool.*;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Real original creation/resource checks and filesystem reads; READY is a controlled fixture. */
class ManagedWorkspaceReadAdapterTest {
    @TempDir Path temporary;
    private static final String DOMAIN = "sha256:" + "d".repeat(64);

    @Test void allFourReadsUseOriginalWorkspaceAndLeaveTargetAndResourcePackagesUnchanged() throws Exception {
        try (var f = fixture()) {
            var calls = new AtomicInteger();
            var resources = resources(f, (session, action) -> {
                assertEquals(f.session(), session); assertEquals(WorkspaceExecutionResources.Access.READ, action); calls.incrementAndGet();
            });
            var before = tree(f.plan().targetRepositoryRoot()); var retained = tree(f.committed().originalPackage());
            Map<String, String> inputs = Map.of("read_file", "{\"path\":\"hello.txt\"}",
                    "read_files", "{\"files\":[{\"path\":\"hello.txt\"}]}", "list_files", "{}",
                    "search_files", "{\"query\":\"original\"}");
            for (var input : inputs.entrySet()) {
                var result = new ManagedWorkspaceReadAdapter(resources, input.getKey()).readOriginal(f.session(),
                        invocation(input.getKey(), input.getValue()), Instant.now().plusSeconds(10), () -> {});
                assertEquals(ToolResult.Outcome.SUCCEEDED, result.outcome(), result.toString());
                assertTrue(result.payload().structuredJson().orElseThrow().contains("hello.txt"));
            }
            assertTrue(calls.get() >= 12);
            assertEquals(before, tree(f.plan().targetRepositoryRoot())); assertEquals(retained, tree(f.committed().originalPackage()));
            for (Path required : f.required()) try (var held = WorkspaceRunLeases.acquireRunLease(required)) { assertNotNull(held); }
            assertEquals(0, f.original().models().get());
        }
    }

    @Test void completedPartialObservationWinsElapsedDeadlineButExpiredBeforeEntryNeverCallsHandler() {
        var entries = new AtomicInteger();
        var completed = ToolResult.successJson("{\"coverage\":\"PARTIAL\",\"timeout\":true,\"truncationReasons\":[\"TIMEOUT\"]}");
        var observer = Tool.builder("search_files").description("Controlled completed read observation")
                .effect(EffectKind.READ_ONLY).synchronous((invocation, context) -> {
                    entries.incrementAndGet();
                    while (Instant.now().isBefore(context.deadline())) java.util.concurrent.locks.LockSupport.parkNanos(1_000_000);
                    return completed;
                }).build();
        var input = invocation("search_files", "{\"query\":\"original\"}");
        assertSame(completed, ManagedWorkspaceReadAdapter.invokeRead(observer, input, Instant.now().plusMillis(20), Thread.currentThread()));
        assertEquals(1, entries.get());
        assertThrows(IllegalStateException.class, () -> ManagedWorkspaceReadAdapter.invokeRead(observer, input,
                Instant.now().minusSeconds(1), Thread.currentThread()));
        assertEquals(1, entries.get());
    }

    @Test void currentWorkspaceOrOriginalOwnerRevocationAndFullWConflictPreventRead() throws Exception {
        try (var f = fixture()) {
            var allowed = new AtomicBoolean(true);
            var resources = resources(f, (session, action) -> { if (!allowed.get()) throw new IllegalStateException("workspace-revoked"); });
            var adapter = new ManagedWorkspaceReadAdapter(resources, "read_file");
            var input = invocation("read_file", "{\"path\":\"hello.txt\"}");
            allowed.set(false);
            assertThrows(RuntimeException.class, () -> adapter.readOriginal(f.session(), input, Instant.now().plusSeconds(10), () -> {}));
            allowed.set(true); f.original().readAllowed().set(false);
            assertThrows(RuntimeException.class, () -> adapter.readOriginal(f.session(), input, Instant.now().plusSeconds(10), () -> {}));
            f.original().readAllowed().set(true);
            try (var held = WorkspaceRunLeases.acquireRunLease(f.plan().targetGitDirectory())) {
                assertThrows(RuntimeException.class, () -> adapter.readOriginal(f.session(), input, Instant.now().plusSeconds(10), () -> {}));
            }
            assertEquals("original\n", Files.readString(f.plan().executionWorkspace().resolve("hello.txt")));
        }
    }

    @Test void wrongScopeExpiredOrCancelledDispatchAndMissingPreloadCannotSelectWorkspace() throws Exception {
        try (var f = fixture()) {
            var accesses = new AtomicInteger(); var resources = resources(f, (session, action) -> accesses.incrementAndGet());
            var adapter = new ManagedWorkspaceReadAdapter(resources, "read_file");
            var input = invocation("read_file", "{\"path\":\"hello.txt\"}");
            assertThrows(IllegalStateException.class, () -> resources.historical(f.session()));
            assertThrows(RuntimeException.class, () -> adapter.readOriginal(f.session(), input, Instant.now().minusSeconds(1), () -> {}));
            Thread.currentThread().interrupt();
            try { assertThrows(RuntimeException.class, () -> adapter.readOriginal(f.session(), input, Instant.now().plusSeconds(10), () -> {})); }
            finally { Thread.interrupted(); }
            assertEquals(0, accesses.get());
            assertThrows(RuntimeException.class, () -> adapter.readOriginal(SessionRef.of("foreign-scope", f.session().sessionId()),
                    input, Instant.now().plusSeconds(10), () -> {}));
            assertThrows(RuntimeException.class, () -> adapter.readOriginal(f.session(), input, Instant.now().plusSeconds(10),
                    () -> { throw new IllegalStateException("original-invocation-mismatch"); }));
            assertEquals(0, f.original().models().get());
        }
    }

    private WorkspaceExecutionResourcesTest.Fixture fixture() throws Exception {
        var factory = new WorkspaceExecutionResourcesTest(); factory.temporary = temporary; return factory.fixture(true);
    }
    private static WorkspaceExecutionResources resources(WorkspaceExecutionResourcesTest.Fixture f, WorkspaceExecutionResources.CurrentAccess access) {
        return new WorkspaceExecutionResources(f.original().store(), f.original().access(), DOMAIN, access);
    }
    private static ToolInvocation invocation(String tool, String input) {
        return new ToolInvocation(RunId.of("original-read-run"), TurnId.of("original-read-turn"), ToolCallId.of("original-read-call"),
                tool, new ToolInput.Json(input), Map.of());
    }
    private static Map<String, String> tree(Path root) throws Exception {
        var observed = new TreeMap<String, String>();
        try (var paths = Files.walk(root)) {
            for (var path : paths.toList()) observed.put(root.relativize(path).toString(), Files.isDirectory(path) ? "DIRECTORY"
                    : WorkspaceResourceDocuments.digest(Files.readAllBytes(path)));
        }
        return observed;
    }
}
