package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.durable.material.ScopeContext;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.service.ManagedDomain;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Original lookup and committed-preload components; actual PG pre-start lifecycle is a separate consumer. */
class ManagedWorkspaceBootstrapTest {
    @TempDir Path temporary;
    private static final ScopeContext SOURCE = new ScopeContext("test-source", "tenant", "application");
    private static final CommandIntentInput.IntentActor ACTOR = new CommandIntentInput.IntentActor(
            "local-resource-test", "actor", CommandIntentInput.ActorKind.SERVICE);

    @Test void bridgeRequiresExactSingleSourceAndCurrentReadAndExposesNoWriteOrClose() throws Exception {
        try (var f = fixture()) {
            var allowed = new AtomicBoolean(true); var registered = new AtomicBoolean(true); var reads = new AtomicInteger();
            var owner = new TrustedOwner(ACTOR, "sha256:" + "1".repeat(64), action -> action == TrustedOwner.Action.READ && allowed.get());
            var access = new ManagedOriginalSessionAccess(SOURCE, "execution", owner, () -> {
                if (!registered.get()) throw new IllegalStateException("registration revoked");
            });
            assertThrows(CompletionException.class, () -> access.creationCommand(f.created().lookupRef()).toCompletableFuture().join());
            var wrong = new ManagedDomain.OriginalSessionSource(new ScopeContext("wrong-source", "tenant", "application"),
                    "execution", (o, lookup) -> { throw new AssertionError(); });
            assertThrows(IllegalStateException.class, () -> access.bind(wrong));
            var original = new ManagedDomain.OriginalSessionSource(SOURCE, "execution", (actualOwner, lookup) -> {
                assertSame(owner, actualOwner); reads.incrementAndGet();
                return f.access().creationCommand(lookup).toCompletableFuture().join();
            });
            access.bind(original); assertThrows(IllegalStateException.class, () -> access.bind(original));
            assertEquals(f.created().receipt(), access.creationCommand(f.created().lookupRef()).toCompletableFuture().join()
                    .commandView().orElseThrow().receipt());
            allowed.set(false);
            assertThrows(CompletionException.class, () -> access.creationCommand(f.created().lookupRef()).toCompletableFuture().join());
            allowed.set(true); registered.set(false);
            assertThrows(CompletionException.class, () -> access.creationCommand(f.created().lookupRef()).toCompletableFuture().join());
            assertEquals(1, reads.get());
            assertThrows(CompletionException.class, () -> access.createSession(ParentScopeRef.of(f.created().lookupRef().scope()),
                    CreateSessionRequest.defaults(), CommandKey.of("forbidden")).toCompletableFuture().join());
            assertThrows(UnsupportedOperationException.class, () -> access.session(f.created().result().sessionRef()));
            assertEquals(1, f.sessions().size()); assertEquals(0, f.models().get());
        }
    }

    @Test void preloadReadsOnlyCommittedOriginalPackagesAndDoesNotPromoteRetainedIntents() throws Exception {
        try (var f = fixture()) {
            var session = f.created().result().sessionRef(); var plan = plan(f);
            Path intents = Files.createDirectory(f.data().resolve("catalog-v10/resource-requests"));
            Files.write(intents.resolve("unfinished.plan.json"), WorkspaceResourceDocuments.plan(plan));
            var loaded = new ArrayList<SessionRef>();
            ManagedWorkspacePreload.restore(f.store(), () -> {}, ref -> { loaded.add(ref); return CompletableFuture.completedFuture(null); });
            assertTrue(loaded.isEmpty());
            var committed = f.admission((s,p) -> {}, p -> {}).prepare(f.created().lookupRef(), session, plan, "");
            var before = snapshot(f.data());
            ManagedWorkspacePreload.restore(f.store(), () -> {}, ref -> {
                loaded.add(ref);
                return new WorkspaceResourceCreation(f.access()).recover(f.store(), ProductSessionIdentity.alias(ref)).thenApply(found -> {
                    assertEquals(committed.digest(), found.digest()); return null;
                });
            });
            assertEquals(List.of(session), loaded); assertEquals(before, snapshot(f.data()));
            assertEquals(1, f.sessions().size()); assertEquals(0, f.models().get());
            assertFalse(Files.exists(plan.targetRepositoryRoot()));
        }
    }

    @Test void malformedCommittedBindingAndCurrentReadFailureAbortPreloadBeforeReturning() throws Exception {
        try (var f = fixture()) {
            var committed = f.admission((s,p) -> {}, p -> {}).prepare(f.created().lookupRef(), f.created().result().sessionRef(), plan(f), "");
            f.readAllowed().set(false);
            assertThrows(CompletionException.class, () -> ManagedWorkspacePreload.restore(f.store(), () -> {}, ref ->
                    new WorkspaceResourceCreation(f.access()).recover(f.store(), ProductSessionIdentity.alias(ref)).thenApply(found -> null)));
            f.readAllowed().set(true);
            Files.writeString(committed.originalPackage().resolve("resource-binding.json"), "{}");
            var reads = new AtomicInteger();
            assertThrows(RuntimeException.class, () -> ManagedWorkspacePreload.restore(f.store(), () -> {}, ref -> {
                reads.incrementAndGet(); return CompletableFuture.completedFuture(null);
            }));
            assertEquals(0, reads.get()); assertEquals(0, f.models().get());
        }
    }

    private WorkspaceResourceAdmissionTest.Fixture fixture() throws Exception {
        var factory = new WorkspaceResourceAdmissionTest(); factory.temporary = temporary; return factory.fixture();
    }
    private static WorkspaceResourcePlan plan(WorkspaceResourceAdmissionTest.Fixture f) {
        var p = f.plan(); var session = f.created().result().sessionRef();
        var alias = ProductSessionIdentity.alias(session); var owner = ProductSessionIdentity.storageKey(session);
        var target = p.targetRepositoryRoot().resolveSibling(owner);
        return new WorkspaceResourcePlan(p.storeId(), p.layoutVersion(), alias, owner, UUID.randomUUID(),
                p.sourceRepositoryRoot(), p.sourceGitCommonDirectory(), p.sourceWorkspaceRelative(), p.sourceBaseBranch(),
                p.sourceBaseCommit(), p.sourceDirty(), p.sourceCapabilityDigest(), p.checkoutPolicySnapshot(), target,
                target.resolve(".git"), target.resolve(p.sourceWorkspaceRelative()), p.taskRef(), p.materializationBudget(), p.createdAt());
    }
    private static Map<String,String> snapshot(Path root) throws Exception {
        var result = new TreeMap<String,String>();
        try (var paths = Files.walk(root)) {
            for (var path : paths.filter(Files::isRegularFile).toList())
                result.put(root.relativize(path).toString(), WorkspaceResourceDocuments.digest(Files.readAllBytes(path)));
        }
        return result;
    }
}
