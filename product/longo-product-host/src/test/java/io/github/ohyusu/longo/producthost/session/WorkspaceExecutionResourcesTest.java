package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import io.github.ohyusu.longo.session.file.SessionStorageKey;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Real Local creation lookup and resource documents; READY is a controlled resource fixture, not a worker qualification. */
class WorkspaceExecutionResourcesTest {
    @TempDir Path temporary;
    private static final String DOMAIN = "sha256:" + "d".repeat(64);
    private static final WorkspaceExecutionResources.Access PREPARE = WorkspaceExecutionResources.Access.PREPARE_MUTATION;

    @Test void resolvesOriginalFullRefAndReadsUnderCompleteWWithoutOpeningOrRecoveringWorkspace() throws Exception {
        try (var fixture = fixture(true)) {
            var f = fixture.original;
            var facade = facade(f, (s, a) -> assertEquals(PREPARE, a));
            var before = snapshot(fixture.committed.originalPackage());
            var targetBefore = snapshot(fixture.plan.executionWorkspace());
            var binding = facade.resolveOriginal(fixture.session(), PREPARE).toCompletableFuture().join();
            assertEquals(fixture.session(), binding.sessionRef());
            assertEquals(f.store().storeId(), binding.storeId());
            assertEquals(fixture.plan.resourceOperationId(), binding.resourceOperationId());
            assertEquals("sha256:" + fixture.committed.digest(), binding.planDigest());
            assertEquals(DOMAIN, binding.executionDomainRef());
            assertFalse(binding.toString().contains(fixture.plan.executionWorkspace().toString()));
            String text = facade.withPreparedObservation(binding, PREPARE, paths -> {
                assertEquals(fixture.plan.executionWorkspace(), paths.root());
                for (Path required : fixture.required())
                    assertThrows(IllegalStateException.class, () -> WorkspaceRunLeases.acquireRunLease(required));
                return Files.readString(paths.existingFile("hello.txt"));
            }).toCompletableFuture().join();
            assertEquals("original\n", text);
            assertEquals(before, snapshot(fixture.committed.originalPackage()));
            assertEquals(targetBefore, snapshot(fixture.plan.executionWorkspace()));
            for (Path required : fixture.required())
                try (var held = WorkspaceRunLeases.acquireRunLease(required)) { assertNotNull(held); }
            assertEquals(1, f.sessions().size());
            assertEquals(0, f.models().get());
        }
    }

    @Test void preparingResourceAndSameIdInAnotherScopeCannotResolveAWorkspace() throws Exception {
        try (var fixture = fixture(false)) {
            var facade = facade(fixture.original, (s, a) -> {});
            var pending = assertThrows(CompletionException.class,
                    () -> facade.resolveOriginal(fixture.session(), PREPARE).toCompletableFuture().join());
            assertEquals("session.workspace-not-ready", pending.getCause().getMessage());
            var other = SessionRef.of("another-scope", fixture.session().sessionId());
            assertThrows(IllegalArgumentException.class, () -> facade.resolveOriginal(other, PREPARE));
            assertFalse(Files.exists(fixture.plan.executionWorkspace()));
            assertEquals(1, fixture.original.sessions().size());
        }
    }

    @Test void currentAuthorityAndResourceRevocationRejectRetainedBindingsBeforeObservation() throws Exception {
        try (var fixture = fixture(true)) {
            var allowed = new AtomicBoolean(true);
            var reads = new AtomicInteger();
            var facade = facade(fixture.original, (s, a) -> {
                if (!allowed.get()) throw new IllegalStateException("resource-revoked");
            });
            var binding = facade.resolveOriginal(fixture.session(), PREPARE).toCompletableFuture().join();
            allowed.set(false);
            assertThrows(IllegalStateException.class, () -> facade.withPreparedObservation(binding, PREPARE,
                    paths -> reads.incrementAndGet()));
            allowed.set(true);
            fixture.original.readAllowed().set(false);
            assertThrows(CompletionException.class, () -> facade.withPreparedObservation(binding, PREPARE,
                    paths -> reads.incrementAndGet()).toCompletableFuture().join());
            assertEquals(0, reads.get());
            assertEquals("original\n", Files.readString(fixture.plan.executionWorkspace().resolve("hello.txt")));
        }
    }

    @Test void heldWPermissionRevocationAndGitConflictNeverReachReader() throws Exception {
        try (var fixture = fixture(true)) {
            var checks = new AtomicInteger();
            var revokeAt = new AtomicInteger(Integer.MAX_VALUE);
            var facade = facade(fixture.original, (s, a) -> {
                if (checks.incrementAndGet() == revokeAt.get()) throw new IllegalStateException("resource-revoked-under-W");
            });
            var binding = facade.resolveOriginal(fixture.session(), PREPARE).toCompletableFuture().join();
            var reads = new AtomicInteger();
            checks.set(0); revokeAt.set(3);
            var denied = assertThrows(CompletionException.class, () -> facade.withPreparedObservation(binding, PREPARE,
                    paths -> reads.incrementAndGet()).toCompletableFuture().join());
            assertEquals("resource-revoked-under-W", denied.getCause().getMessage());
            revokeAt.set(Integer.MAX_VALUE);
            try (var conflict = WorkspaceRunLeases.acquireRunLease(fixture.plan.targetGitDirectory())) {
                assertThrows(CompletionException.class, () -> facade.withPreparedObservation(binding, PREPARE,
                        paths -> reads.incrementAndGet()).toCompletableFuture().join());
            }
            assertEquals(0, reads.get());
            for (Path required : fixture.required())
                try (var held = WorkspaceRunLeases.acquireRunLease(required)) { assertNotNull(held); }
        }
    }

    @Test void registeredDomainAndStoreCannotAdoptAnotherBindingsIdentity() throws Exception {
        try (var fixture = fixture(true)) {
            var facade = facade(fixture.original, (s, a) -> {});
            var binding = facade.resolveOriginal(fixture.session(), PREPARE).toCompletableFuture().join();
            var otherDomain = new WorkspaceExecutionResources(fixture.original.store(), fixture.original.access(),
                    "sha256:" + "e".repeat(64), (s, a) -> fail("must reject domain before access"));
            assertThrows(IllegalStateException.class, () -> otherDomain.revalidateOriginal(binding, PREPARE));
            var otherStore = ProductResourceStore.initializeFresh(fixture.original.data().getParent().resolve("other-data"),
                    fixture.plan.sourceRepositoryRoot().resolve(fixture.plan.sourceWorkspaceRelative()),
                    io.github.ohyusu.longo.producthost.configuration.ProductModelProfile.parse("deepseek", "fixture", "max", 131072, "FIXED"));
            var other = new WorkspaceExecutionResources(otherStore, fixture.original.access(), DOMAIN,
                    (s, a) -> fail("must reject store before access"));
            assertThrows(IllegalStateException.class, () -> other.revalidateOriginal(binding, PREPARE));
        }
    }

    @Test void originalPlanMetadataChangeAndPathAliasFailBeforeObservation() throws Exception {
        try (var fixture = fixture(true)) {
            var facade = facade(fixture.original, (s, a) -> {});
            var binding = facade.resolveOriginal(fixture.session(), PREPARE).toCompletableFuture().join();
            var reads = new AtomicInteger();
            Path metadata = fixture.committed.originalPackage().resolve("metadata.json");
            byte[] original = Files.readAllBytes(metadata);
            var changed = WorkspaceResourceDocuments.read(original, WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
            ((tools.jackson.databind.node.ObjectNode) changed.get("resourceRelation")).put("planDigest", "f".repeat(64));
            Files.write(metadata, WorkspaceResourceDocuments.encode(changed, WorkspaceResourcePlan.MAX_DOCUMENT_BYTES));
            assertThrows(IllegalStateException.class, () -> facade.withPreparedObservation(binding, PREPARE,
                    paths -> reads.incrementAndGet()));
            Files.write(metadata, original);
            Path displaced = fixture.plan.targetRepositoryRoot().resolve("displaced-workspace");
            Files.move(fixture.plan.executionWorkspace(), displaced);
            Files.createSymbolicLink(fixture.plan.executionWorkspace(), displaced);
            assertThrows(CompletionException.class, () -> facade.withPreparedObservation(binding, PREPARE,
                    paths -> reads.incrementAndGet()).toCompletableFuture().join());
            assertEquals(0, reads.get());
            assertEquals("original\n", Files.readString(displaced.resolve("hello.txt")));
        }
    }

    private static WorkspaceExecutionResources facade(WorkspaceResourceAdmissionTest.Fixture fixture,
            WorkspaceExecutionResources.CurrentAccess access) {
        return new WorkspaceExecutionResources(fixture.store(), fixture.access(), DOMAIN, access);
    }

    Fixture fixture(boolean ready) throws Exception {
        var factory = new WorkspaceResourceAdmissionTest();
        factory.temporary = temporary;
        var original = factory.fixture();
        try {
            var old = original.plan();
            var alias = ProductSessionIdentity.alias(original.created().result().sessionRef());
            var key = SessionStorageKey.of(alias);
            var target = old.targetRepositoryRoot().resolveSibling(key);
            var plan = new WorkspaceResourcePlan(old.storeId(), old.layoutVersion(), alias, key, old.resourceOperationId(),
                    old.sourceRepositoryRoot(), old.sourceGitCommonDirectory(), old.sourceWorkspaceRelative(),
                    old.sourceBaseBranch(), old.sourceBaseCommit(), old.sourceDirty(), old.sourceCapabilityDigest(),
                    old.checkoutPolicySnapshot(), target, target.resolve(".git"), target.resolve(old.sourceWorkspaceRelative()),
                    old.taskRef(), old.materializationBudget(), old.createdAt());
            var committed = original.admission((s, p) -> {}, p -> {}).prepare(original.created().lookupRef(),
                    original.created().result().sessionRef(), plan, "");
            if (ready) {
                OwnerPrivateStateFiles.privateDirectory(plan.targetGitDirectory(), "fixture Git");
                OwnerPrivateStateFiles.privateDirectory(plan.executionWorkspace(), "fixture Workspace");
                Files.writeString(plan.executionWorkspace().resolve("hello.txt"), "original\n");
                Path metadata = committed.originalPackage().resolve("metadata.json");
                var document = WorkspaceResourceDocuments.read(Files.readAllBytes(metadata), WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
                ((tools.jackson.databind.node.ObjectNode) document.get("resourceRelation")).put("workspacePreparation", "READY");
                Files.write(metadata, WorkspaceResourceDocuments.encode(document, WorkspaceResourcePlan.MAX_DOCUMENT_BYTES));
            }
            return new Fixture(original, plan, committed);
        } catch (Throwable failure) {
            original.close();
            throw failure;
        }
    }

    record Fixture(WorkspaceResourceAdmissionTest.Fixture original, WorkspaceResourcePlan plan,
            WorkspaceResourcePreparation.CommittedResourcePlan committed) implements AutoCloseable {
        SessionRef session() { return original.created().result().sessionRef(); }
        java.util.List<Path> required() { return java.util.List.of(plan.targetRepositoryRoot(), plan.targetGitDirectory(), plan.executionWorkspace()); }
        public void close() { original.close(); }
    }

    private static Map<String, String> snapshot(Path root) throws Exception {
        var result = new TreeMap<String, String>();
        try (var paths = Files.walk(root)) {
            for (var path : paths.filter(Files::isRegularFile).toList())
                result.put(root.relativize(path).toString(), WorkspaceResourceDocuments.digest(Files.readAllBytes(path)));
        }
        return result;
    }
}
