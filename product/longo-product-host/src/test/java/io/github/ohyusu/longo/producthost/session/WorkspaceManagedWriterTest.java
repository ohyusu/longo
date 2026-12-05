package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.code.execution.FaultInjector;
import io.github.ohyusu.longo.code.workspace.*;
import java.nio.file.*;
import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Real file/journal/W integration; Local creation and controlled READY are not Managed execution qualification. */
class WorkspaceManagedWriterTest {
    @TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.NEVER) Path temporary;
    private static final String DOMAIN = "sha256:" + "d".repeat(64), PREPARED = "sha256:" + "a".repeat(64);

    @Test void historicalTargetDoesNotRequireReadyOrCurrentWritePermission() throws Exception {
        try (var f = fixture(false)) {
            var resources = resources(f, (s, a) -> fail("historical association must not grant or require a resource write"));
            assertThrows(IllegalStateException.class, () -> resources.historical(f.session()));
            var original = resources.resolveRetained(f.session()).toCompletableFuture().join();
            assertEquals(f.session(), original.sessionRef());
            assertEquals("sha256:" + f.committed().digest(), original.planDigest());
            assertFalse(Files.exists(f.plan().executionWorkspace()));
            f.original().readAllowed().set(false);
            assertEquals(original.planDigest(), resources.historical(f.session()).planDigest());
            assertThrows(CompletionException.class, () -> resources.resolveRetained(f.session()).toCompletableFuture().join());
        }
    }

    @Test void actualApprovedWriteHoldsCompleteWAndRepeatedOriginalOnlyObserves() throws Exception {
        try (var f = fixture(true)) {
            var resources = resources(f, (s, a) -> {});
            var binding = resources.resolveOriginal(f.session(), WorkspaceExecutionResources.Access.PREPARE_MUTATION).toCompletableFuture().join();
            var operation = resources.operation(binding, "native-domain", "run", "dispatch-effect", PREPARED);
            var patch = patch(f);
            var guards = new AtomicInteger();
            var result = resources.applyPrepared(binding, operation, invocation(), patch, tree(f), () -> {
                guards.incrementAndGet();
                for (Path path : f.required()) assertThrows(IllegalStateException.class, () -> WorkspaceRunLeases.acquireRunLease(path));
            }, Clock.systemUTC(), Duration.ofDays(7), FaultInjector.NONE).toCompletableFuture().join();
            assertEquals(PatchJournal.PreparedOutcome.COMPLETED, result.outcome());
            assertTrue(result.writerSettled()); assertTrue(guards.get() > 2);
            assertEquals("changed\n", Files.readString(f.plan().executionWorkspace().resolve("hello.txt")));
            var repeated = resources.applyPrepared(binding, operation, invocation(), patch, "sha256:" + "f".repeat(64),
                    () -> fail("retained journal must not dispatch"), Clock.systemUTC(), Duration.ofDays(7), FaultInjector.NONE)
                    .toCompletableFuture().join();
            assertEquals(result, repeated);
            for (Path path : f.required()) try (var held = WorkspaceRunLeases.acquireRunLease(path)) { assertNotNull(held); }
            assertEquals(1, f.original().sessions().size()); assertEquals(0, f.original().models().get());
        }
    }

    @Test void changedTreeOrRevokedDispatchNeverChangesTarget() throws Exception {
        try (var f = fixture(true)) {
            var resources = resources(f, (s, a) -> {});
            var binding = resources.resolveOriginal(f.session(), WorkspaceExecutionResources.Access.PREPARE_MUTATION).toCompletableFuture().join();
            var operation = resources.operation(binding, "native-domain", "run", "dispatch-effect", PREPARED);
            var patch = patch(f); String before = tree(f);
            Path file = f.plan().executionWorkspace().resolve("unrelated.txt"); Files.writeString(file, "changed");
            assertThrows(CompletionException.class, () -> resources.applyPrepared(binding, operation, invocation(), patch, before,
                    () -> {}, Clock.systemUTC(), Duration.ofDays(7), FaultInjector.NONE).toCompletableFuture().join());
            Files.delete(file);
            assertThrows(CompletionException.class, () -> resources.applyPrepared(binding, operation, invocation(), patch, before,
                    () -> { throw new IllegalStateException("revoked"); }, Clock.systemUTC(), Duration.ofDays(7), FaultInjector.NONE).toCompletableFuture().join());
            assertEquals("original\n", Files.readString(f.plan().executionWorkspace().resolve("hello.txt")));
            assertFalse(Files.exists(operation.artifactDirectory()));
            for (Path path : f.required()) try (var held = WorkspaceRunLeases.acquireRunLease(path)) { assertNotNull(held); }
        }
    }

    @Test void asynchronousAuthorityCompletionKeepsWriterOnOriginalInvocationThread() throws Exception {
        try (var f = fixture(true)) {
            var delay = new java.util.concurrent.atomic.AtomicBoolean();
            var lookup = new java.util.concurrent.CompletableFuture<io.github.ohyusu.longo.api.session.CommandLookup>();
            var entered = new java.util.concurrent.CountDownLatch(1);
            var originalAccess = f.original().access();
            var access = (io.github.ohyusu.longo.api.session.SessionAccess) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[]{io.github.ohyusu.longo.api.session.SessionAccess.class}, (proxy, method, args) -> {
                        Object value = method.invoke(originalAccess, args);
                        if (method.getName().equals("creationCommand") && delay.get()) { entered.countDown(); return lookup; }
                        return value;
                    });
            var resources = new WorkspaceExecutionResources(f.original().store(), access, DOMAIN, (s, a) -> {});
            var binding = resources.resolveOriginal(f.session(), WorkspaceExecutionResources.Access.PREPARE_MUTATION).toCompletableFuture().join();
            var operation = resources.operation(binding, "native-domain", "run", "dispatch-effect", PREPARED);
            var patch = patch(f); String tree = tree(f);
            var originalLookup = originalAccess.creationCommand(f.original().created().lookupRef()).toCompletableFuture().join();
            var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                delay.set(true); var nativeThread = new ThreadLocal<Boolean>();
                var writing = worker.submit(() -> {
                    nativeThread.set(true);
                    try { return resources.applyPrepared(binding, operation, invocation(), patch, tree,
                            () -> assertEquals(Boolean.TRUE, nativeThread.get()), Clock.systemUTC(), Duration.ofDays(7), FaultInjector.NONE)
                            .toCompletableFuture().join(); }
                    finally { nativeThread.remove(); }
                });
                assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
                lookup.complete(originalLookup); // Completes on this test thread, outside the native invocation.
                assertEquals(PatchJournal.PreparedOutcome.COMPLETED, writing.get(5, java.util.concurrent.TimeUnit.SECONDS).outcome());
                assertEquals("changed\n", Files.readString(f.plan().executionWorkspace().resolve("hello.txt")));
            } finally { worker.shutdownNow(); }
        }
    }

    @Test void crashAfterMoveKeepsOriginalWholeWAndReopeningNeverReexecutes() throws Exception {
        try (var f = fixture(true)) {
            var resources = resources(f, (s, a) -> {});
            var binding = resources.resolveOriginal(f.session(), WorkspaceExecutionResources.Access.PREPARE_MUTATION).toCompletableFuture().join();
            var operation = resources.operation(binding, "native-domain", "run", "dispatch-effect", PREPARED);
            var patch = patch(f);
            FaultInjector crash = (point, index) -> {
                if (point == FaultInjector.FaultPoint.PATCH_AFTER_MOVE) throw new FaultInjector.SimulatedCrash("after actual move");
            };
            assertThrows(CompletionException.class, () -> resources.applyPrepared(binding, operation, invocation(), patch, tree(f),
                    () -> {}, Clock.systemUTC(), Duration.ofDays(7), crash).toCompletableFuture().join());
            assertEquals("changed\n", Files.readString(f.plan().executionWorkspace().resolve("hello.txt")));
            for (Path path : f.required()) assertThrows(IllegalStateException.class, () -> WorkspaceRunLeases.acquireRunLease(path));
            var reopened = resources(f, (s, a) -> {});
            var observed = reopened.observePrepared(binding, operation, invocation(), patch).toCompletableFuture().join();
            assertEquals(PatchJournal.PreparedOutcome.UNKNOWN, observed.outcome()); assertFalse(observed.writerSettled());
            var repeated = reopened.applyPrepared(binding, operation, invocation(), patch, tree(f), () -> fail("no dispatch after unknown"),
                    Clock.systemUTC(), Duration.ofDays(7), FaultInjector.NONE).toCompletableFuture().join();
            assertEquals(observed, repeated);
            var substituted = reopened.operation(binding, "native-domain", "run", "dispatch-effect", "sha256:" + "b".repeat(64));
            assertThrows(CompletionException.class, () -> reopened.observePrepared(binding, substituted, invocation(), patch).toCompletableFuture().join());
            for (Path path : f.required()) assertThrows(IllegalStateException.class, () -> WorkspaceRunLeases.acquireRunLease(path));
        }
    }

    @Test void onePartialRetainedClaimExcludesWholeGroupAndMissingJournalNeverAuthorizesDispatch() throws Exception {
        try (var f = fixture(true)) {
            var resources = resources(f, (s, a) -> {});
            var binding = resources.resolveOriginal(f.session(), WorkspaceExecutionResources.Access.PREPARE_MUTATION).toCompletableFuture().join();
            var operation = resources.operation(binding, "native-domain", "run", "dispatch-effect", PREPARED);
            // Model interruption after the first exact admission publication, before the remaining group claims.
            try (var held = f.original().store().acquireManagedOperation(f.committed(), operation)) {
                Path first = operation.requiredWorkspaces().get(0);
                ProductWorkspaceOccupancy.retain(ProductWorkspaceOccupancy.lockPath(first), operation.admission(first));
            }
            for (Path path : f.required()) assertThrows(IllegalStateException.class, () -> WorkspaceRunLeases.acquireRunLease(path));
            var result = resources.applyPrepared(binding, operation, invocation(), patch(f), tree(f), () -> fail("claim without journal must stay unknown"),
                    Clock.systemUTC(), Duration.ofDays(7), FaultInjector.NONE).toCompletableFuture().join();
            assertEquals("ABSENT", result.journalState()); assertEquals(PatchJournal.PreparedOutcome.UNKNOWN, result.outcome());
            assertEquals("original\n", Files.readString(f.plan().executionWorkspace().resolve("hello.txt")));
            assertFalse(Files.exists(operation.artifactDirectory()));
        }
    }

    private WorkspaceExecutionResourcesTest.Fixture fixture(boolean ready) throws Exception {
        var factory = new WorkspaceExecutionResourcesTest(); factory.temporary = temporary; return factory.fixture(ready);
    }
    private static WorkspaceExecutionResources resources(WorkspaceExecutionResourcesTest.Fixture f, WorkspaceExecutionResources.CurrentAccess access) {
        return new WorkspaceExecutionResources(f.original().store(), f.original().access(), DOMAIN, access);
    }
    private static PreparedFilePatch patch(WorkspaceExecutionResourcesTest.Fixture f) throws Exception {
        var paths = WorkspacePaths.open(f.plan().executionWorkspace()); var before = PreparedFilePatch.readImage(paths, "hello.txt");
        return PreparedFilePatch.prepare(paths, List.of(new PreparedFilePatch.Change("hello.txt", before,
                PreparedFilePatch.Image.regular("changed\n".getBytes(java.nio.charset.StandardCharsets.UTF_8), before.permissions()))));
    }
    private static String tree(WorkspaceExecutionResourcesTest.Fixture f) throws Exception {
        var tree = WorkspaceEvidence.captureTree(WorkspacePaths.open(f.plan().executionWorkspace()), temporaryArtifacts(f), FaultInjector.NONE);
        assertTrue(tree.complete(), tree.unavailableReason()); return "sha256:" + tree.digest();
    }
    private static Path temporaryArtifacts(WorkspaceExecutionResourcesTest.Fixture f) { return f.committed().originalPackage().resolve("absent-artifacts"); }
    private static ToolInvocation invocation() {
        return new ToolInvocation(RunId.of("run"), TurnId.of("provider-turn"), ToolCallId.of("call"), "apply_patch", ToolInput.json("{}"), Map.of());
    }
}
