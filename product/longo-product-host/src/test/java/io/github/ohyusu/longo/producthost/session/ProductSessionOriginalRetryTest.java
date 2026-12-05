package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Original-intent retry consumer tests. The shared Local fixture forbids model execution. */
class ProductSessionOriginalRetryTest {
    @TempDir Path temporary;
    private static final CommandIntentInput.IntentActor ACTOR = new CommandIntentInput.IntentActor(
            "local-resource-test", "actor", CommandIntentInput.ActorKind.SERVICE);

    @Test void retainedCreateBeforeFirstSendReopensAndCreatesOneOriginalTargetOnlyOnExplicitRetry() throws Exception {
        try (var f = fixture("reopen")) {
            var scope = scope(f); var key = CommandKey.of("original-unsent-create");
            var request = CreateSessionRequest.defaults();
            var catalog = new ProductSessionCatalog(assembly(f.access(), f.store()));
            var original = retainCreate(catalog, scope, key);
            byte[] originalBytes = original.canonical();
            int sessionsBefore = f.sessions().size();
            var reopened = ProductResourceStore.openExisting(f.data(),
                    f.plan().sourceRepositoryRoot().resolve(f.plan().sourceWorkspaceRelative()),
                    io.github.ohyusu.longo.producthost.configuration.ProductModelProfile.parse("deepseek", "fixture", "max", 131072, "FIXED"));
            var access = new RetryAccess(f.access());
            try (var service = new ProductSessionService(assembly(access, reopened))) {
                var ordinary = service.create(scope, request, key).toCompletableFuture().join();
                assertEquals(CommandReply.AcceptanceUnconfirmed.Reason.AUTHORITY_UNDETERMINED,
                        assertInstanceOf(CommandReply.AcceptanceUnconfirmed.class, ordinary.command()).reason());
                assertEquals(0, access.creates.get());
                assertEquals(sessionsBefore, f.sessions().size());
                var first = created(service.retryOriginalCreate(scope, request, key).toCompletableFuture().join());
                var again = created(service.retryOriginalCreate(scope, request, key).toCompletableFuture().join());
                assertEquals(CommandLookupRef.of(scope.value(), key), first.lookupRef());
                assertEquals(first.receipt(), again.receipt());
                assertEquals(first.result(), again.result());
                assertEquals(1, access.creates.get());
                assertEquals(3, access.creationReads.get());
                assertEquals(sessionsBefore + 1, f.sessions().size());
                assertEquals(0, f.models().get());
                assertArrayEquals(originalBytes, new ProductSessionCatalog(assembly(access, reopened))
                        .find(original.lookup(), Optional.empty()).orElseThrow().canonical());
            }
            assertEquals(0, access.closed.get());
        }
    }

    @Test void browserOutboxBeforeAnyServerOfferCanExplicitlyRecoverWithTheSameKey() throws Exception {
        try (var f = fixture("browser-original")) {
            var access = new RetryAccess(f.access());
            var scope = scope(f); var key = CommandKey.of("browser-unsent-create");
            try (var service = new ProductSessionService(assembly(access, f.store()))) {
                var first = created(service.retryOriginalCreate(scope, CreateSessionRequest.defaults(), key)
                        .toCompletableFuture().join());
                var second = created(service.retryOriginalCreate(scope, CreateSessionRequest.defaults(), key)
                        .toCompletableFuture().join());
                assertEquals(CommandLookupRef.of(scope.value(), key), first.lookupRef());
                assertEquals(first.receipt(), second.receipt());
                assertEquals(1, access.creates.get());
                assertEquals(2, access.creationReads.get());
                assertEquals(1, intentFiles(f.data()));
                assertEquals(0, f.models().get());
            }
        }
    }

    @Test void browserOriginalSubmitBeforeServerOfferIsRetainedButCannotBypassWorkspaceReadiness() throws Exception {
        try (var f = fixture("browser-submit")) {
            var access = new RetryAccess(f.access());
            var assembly = assembly(access, f.store());
            try (var service = new ProductSessionService(assembly)) {
                var created = created(service.create(scope(f), CreateSessionRequest.defaults(), CommandKey.of("navigation"))
                        .toCompletableFuture().join());
                var ref = created.result().sessionRef(); var key = CommandKey.of("browser-unsent-submit");
                var request = SubmitRequest.text("original browser intent");
                var catalog = new ProductSessionCatalog(assembly);
                assertTrue(catalog.find(CommandLookupRef.of(ref.scope(), key), Optional.of(ref)).isEmpty());
                assertNotReady(() -> service.retryOriginalSubmit(ref, request, key));
                var retained = catalog.find(CommandLookupRef.of(ref.scope(), key), Optional.of(ref)).orElseThrow();
                assertArrayEquals(CommandIntentCodec.encode(submitInput(ref, request)).bytes(), retained.canonical());
                assertEquals(1, access.commandReads.get());
                assertEquals(0, access.submits.get());
                assertEquals(0, f.models().get());
                assertThrows(IllegalArgumentException.class,
                        () -> service.retryOriginalSubmit(ref, SubmitRequest.text("changed"), key));
                assertEquals(1, access.commandReads.get());
            }
        }
    }

    @Test void retainedExactIntentStillRejectsChangedRequestOrActorBeforeLookupOrSend() throws Exception {
        try (var f = fixture("intent")) {
            var access = new RetryAccess(f.access());
            var catalog = new ProductSessionCatalog(assembly(access, f.store()));
            var scope = scope(f); var key = CommandKey.of("retained-create");
            var ref = f.created().result().sessionRef();
            var fork = new ForkSessionRequest(ref, new ForkSessionRequest.Prefix(1), CreateSessionRequest.defaults());
            try (var service = new ProductSessionService(assembly(access, f.store()))) {
                var retained = retainCreate(catalog, scope, key);
                var limits = CreateSessionRequest.of(Optional.empty(), Optional.empty(),
                        Optional.of(CreateSessionRequest.Limits.of(OptionalLong.of(2), OptionalLong.empty(), OptionalLong.empty())));
                var release = CreateSessionRequest.of(Optional.of("sha256:" + "a".repeat(64)), Optional.empty(), Optional.empty());
                for (var changed : List.of(limits, release)) {
                    assertEquals("product.original-intent-mismatch", assertThrows(IllegalArgumentException.class,
                            () -> service.retryOriginalCreate(scope, changed, key)).getMessage());
                }
                var otherActor = new CommandIntentInput.IntentActor("local-resource-test", "other-actor", CommandIntentInput.ActorKind.SERVICE);
                try (var other = new ProductSessionService(ProductSessionAssembly.ephemeralDevelopment(
                        access, otherActor, f.store(), r -> {}))) {
                    assertThrows(IllegalArgumentException.class,
                            () -> other.retryOriginalCreate(scope, CreateSessionRequest.defaults(), key));
                }
                assertThrows(IllegalArgumentException.class, () -> service.retryOriginalFork(scope, fork, key));
                assertArrayEquals(retained.canonical(), catalog.find(retained.lookup(), Optional.empty()).orElseThrow().canonical());
                assertEquals(1, intentFiles(f.data()));
                assertEquals(0, access.creationReads.get());
                assertEquals(0, access.creates.get());
                assertEquals(0, access.forks.get());
                assertEquals(0, access.handles.get());
            }
        }
    }

    @Test void exactForkSelectionAndSubmitMetadataCannotDriftUnderRetainedKeys() throws Exception {
        try (var f = fixture("options")) {
            var access = new RetryAccess(f.access());
            var catalog = new ProductSessionCatalog(assembly(access, f.store()));
            var scope = scope(f); var ref = f.created().result().sessionRef();
            var key = CommandKey.of("retained-fork");
            var fork = new ForkSessionRequest(ref, new ForkSessionRequest.Prefix(1), CreateSessionRequest.defaults());
            var retainedFork = catalog.prepare(CommandLookupRef.of(scope.value(), key), Optional.empty(),
                    CommandReceipt.Kind.FORK_SESSION, new CommandIntentInput.ForkSession(scope.value(), ACTOR, fork, Optional.empty()));
            try (var service = new ProductSessionService(assembly(access, f.store()))) {
                var changedSource = new ForkSessionRequest(SessionRef.of(ref.scope(), "different-source"),
                        fork.selection(), fork.target());
                var changedSelection = new ForkSessionRequest(ref, new ForkSessionRequest.Prefix(2), fork.target());
                for (var changed : List.of(changedSource, changedSelection))
                    assertThrows(IllegalArgumentException.class, () -> service.retryOriginalFork(scope, changed, key));
                var submitKey = CommandKey.of("retained-submit");
                var input = SubmitRequest.text("original");
                var retainedSubmit = catalog.prepare(CommandLookupRef.of(ref.scope(), submitKey), Optional.of(ref),
                        CommandReceipt.Kind.SUBMIT, submitInput(ref, input));
                var emptyMetadata = SubmitRequest.of(input.content(), Optional.of(Map.of()), input.history(),
                        input.expectedConfigRevision(), input.deadline());
                assertThrows(IllegalArgumentException.class, () -> service.retryOriginalSubmit(ref, emptyMetadata, submitKey));
                assertThrows(IllegalStateException.class, () -> service.retryOriginalSubmit(
                        SessionRef.of(ref.scope(), "different-target"), input, submitKey));
                assertArrayEquals(retainedFork.canonical(), catalog.find(retainedFork.lookup(), Optional.empty()).orElseThrow().canonical());
                assertArrayEquals(retainedSubmit.canonical(), catalog.find(retainedSubmit.lookup(), Optional.of(ref)).orElseThrow().canonical());
                assertEquals(0, access.creationReads.get());
                assertEquals(0, access.handles.get());
                assertEquals(0, access.forks.get());
                assertEquals(0, access.submits.get());
                assertEquals(0, f.models().get());
            }
        }
    }

    @Test void lookupFailureNullWrongScopeAndInvalidReceiptNeverSend() throws Exception {
        for (String mode : List.of("async-failure", "sync-failure", "null", "wrong-scope", "bad-fingerprint")) {
            try (var f = fixture(mode)) {
                var access = new RetryAccess(f.access());
                var scope = scope(f); var key = CommandKey.of("retained-create");
                retainCreate(new ProductSessionCatalog(assembly(access, f.store())), scope, key);
                access.creationRead = lookup -> switch (mode) {
                    case "async-failure" -> CompletableFuture.failedFuture(new IllegalStateException("read unavailable"));
                    case "sync-failure" -> throw new IllegalStateException("read unavailable");
                    case "null" -> CompletableFuture.completedFuture(null);
                    case "wrong-scope" -> CompletableFuture.completedFuture(CommandLookup.absent("other-scope",
                            ReadCut.of("other-scope", 0, "other-view", f.created().receipt().acceptedAt()), ReceiptCoverage.of(0)));
                    default -> {
                        var original = f.created().receipt();
                        var invalid = CommandReceipt.of(original.commandRef(), original.kind(),
                                IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, "sha256:" + "0".repeat(64)),
                                original.admittedRevision(), original.acceptedAt(), original.effectiveProfile(), original.result());
                        yield CompletableFuture.completedFuture(found(invalid));
                    }
                };
                try (var service = new ProductSessionService(assembly(access, f.store()))) {
                    var result = service.retryOriginalCreate(scope, CreateSessionRequest.defaults(), key).toCompletableFuture().join();
                    var unknown = assertInstanceOf(CommandReply.AcceptanceUnconfirmed.class, result.command());
                    assertEquals(mode.endsWith("failure") ? CommandReply.AcceptanceUnconfirmed.Reason.TRANSPORT
                            : CommandReply.AcceptanceUnconfirmed.Reason.INVALID_REPLY, unknown.reason());
                    assertEquals(CommandLookupRef.of(scope.value(), key), unknown.lookupRef());
                    assertEquals(0, access.creates.get());
                    assertEquals(1, access.creationReads.get());
                    assertEquals(1, f.sessions().size());
                    assertEquals(0, f.models().get());
                }
            }
        }
    }

    @Test void closeDuringOriginalLookupBlocksNewSendButPreservesAlreadyFoundReceipt() throws Exception {
        for (boolean alreadyAccepted : new boolean[] { false, true }) {
            try (var f = fixture("close-" + alreadyAccepted)) {
                var access = new RetryAccess(f.access());
                var scope = scope(f); var key = CommandKey.of("retained-create");
                try (var service = new ProductSessionService(assembly(access, f.store()))) {
                    CommandReceipt expected = null;
                    if (alreadyAccepted) expected = created(service.create(scope, CreateSessionRequest.defaults(), key)
                            .toCompletableFuture().join()).receipt();
                    else retainCreate(new ProductSessionCatalog(assembly(access, f.store())), scope, key);
                    var originalLookup = f.access().creationCommand(CommandLookupRef.of(scope.value(), key)).toCompletableFuture().join();
                    int sendsBefore = access.creates.get();
                    var delayed = new CompletableFuture<CommandLookup>();
                    access.creationRead = lookup -> delayed;
                    var pending = service.retryOriginalCreate(scope, CreateSessionRequest.defaults(), key).toCompletableFuture();
                    service.close();
                    assertTrue(delayed.complete(originalLookup));
                    if (alreadyAccepted) assertEquals(expected, created(pending.join()).receipt());
                    else assertEquals("product.session-service-closed",
                            assertThrows(CompletionException.class, pending::join).getCause().getMessage());
                    assertEquals(sendsBefore, access.creates.get());
                    assertEquals(0, access.closed.get());
                    assertEquals(0, f.models().get());
                }
            }
        }
    }

    @Test void absentOriginalSubmitStillRequiresMissingAndPreparingWorkspaceToBecomeReady() throws Exception {
        try (var f = fixture("submit-gate")) {
            var access = new RetryAccess(f.access()); var checks = new AtomicInteger();
            var assembly = ProductSessionAssembly.ephemeralDevelopment(access, ACTOR, f.store(),
                    ref -> { checks.incrementAndGet(); throw new IllegalStateException("resource-revoked"); });
            try (var service = new ProductSessionService(assembly)) {
                var created = created(service.create(scope(f), CreateSessionRequest.defaults(), CommandKey.of("navigation"))
                        .toCompletableFuture().join());
                var ref = created.result().sessionRef(); var key = CommandKey.of("original-submit");
                var request = SubmitRequest.text("original"); var catalog = new ProductSessionCatalog(assembly);
                var retained = catalog.prepare(CommandLookupRef.of(ref.scope(), key), Optional.of(ref),
                        CommandReceipt.Kind.SUBMIT, submitInput(ref, request));
                assertNotReady(() -> service.retryOriginalSubmit(ref, request, key));
                var original = f.plan(); var alias = ProductSessionIdentity.alias(ref); var storage = ProductSessionIdentity.storageKey(ref);
                Path target = original.targetRepositoryRoot().getParent().resolve(storage);
                var plan = new WorkspaceResourcePlan(original.storeId(), original.layoutVersion(), alias, storage, UUID.randomUUID(),
                        original.sourceRepositoryRoot(), original.sourceGitCommonDirectory(), original.sourceWorkspaceRelative(),
                        original.sourceBaseBranch(), original.sourceBaseCommit(), original.sourceDirty(), original.sourceCapabilityDigest(),
                        original.checkoutPolicySnapshot(), target, target.resolve(".git"), target.resolve(original.sourceWorkspaceRelative()),
                        original.taskRef(), original.materializationBudget(), original.createdAt());
                f.admission((s,p) -> {}, p -> {}).prepare(created.lookupRef(), ref, plan, "");
                assertNotReady(() -> service.retryOriginalSubmit(ref, request, key));
                assertEquals(2, access.commandReads.get());
                assertEquals(0, access.submits.get());
                assertEquals(0, checks.get(), "not READY, so the later current resource permission gate was not reached");
                assertEquals(0, f.models().get());
                assertArrayEquals(retained.canonical(), catalog.find(retained.lookup(), Optional.of(ref)).orElseThrow().canonical());
            }
        }
    }

    /** Structural public observation consumer only: this test does not admit or execute the fixture Turn. */
    @Test void foundSubmitObservationDoesNotReapplyNewWriteGatesOrResend() throws Exception {
        try (var f = fixture("submit-found")) {
            var access = new RetryAccess(f.access()); var checks = new AtomicInteger();
            var assembly = ProductSessionAssembly.ephemeralDevelopment(access, ACTOR, f.store(),
                    ref -> { checks.incrementAndGet(); throw new IllegalStateException("resource-revoked"); });
            try (var service = new ProductSessionService(assembly)) {
                var created = created(service.create(scope(f), CreateSessionRequest.defaults(), CommandKey.of("navigation"))
                        .toCompletableFuture().join());
                var ref = created.result().sessionRef(); var key = CommandKey.of("retained-submit");
                var request = SubmitRequest.text("original"); var catalog = new ProductSessionCatalog(assembly);
                var intent = catalog.prepare(CommandLookupRef.of(ref.scope(), key), Optional.of(ref),
                        CommandReceipt.Kind.SUBMIT, submitInput(ref, request));
                var template = created.receipt();
                var receipt = CommandReceipt.of(CommandRef.of(ref.scope(), "fixture-submit"), CommandReceipt.Kind.SUBMIT,
                        IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, intent.fingerprint()),
                        template.admittedRevision(), template.acceptedAt(), template.effectiveProfile(),
                        CommandReceipt.TurnAccepted.of(TurnRef.of(ref, "fixture-turn")));
                access.sessionLookup = found(receipt);
                var ordinary = service.submit(ref, request, key).toCompletableFuture().join();
                var retried = service.retryOriginalSubmit(ref, request, key).toCompletableFuture().join();
                assertEquals(receipt, assertInstanceOf(CommandReply.Accepted.class, ordinary.command()).receipt());
                assertEquals(receipt, assertInstanceOf(CommandReply.Accepted.class, retried.command()).receipt());
                assertTrue(retried.projectionFailure().isEmpty());
                var wrongTarget = CommandReceipt.of(receipt.commandRef(), receipt.kind(), receipt.intentFingerprint(),
                        receipt.admittedRevision(), receipt.acceptedAt(), receipt.effectiveProfile(),
                        CommandReceipt.TurnAccepted.of(TurnRef.of(SessionRef.of(ref.scope(), "wrong-session"), "fixture-turn")));
                access.sessionLookup = found(wrongTarget);
                assertEquals(CommandReply.AcceptanceUnconfirmed.Reason.INVALID_REPLY,
                        assertInstanceOf(CommandReply.AcceptanceUnconfirmed.class,
                                service.retryOriginalSubmit(ref, request, key).toCompletableFuture().join().command()).reason());
                assertEquals(0, access.submits.get());
                assertEquals(0, checks.get());
                assertEquals(0, f.models().get());
            }
        }
    }

    private WorkspaceResourceAdmissionTest.Fixture fixture(String name) throws Exception {
        var setup = new WorkspaceResourceAdmissionTest();
        setup.temporary = Files.createDirectory(temporary.resolve(name));
        return setup.fixture();
    }
    private static ProductSessionAssembly assembly(SessionAccess access, ProductResourceStore store) {
        return ProductSessionAssembly.ephemeralDevelopment(access, ACTOR, store, ref -> {});
    }
    private static ParentScopeRef scope(WorkspaceResourceAdmissionTest.Fixture f) {
        return ParentScopeRef.of(f.created().lookupRef().scope());
    }
    private static ProductSessionCatalog.Intent retainCreate(ProductSessionCatalog catalog, ParentScopeRef scope, CommandKey key) {
        return catalog.prepare(CommandLookupRef.of(scope.value(), key), Optional.empty(), CommandReceipt.Kind.CREATE_SESSION,
                new CommandIntentInput.CreateSession(scope.value(), ACTOR,
                        new CommandIntentInput.CreateRequest(Optional.empty(), Optional.empty(), Optional.empty()), Optional.empty()));
    }
    private static CommandIntentInput.Submit submitInput(SessionRef ref, SubmitRequest request) {
        return new CommandIntentInput.Submit(ref, ACTOR,
                new CommandIntentInput.SubmitRequest(new CommandIntentInput.UserInput(request.content(), request.metadata()),
                        Optional.empty(), request.expectedConfigRevision(), request.deadline(), request.memory(), request.context()),
                Optional.empty());
    }
    private static CommandLookup found(CommandReceipt receipt) {
        return CommandLookup.found(receipt.commandRef().scope(),
                ReadCut.of(receipt.commandRef().scope(), receipt.admittedRevision(), "fixture-view", receipt.acceptedAt()),
                ReceiptCoverage.of(receipt.admittedRevision()), CommandView.of(receipt, Optional.empty()));
    }
    @SuppressWarnings("unchecked")
    private static CommandReply.Accepted<CommandReceipt.SessionCreated> created(ProductSessionService.Exchange<CommandReceipt.SessionCreated> exchange) {
        assertTrue(exchange.projectionFailure().isEmpty());
        return assertInstanceOf(CommandReply.Accepted.class, exchange.command());
    }
    private static long intentFiles(Path data) throws Exception {
        try (var paths = Files.list(data.resolve("catalog-v10/client-outbox"))) {
            return paths.filter(path -> path.getFileName().toString().endsWith(".intent.json")).count();
        }
    }
    private static void assertNotReady(java.util.function.Supplier<CompletionStage<ProductSessionService.Exchange<CommandReceipt.TurnAccepted>>> retry) {
        var failure = assertThrows(CompletionException.class, () -> retry.get().toCompletableFuture().join()).getCause();
        assertInstanceOf(IllegalStateException.class, failure);
        assertEquals("session.workspace-not-ready", failure.getMessage());
    }

    private static final class RetryAccess implements SessionAccess, AutoCloseable {
        final SessionAccess original;
        final AtomicInteger creates = new AtomicInteger(), forks = new AtomicInteger(), creationReads = new AtomicInteger();
        final AtomicInteger handles = new AtomicInteger(), commandReads = new AtomicInteger(), submits = new AtomicInteger(), closed = new AtomicInteger();
        Function<CommandLookupRef, CompletionStage<CommandLookup>> creationRead;
        CommandLookup sessionLookup;
        RetryAccess(SessionAccess original) { this.original = original; }
        public CompletionStage<ParentScopeView> creationScope() { return original.creationScope(); }
        public CompletionStage<CommandReply<CommandReceipt.SessionCreated>> createSession(ParentScopeRef scope, CreateSessionRequest request, CommandKey key) {
            creates.incrementAndGet(); return original.createSession(scope, request, key);
        }
        public CompletionStage<CommandReply<CommandReceipt.SessionForked>> forkSession(ParentScopeRef scope, ForkSessionRequest request, CommandKey key) {
            forks.incrementAndGet(); return original.forkSession(scope, request, key);
        }
        public CompletionStage<CommandLookup> creationCommand(CommandLookupRef lookup) {
            creationReads.incrementAndGet();
            return creationRead == null ? original.creationCommand(lookup) : creationRead.apply(lookup);
        }
        public SessionHandle session(SessionRef ref) {
            handles.incrementAndGet();
            var handle = original.session(ref);
            return (SessionHandle) Proxy.newProxyInstance(SessionHandle.class.getClassLoader(),
                    new Class<?>[] { SessionHandle.class }, (proxy, method, args) -> {
                        if (method.getName().equals("submit")) {
                            submits.incrementAndGet();
                            throw new AssertionError("These retry boundary tests must not start a Run");
                        }
                        if (method.getName().equals("command")) {
                            commandReads.incrementAndGet();
                            if (sessionLookup != null) return CompletableFuture.completedFuture(sessionLookup);
                        }
                        try { return method.invoke(handle, args); }
                        catch (InvocationTargetException failure) { throw failure.getCause(); }
                    });
        }
        public void close() { closed.incrementAndGet(); }
    }
}
