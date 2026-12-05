package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.harness.session.LocalSessionAccess;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises the actual retained outbox and Local authority; no new authority is created on reopen. */
class ProductSessionRetryTest {
    @TempDir Path temporary;
    private static final CommandIntentInput.IntentActor ACTOR = new CommandIntentInput.IntentActor(
            "local-resource-test", "actor", CommandIntentInput.ActorKind.SERVICE);

    @Test void retainedIntentBeforeFirstSendCanBeExplicitlyResentAfterProductReopen() throws Exception {
        try (var f = fixture()) {
            var access = new CountAccess(f.access());
            var scope = ParentScopeRef.of(f.created().lookupRef().scope());
            var key = CommandKey.of("retained-before-first-send");
            var lookup = CommandLookupRef.of(scope.value(), key);
            var request = CreateSessionRequest.defaults();
            var first = assembly(access, f.store());
            // This is the real durable client write, stopped before calling createSession at all.
            var intent = new ProductSessionCatalog(first).prepare(lookup, Optional.empty(),
                    CommandReceipt.Kind.CREATE_SESSION, createInput(scope, request));
            byte[] original = intent.canonical();
            int baseline = f.sessions().size();
            assertEquals(0, access.creates.get());
            var reopened = ProductResourceStore.openExisting(f.data(), f.plan().sourceRepositoryRoot()
                            .resolve(f.plan().sourceWorkspaceRelative()),
                    io.github.ohyusu.longo.producthost.configuration.ProductModelProfile
                            .parse("deepseek", "fixture", "max", 131072, "FIXED"));
            try (var service = new ProductSessionService(assembly(access, reopened))) {
                assertInstanceOf(CommandReply.AcceptanceUnconfirmed.class,
                        service.create(scope, request, key).toCompletableFuture().join().command());
                assertEquals(0, access.creates.get(), "ordinary lookup must not send the retained command");
                var accepted = assertInstanceOf(CommandReply.Accepted.class,
                        service.retryOriginalCreate(scope, request, key).toCompletableFuture().join().command());
                var again = assertInstanceOf(CommandReply.Accepted.class,
                        service.retryOriginalCreate(scope, request, key).toCompletableFuture().join().command());
                assertEquals(accepted.receipt(), again.receipt());
                assertEquals(lookup, accepted.lookupRef());
                assertEquals(1, access.creates.get());
                assertEquals(baseline + 1, f.sessions().size());
                assertEquals(0, f.models().get());
                assertArrayEquals(original, new ProductSessionCatalog(assembly(access, reopened))
                        .find(lookup, Optional.empty()).orElseThrow().canonical());
            }
        }
    }

    @Test void explicitRetryRejectsChangedRetainedIntentBeforeAuthorityLookup() throws Exception {
        try (var f = fixture()) {
            var access = new CountAccess(f.access());
            var scope = ParentScopeRef.of(f.created().lookupRef().scope());
            var key = CommandKey.of("exact-original-only");
            var request = CreateSessionRequest.defaults();
            var assembly = assembly(access, f.store());
            try (var service = new ProductSessionService(assembly)) {
                var changed = CreateSessionRequest.of(Optional.of("sha256:" + "a".repeat(64)),
                        Optional.empty(), Optional.empty());
                new ProductSessionCatalog(assembly).prepare(CommandLookupRef.of(scope.value(), key), Optional.empty(),
                        CommandReceipt.Kind.CREATE_SESSION, createInput(scope, request));
                assertEquals("product.original-intent-mismatch", assertThrows(IllegalArgumentException.class,
                        () -> service.retryOriginalCreate(scope, changed, key)).getMessage());
                assertEquals(0, access.lookups.get());
                assertEquals(0, access.creates.get());
                assertEquals(0, f.models().get());
            }
        }
    }

    @Test void currentCreateRevocationBlocksResendButDoesNotEraseAnAcceptedReceipt() throws Exception {
        try (var f = fixture()) {
            var allowed = new AtomicBoolean(true);
            var access = new CountAccess(f.owner().access(ACTOR, "owner-binding",
                    permission -> permission != LocalSessionAccess.Permission.CREATE_SESSION || allowed.get()));
            var scope = ParentScopeRef.of(f.created().lookupRef().scope());
            var request = CreateSessionRequest.defaults();
            var known = CommandKey.of("already-accepted");
            var pending = CommandKey.of("not-yet-sent");
            var assembly = assembly(access, f.store());
            try (var service = new ProductSessionService(assembly)) {
                var original = assertInstanceOf(CommandReply.Accepted.class,
                        service.create(scope, request, known).toCompletableFuture().join().command());
                new ProductSessionCatalog(assembly).prepare(CommandLookupRef.of(scope.value(), pending), Optional.empty(),
                        CommandReceipt.Kind.CREATE_SESSION, createInput(scope, request));
                int baseline = f.sessions().size();
                allowed.set(false);
                var found = assertInstanceOf(CommandReply.Accepted.class,
                        service.retryOriginalCreate(scope, request, known).toCompletableFuture().join().command());
                assertEquals(original.receipt(), found.receipt());
                assertEquals(1, access.creates.get(), "reading the accepted receipt needs no new CREATE");
                var denied = service.retryOriginalCreate(scope, request, pending).toCompletableFuture().join();
                assertFalse(denied.command() instanceof CommandReply.Accepted);
                assertEquals(baseline, f.sessions().size());
                assertEquals(CommandLookup.Status.ABSENT_AT_READ, f.access()
                        .creationCommand(CommandLookupRef.of(scope.value(), pending)).toCompletableFuture().join().status());
                assertEquals(0, f.models().get());
            }
        }
    }

    @Test void retainedSubmitCannotBypassCurrentWorkspaceReadiness() throws Exception {
        try (var f = fixture()) {
            var access = new CountAccess(f.access());
            var assembly = assembly(access, f.store());
            try (var service = new ProductSessionService(assembly)) {
                var created = service.create(ParentScopeRef.of(f.created().lookupRef().scope()),
                        CreateSessionRequest.defaults(), CommandKey.of("submit-parent")).toCompletableFuture().join();
                var receipt = assertInstanceOf(CommandReply.Accepted.class, created.command()).receipt();
                var ref = ((CommandReceipt.SessionCreated) receipt.result()).sessionRef();
                var request = SubmitRequest.text("original pending input");
                var key = CommandKey.of("pending-submit");
                var input = new CommandIntentInput.Submit(ref, ACTOR,
                        new CommandIntentInput.SubmitRequest(new CommandIntentInput.UserInput(request.content(), Optional.empty()),
                                Optional.empty(), OptionalLong.empty(), Optional.empty(), Optional.empty(), Optional.empty()), Optional.empty());
                new ProductSessionCatalog(assembly).prepare(CommandLookupRef.of(ref.scope(), key), Optional.of(ref),
                        CommandReceipt.Kind.SUBMIT, input);
                var denied = assertThrows(CompletionException.class,
                        () -> service.retryOriginalSubmit(ref, request, key).toCompletableFuture().join());
                assertEquals("session.workspace-not-ready", denied.getCause().getMessage());
                try (var handle = f.access().session(ref)) {
                    assertEquals(CommandLookup.Status.ABSENT_AT_READ, handle.command(key).toCompletableFuture().join().status());
                }
                assertEquals(0, f.models().get());
            }
        }
    }

    private WorkspaceResourceAdmissionTest.Fixture fixture() throws Exception {
        var fixture = new WorkspaceResourceAdmissionTest(); fixture.temporary = temporary; return fixture.fixture();
    }
    private static ProductSessionAssembly assembly(SessionAccess access, ProductResourceStore store) {
        return ProductSessionAssembly.ephemeralDevelopment(access, ACTOR, store, ref -> {});
    }
    private static CommandIntentInput.CreateSession createInput(ParentScopeRef scope, CreateSessionRequest request) {
        return new CommandIntentInput.CreateSession(scope.value(), ACTOR,
                new CommandIntentInput.CreateRequest(request.releaseRef(), Optional.empty(), Optional.empty()), Optional.empty());
    }
    private static final class CountAccess implements SessionAccess {
        private final SessionAccess original;
        private final AtomicInteger creates = new AtomicInteger(), lookups = new AtomicInteger();
        private CountAccess(SessionAccess original) { this.original = original; }
        public CompletionStage<ParentScopeView> creationScope() { return original.creationScope(); }
        public CompletionStage<CommandReply<CommandReceipt.SessionCreated>> createSession(ParentScopeRef scope,
                CreateSessionRequest request, CommandKey key) {
            creates.incrementAndGet(); return original.createSession(scope, request, key);
        }
        public CompletionStage<CommandLookup> creationCommand(CommandLookupRef lookup) {
            lookups.incrementAndGet(); return original.creationCommand(lookup);
        }
        public SessionHandle session(SessionRef ref) { return original.session(ref); }
    }
}
