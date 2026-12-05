package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ProductSessionServiceTest {
    @TempDir Path temporary;
    private static final CommandIntentInput.IntentActor ACTOR = new CommandIntentInput.IntentActor(
            "local-resource-test", "actor", CommandIntentInput.ActorKind.SERVICE);

    @Test void sameLocalIdInTwoScopesHasIndependentNavigationStorageAndCommandKeys() throws Exception {
        try (var f = fixture()) {
            var assembly = assembly(f.access(), f.store());
            var catalog = new ProductSessionCatalog(assembly);
            var left = SessionRef.of("scope-a", "same-session-id");
            var right = SessionRef.of("scope-b", "same-session-id");
            assertNotEquals(ProductSessionIdentity.alias(left), ProductSessionIdentity.alias(right));
            assertNotEquals(ProductSessionIdentity.storageKey(left), ProductSessionIdentity.storageKey(right));
            assertNotEquals(ProductSessionIdentity.alias(SessionRef.of("scope-a", "b")),
                    ProductSessionIdentity.alias(SessionRef.of("scope", "a-b")));
            projectFixture(catalog, f.created().receipt(), left, "parent-a");
            projectFixture(catalog, f.created().receipt(), right, "parent-b");
            catalog.requireProjection(left); catalog.requireProjection(right);
            var key = CommandKey.of("same-submit-key");
            var l = catalog.prepare(CommandLookupRef.of(left.scope(), key), Optional.of(left), CommandReceipt.Kind.SUBMIT, submitIntent(left));
            var r = catalog.prepare(CommandLookupRef.of(right.scope(), key), Optional.of(right), CommandReceipt.Kind.SUBMIT, submitIntent(right));
            assertTrue(l.first()); assertTrue(r.first());
            assertEquals(l.fingerprint(), catalog.find(l.lookup(), Optional.of(left)).orElseThrow().fingerprint());
            assertEquals(r.fingerprint(), catalog.find(r.lookup(), Optional.of(right)).orElseThrow().fingerprint());
            assertNotEquals(l.fingerprint(), r.fingerprint());
            assertEquals(2, files(f.data().resolve("catalog-v10/session-projections")));
        }
    }

    @Test void copiedNavigationForAnotherScopeCannotOpenTheOriginalSession() throws Exception {
        try (var f = fixture()) {
            var access = new FaultAccess(f.access());
            try (var service = new ProductSessionService(assembly(access, f.store()))) {
                var created = accepted(service.create(scope(f), CreateSessionRequest.defaults(), CommandKey.of("navigation")).toCompletableFuture().join());
                SessionRef original = created.result().sessionRef();
                SessionRef wrong = SessionRef.of("wrong-scope", original.sessionId());
                Path projections = f.data().resolve("catalog-v10/session-projections");
                Path forged = projections.resolve(ProductSessionIdentity.storageKey(wrong) + ".json");
                Files.copy(projections.resolve(ProductSessionIdentity.storageKey(original) + ".json"), forged);
                OwnerPrivateStateFiles.ownerOnlyFile(forged);
                var failure = assertThrows(IllegalStateException.class, () -> service.snapshot(wrong));
                assertEquals("product.session-reference-mismatch", failure.getMessage());
                assertEquals(0, access.handles.get());
            }
        }
    }

    @Test void lostReplyRecoversOriginalReceiptAfterServiceReopenWithoutAnotherSessionOrSend() throws Exception {
        try (var f = fixture()) {
            int baseline = f.sessions().size();
            var access = new FaultAccess(f.access()); access.dropAfterAccept = true;
            var key = CommandKey.of("lost-initial-create");
            var originalScope = scope(f);
            try (var first = new ProductSessionService(assembly(access, f.store()))) {
                var exchange = first.create(originalScope, CreateSessionRequest.defaults(), key).toCompletableFuture().join();
                assertInstanceOf(CommandReply.AcceptanceUnconfirmed.class, exchange.command());
                assertEquals(CommandLookupRef.of(originalScope.value(), key), exchange.command().lookupRef());
            }
            var reopened = ProductResourceStore.openExisting(f.data(), f.plan().sourceRepositoryRoot().resolve(f.plan().sourceWorkspaceRelative()),
                    io.github.ohyusu.longo.producthost.configuration.ProductModelProfile.parse("deepseek", "fixture", "max", 131072, "FIXED"));
            try (var recovered = new ProductSessionService(assembly(access, reopened))) {
                var reply = accepted(recovered.create(originalScope, CreateSessionRequest.defaults(), key).toCompletableFuture().join());
                assertEquals(access.accepted.get().receipt(), reply.receipt());
                assertEquals(access.accepted.get().result(), reply.result());
                assertEquals(1, access.creates.get()); assertEquals(1, access.lookups.get());
                assertEquals(baseline + 1, f.sessions().size()); assertEquals(0, f.models().get());
                assertEquals(1, files(f.data().resolve("catalog-v10/session-projections")));
            }
        }
    }

    @Test void absentOriginalLookupNeverSilentlyResendsOrAllocatesReplacementKey() throws Exception {
        try (var f = fixture()) {
            int baseline = f.sessions().size();
            var access = new FaultAccess(f.access()); access.failBeforeSend = true;
            try (var service = new ProductSessionService(assembly(access, f.store()))) {
                var originalScope = scope(f); var key = CommandKey.of("unconfirmed-create");
                var first = service.create(originalScope, CreateSessionRequest.defaults(), key).toCompletableFuture().join();
                var second = service.create(originalScope, CreateSessionRequest.defaults(), key).toCompletableFuture().join();
                assertInstanceOf(CommandReply.AcceptanceUnconfirmed.class, first.command());
                var unknown = assertInstanceOf(CommandReply.AcceptanceUnconfirmed.class, second.command());
                assertEquals(CommandReply.AcceptanceUnconfirmed.Reason.AUTHORITY_UNDETERMINED, unknown.reason());
                assertEquals(first.command().lookupRef(), unknown.lookupRef());
                assertEquals(1, access.creates.get()); assertEquals(1, access.lookups.get());
                assertEquals(baseline, f.sessions().size()); assertEquals(0, f.models().get());
            }
        }
    }

    @Test void nullOriginalLookupRetainsUnconfirmedIntentAndCanRecoverWithoutResending() throws Exception {
        try (var f = fixture()) {
            int baseline = f.sessions().size();
            var access = new FaultAccess(f.access()); access.dropAfterAccept = true;
            var originalScope = scope(f); var key = CommandKey.of("null-original-lookup");
            try (var service = new ProductSessionService(assembly(access, f.store()))) {
                var first = service.create(originalScope, CreateSessionRequest.defaults(), key).toCompletableFuture().join();
                access.nullLookup = true;
                var second = service.create(originalScope, CreateSessionRequest.defaults(), key).toCompletableFuture().join();
                var unknown = assertInstanceOf(CommandReply.AcceptanceUnconfirmed.class, second.command());
                assertEquals(CommandReply.AcceptanceUnconfirmed.Reason.INVALID_REPLY, unknown.reason());
                assertEquals(first.command().lookupRef(), unknown.lookupRef());
                access.nullLookup = false;
                var recovered = accepted(service.create(originalScope, CreateSessionRequest.defaults(), key).toCompletableFuture().join());
                assertEquals(access.accepted.get().receipt(), recovered.receipt());
                assertEquals(1, access.creates.get()); assertEquals(2, access.lookups.get());
                assertEquals(baseline + 1, f.sessions().size()); assertEquals(0, f.models().get());
            }
        }
    }

    @Test void missingAndPreparingWorkspaceRejectBeforeSubmitOrPersistingSubmissionIntent() throws Exception {
        try (var f = fixture()) {
            var access = new FaultAccess(f.access());
            try (var service = new ProductSessionService(assembly(access, f.store()))) {
                var created = accepted(service.create(scope(f), CreateSessionRequest.defaults(), CommandKey.of("workspace-create")).toCompletableFuture().join());
                SessionRef ref = created.result().sessionRef();
                var request = SubmitRequest.text("do not run before workspace is READY"); var key = CommandKey.of("submit-once");
                assertEquals("session.workspace-not-ready", assertThrows(IllegalStateException.class, () -> service.submit(ref, request, key)).getMessage());
                var original = f.plan(); var alias = ProductSessionIdentity.alias(ref); var storage = ProductSessionIdentity.storageKey(ref);
                Path target = original.targetRepositoryRoot().getParent().resolve(storage);
                var plan = new WorkspaceResourcePlan(original.storeId(), original.layoutVersion(), alias, storage, UUID.randomUUID(),
                        original.sourceRepositoryRoot(), original.sourceGitCommonDirectory(), original.sourceWorkspaceRelative(),
                        original.sourceBaseBranch(), original.sourceBaseCommit(), original.sourceDirty(), original.sourceCapabilityDigest(),
                        original.checkoutPolicySnapshot(), target, target.resolve(".git"), target.resolve(original.sourceWorkspaceRelative()),
                        original.taskRef(), original.materializationBudget(), original.createdAt());
                var preparing = f.admission((s,p) -> {}, p -> {}).prepare(created.lookupRef(), ref, plan, "");
                assertEquals("PREPARING", WorkspaceResourceDocuments.string(WorkspaceResourceDocuments.object(
                        WorkspaceResourceDocuments.read(Files.readAllBytes(preparing.originalPackage().resolve("metadata.json")),
                                WorkspaceResourcePlan.MAX_DOCUMENT_BYTES), "resourceRelation"), "workspacePreparation"));
                assertEquals("session.workspace-not-ready", assertThrows(IllegalStateException.class, () -> service.submit(ref, request, key)).getMessage());
                assertEquals(0, access.handles.get()); assertEquals(0, f.models().get());
                var catalog = new ProductSessionCatalog(assembly(access, f.store()));
                assertTrue(catalog.find(CommandLookupRef.of(ref.scope(), key), Optional.of(ref)).isEmpty());
            }
        }
    }

    @Test void projectionFailureRetainsAuthoritativeAcceptedAndCloseDoesNotCloseBorrowedAccess() throws Exception {
        try (var f = fixture()) {
            var access = new FaultAccess(f.access());
            access.afterCreate = () -> {
                try {
                    Path broken = f.data().resolve("catalog-v10/session-projections"); Files.writeString(broken, "blocked");
                    OwnerPrivateStateFiles.ownerOnlyFile(broken);
                } catch (Exception failure) { throw new RuntimeException(failure); }
            };
            var service = new ProductSessionService(assembly(access, f.store()));
            var exchange = service.create(scope(f), CreateSessionRequest.defaults(), CommandKey.of("projection-failure")).toCompletableFuture().join();
            assertSame(access.accepted.get(), exchange.command());
            assertEquals(Optional.of("product.client-projection-unavailable"), exchange.projectionFailure());
            service.close();
            assertThrows(IllegalStateException.class, service::creationScope);
            assertEquals(CommandLookup.Status.FOUND, access.creationCommand(exchange.command().lookupRef()).toCompletableFuture().join().status());
            assertEquals(0, access.closed.get()); assertEquals(0, f.models().get());
        }
    }

    @Test void cancelledObservationStillDetachesAfterOriginalReadSettlesWithoutCancellingAuthority() throws Exception {
        for (boolean failRead : new boolean[] { false, true }) {
            try (var f = observationFixture(failRead ? "cancel-failure" : "cancel-success")) {
                var access = new DelayedObservationAccess(f.access());
                try (var service = new ProductSessionService(assembly(access, f.store()))) {
                    var created = accepted(service.create(scope(f), CreateSessionRequest.defaults(),
                            CommandKey.of("observation-create")).toCompletableFuture().join());
                    var observation = service.snapshot(created.result().sessionRef()).toCompletableFuture();
                    assertEquals(1, access.handles.get());
                    assertTrue(observation.cancel(true));
                    assertFalse(access.read.isDone(), "caller cancellation must not cancel the original read");
                    assertEquals(0, access.detaches.get(), "an in-flight read retains its borrowed handle");
                    service.close();
                    assertEquals(0, access.closed.get());
                    if (failRead) access.read.completeExceptionally(new IllegalStateException("original-read-failure"));
                    else access.read.complete(access.originalSnapshot);
                    assertEquals(1, access.detaches.get(),
                            "original read settled, but cancellation suppressed the borrowed handle's detach");
                    assertTrue(observation.isCancelled());
                    assertFalse(access.read.isCancelled());
                    assertEquals(CommandLookup.Status.FOUND, f.access().creationCommand(created.lookupRef())
                            .toCompletableFuture().join().status());
                    assertEquals(0, f.models().get());
                }
                assertEquals(0, access.closed.get());
            }
        }
    }

    @Test void observationSuccessAndFailureSurviveDetachFailureAndKeepBorrowedAccessOpen() throws Exception {
        for (boolean failRead : new boolean[] { false, true }) {
            for (boolean failDetach : new boolean[] { false, true }) {
                try (var f = observationFixture("completion-" + failRead + "-" + failDetach)) {
                    var access = new DelayedObservationAccess(f.access());
                    access.failDetach = failDetach;
                    try (var service = new ProductSessionService(assembly(access, f.store()))) {
                        var created = accepted(service.create(scope(f), CreateSessionRequest.defaults(),
                                CommandKey.of("observation-create")).toCompletableFuture().join());
                        var observation = service.snapshot(created.result().sessionRef()).toCompletableFuture();
                        if (failRead) {
                            var failure = new IllegalStateException("original-read-failure");
                            assertTrue(access.read.completeExceptionally(failure));
                            assertSame(failure, assertThrows(CompletionException.class, observation::join).getCause());
                        } else {
                            assertTrue(access.read.complete(access.originalSnapshot));
                            assertSame(access.originalSnapshot, observation.join());
                        }
                        assertEquals(1, access.detaches.get());
                        assertFalse(access.read.isCancelled());
                        assertEquals(0, access.closed.get());
                        assertEquals(0, f.models().get());
                        assertEquals(CommandLookup.Status.FOUND, f.access().creationCommand(created.lookupRef())
                                .toCompletableFuture().join().status());
                    }
                    assertEquals(0, access.closed.get());
                }
            }
        }
    }

    @Test void synchronousObservationFailureStillDetachesOnceWithoutClosingBorrowedAccess() throws Exception {
        for (boolean failDetach : new boolean[] { false, true }) {
            try (var f = observationFixture("synchronous-" + failDetach)) {
                var access = new DelayedObservationAccess(f.access());
                access.failDetach = failDetach;
                access.synchronousFailure = new IllegalStateException("synchronous-read-failure");
                try (var service = new ProductSessionService(assembly(access, f.store()))) {
                    var created = accepted(service.create(scope(f), CreateSessionRequest.defaults(),
                            CommandKey.of("observation-create")).toCompletableFuture().join());
                    assertSame(access.synchronousFailure, assertThrows(IllegalStateException.class,
                            () -> service.snapshot(created.result().sessionRef())));
                    assertEquals(1, access.detaches.get());
                    assertFalse(access.read.isDone());
                    assertEquals(0, access.closed.get());
                    assertEquals(0, f.models().get());
                }
                assertEquals(0, access.closed.get());
            }
        }
    }

    private WorkspaceResourceAdmissionTest.Fixture observationFixture(String name) throws Exception {
        var factory = new WorkspaceResourceAdmissionTest();
        factory.temporary = Files.createDirectory(temporary.resolve(name));
        return factory.fixture();
    }

    /** Real public authority and borrowed handle; only delivery of a read result is controlled. */
    private static final class DelayedObservationAccess implements SessionAccess, AutoCloseable {
        final SessionAccess original;
        final CompletableFuture<SessionSnapshot> read = new CompletableFuture<>();
        final AtomicInteger handles = new AtomicInteger(), detaches = new AtomicInteger(), closed = new AtomicInteger();
        SessionSnapshot originalSnapshot;
        IllegalStateException synchronousFailure;
        boolean failDetach;
        DelayedObservationAccess(SessionAccess original) { this.original = original; }
        public CompletionStage<ParentScopeView> creationScope() { return original.creationScope(); }
        public CompletionStage<CommandReply<CommandReceipt.SessionCreated>> createSession(
                ParentScopeRef scope, CreateSessionRequest request, CommandKey key) {
            return original.createSession(scope, request, key);
        }
        public CompletionStage<CommandReply<CommandReceipt.SessionForked>> forkSession(
                ParentScopeRef scope, ForkSessionRequest request, CommandKey key) {
            return original.forkSession(scope, request, key);
        }
        public CompletionStage<CommandLookup> creationCommand(CommandLookupRef lookup) {
            return original.creationCommand(lookup);
        }
        public SessionHandle session(SessionRef ref) {
            handles.incrementAndGet();
            var handle = original.session(ref);
            return (SessionHandle) Proxy.newProxyInstance(SessionHandle.class.getClassLoader(),
                    new Class<?>[] { SessionHandle.class }, (proxy, method, args) -> {
                        if (method.getName().equals("snapshot")) {
                            if (synchronousFailure != null) throw synchronousFailure;
                            originalSnapshot = handle.snapshot().toCompletableFuture().join();
                            return read;
                        }
                        if (method.getName().equals("close")) {
                            detaches.incrementAndGet();
                            handle.close();
                            if (failDetach) throw new IllegalStateException("injected-detach-failure");
                            return null;
                        }
                        try { return method.invoke(handle, args); }
                        catch (InvocationTargetException failure) { throw failure.getCause(); }
                    });
        }
        public void close() { closed.incrementAndGet(); }
    }

    private static void projectFixture(ProductSessionCatalog catalog, CommandReceipt template, SessionRef ref, String parent) {
        var lookup = CommandLookupRef.of(parent, CommandKey.of("same-create-key"));
        var input = new CommandIntentInput.CreateSession(parent, ACTOR,
                new CommandIntentInput.CreateRequest(Optional.empty(), Optional.empty(), Optional.empty()), Optional.empty());
        var intent = catalog.prepare(lookup, Optional.empty(), CommandReceipt.Kind.CREATE_SESSION, input);
        var receipt = CommandReceipt.of(CommandRef.of(parent, "create-command"), CommandReceipt.Kind.CREATE_SESSION,
                IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, intent.fingerprint()), template.admittedRevision(),
                template.acceptedAt(), template.effectiveProfile(), CommandReceipt.SessionCreated.of(ref));
        catalog.accepted(intent, receipt);
    }
    private static CommandIntentInput submitIntent(SessionRef ref) {
        var raw = new CommandIntentInput.SubmitRequest(new CommandIntentInput.UserInput(
                SubmitRequest.text("original").content(), Optional.empty()), Optional.empty(), OptionalLong.empty(),
                Optional.empty(), Optional.empty(), Optional.empty());
        return new CommandIntentInput.Submit(ref, ACTOR, raw, Optional.empty());
    }
    private static ProductSessionAssembly assembly(SessionAccess access, ProductResourceStore store) {
        return ProductSessionAssembly.ephemeralDevelopment(access, ACTOR, store, session -> {});
    }
    private static ParentScopeRef scope(WorkspaceResourceAdmissionTest.Fixture f) { return ParentScopeRef.of(f.created().lookupRef().scope()); }
    @SuppressWarnings("unchecked")
    private static CommandReply.Accepted<CommandReceipt.SessionCreated> accepted(ProductSessionService.Exchange<CommandReceipt.SessionCreated> value) {
        assertTrue(value.projectionFailure().isEmpty());
        return (CommandReply.Accepted<CommandReceipt.SessionCreated>) assertInstanceOf(CommandReply.Accepted.class, value.command());
    }
    private WorkspaceResourceAdmissionTest.Fixture fixture() throws Exception {
        var factory = new WorkspaceResourceAdmissionTest(); factory.temporary = temporary; return factory.fixture();
    }
    private static long files(Path directory) throws Exception { try (var paths = Files.list(directory)) { return paths.count(); } }

    private static final class FaultAccess implements SessionAccess, AutoCloseable {
        final SessionAccess original;
        final AtomicInteger creates = new AtomicInteger(), lookups = new AtomicInteger(), handles = new AtomicInteger(), closed = new AtomicInteger();
        final AtomicReference<CommandReply.Accepted<CommandReceipt.SessionCreated>> accepted = new AtomicReference<>();
        boolean dropAfterAccept, failBeforeSend, nullLookup;
        Runnable afterCreate = () -> {};
        FaultAccess(SessionAccess original) { this.original = original; }
        public CompletionStage<ParentScopeView> creationScope() { return original.creationScope(); }
        public CompletionStage<CommandReply<CommandReceipt.SessionCreated>> createSession(ParentScopeRef scope, CreateSessionRequest request, CommandKey key) {
            creates.incrementAndGet();
            if (failBeforeSend) return CompletableFuture.failedFuture(new IllegalStateException("simulated unavailable transport"));
            return original.createSession(scope, request, key).thenApply(reply -> {
                if (reply instanceof CommandReply.Accepted<CommandReceipt.SessionCreated> value) accepted.set(value);
                afterCreate.run();
                if (dropAfterAccept) throw new IllegalStateException("simulated lost accepted reply");
                return reply;
            });
        }
        public CompletionStage<CommandLookup> creationCommand(CommandLookupRef lookup) {
            lookups.incrementAndGet();
            return nullLookup ? CompletableFuture.completedFuture(null) : original.creationCommand(lookup);
        }
        public SessionHandle session(SessionRef ref) { handles.incrementAndGet(); return original.session(ref); }
        public void close() { closed.incrementAndGet(); }
    }
}
