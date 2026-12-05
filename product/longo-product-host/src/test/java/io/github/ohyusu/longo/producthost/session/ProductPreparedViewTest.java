package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.appserver.protocol.AppSessionProtocol;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import java.lang.reflect.*;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Original public-view adapter checks; typed Workspace fixture does not claim Managed execution. */
class ProductPreparedViewTest {
    @TempDir Path temporary;
    private static final Instant DEADLINE = Instant.parse("2026-11-30T00:00:00Z");
    private static String digest(char c) { return "sha256:" + String.valueOf(c).repeat(64); }
    @Test void currentOriginalViewRetainsPublicBeforeAfterAndRejectsChangedRevisionBeforeContentRead() throws Exception {
        try (var f = fixture()) {
            var result = f.host.preparedView(f.params()).toCompletableFuture().join();
            assertEquals("WORKSPACE_MUTATION", result.declaration().get("kind"));
            assertEquals(digest('a'), result.declaration().get("preparedCallRef"));
            assertEquals(1, f.access.materialReads.get());
            var changed = new AppSessionProtocol.InteractionPreparedViewParams(f.ref.scope(), f.ref.sessionId(), "turn", "interaction",
                    "2", digest('a'), f.access.material.digest());
            assertThrows(CompletionException.class, () -> f.host.preparedView(changed).toCompletableFuture().join());
            assertEquals(1, f.access.materialReads.get());
            f.resources.readAllowed().set(false);
            var denied = f.host.preparedView(f.params()).toCompletableFuture().join();
            assertEquals("FORBIDDEN", ((Map<?, ?>)denied.declaration().get("error")).get("code"));
            assertEquals(1, f.access.materialReads.get());
        }
    }
    @Test void differentAncestorPrivatePreparedDigestAndChangedFileContentCannotReplaceOriginalView() throws Exception {
        try (var f = fixture()) {
            var original = f.access.returned;
            for (var changed : List.of(
                    view(InteractionRef.of(TurnRef.of(SessionRef.of("other-scope", f.ref.sessionId()), "turn"), "interaction"), digest('a'), digest('c')),
                    view(original.interactionRef(), digest('b'), digest('c')),
                    view(original.interactionRef(), digest('a'), digest('d')))) {
                f.access.returned = changed;
                var failure = assertThrows(CompletionException.class, () -> f.host.preparedView(f.params()).toCompletableFuture().join());
                assertInstanceOf(ReadFailure.class, failure.getCause());
            }
            assertEquals(3, f.access.materialReads.get());
            assertEquals(f.access.handles.get(), f.access.closed.get(), "all borrowed read handles must detach");
        }
    }
    private Fixture fixture() throws Exception {
        var helper = new WorkspaceResourceAdmissionTest(); helper.temporary = temporary;
        var resources = helper.fixture();
        var actor = new CommandIntentInput.IntentActor("local-resource-test", "actor", CommandIntentInput.ActorKind.SERVICE);
        var access = new ViewAccess(resources.access());
        var assembly = ProductSessionAssembly.ephemeralDevelopment(access, actor, resources.store(), ref -> {});
        var host = new ProductSessionCodeHost(assembly);
        String scope = resources.access().creationScope().toCompletableFuture().join().scope();
        host.create(new AppSessionProtocol.SessionCreateParams(scope, "view-create", "cfa.command-intent/1", Map.of(), false)).toCompletableFuture().join();
        var receipt = resources.access().creationCommand(CommandLookupRef.of(scope, CommandKey.of("view-create"))).toCompletableFuture().join()
                .commandView().orElseThrow().receipt();
        var ref = ((CommandReceipt.SessionCreated)receipt.result()).sessionRef();
        access.returned = view(InteractionRef.of(TurnRef.of(ref, "turn"), "interaction"), digest('a'), digest('c'));
        access.material = PublicContentCodec.preparedCallView(access.returned);
        return new Fixture(resources, host, access, ref);
    }
    private static PreparedWorkspaceView view(InteractionRef ref, String prepared, String content) {
        var absent = new PreparedWorkspaceView.FileState(PreparedWorkspaceView.FileKind.ABSENT, Optional.empty(), Set.of());
        var regular = new PreparedWorkspaceView.FileState(PreparedWorkspaceView.FileKind.REGULAR,
                Optional.of(new PreparedWorkspaceView.ContentReference(content, 12)), Set.of(PosixFilePermission.OWNER_READ));
        return new PreparedWorkspaceView(ref, 1, prepared,
                new PreparedWorkspaceView.Implementation(digest('1'), "workspace-patch", digest('2'), "Patch", "workspace-1"),
                new PreparedWorkspaceView.Target(ref.turnRef().sessionRef(), "123e4567-e89b-42d3-a456-426614174000",
                        "123e4567-e89b-42d3-a456-426614174001", digest('3'), digest('4')), digest('5'),
                new PreparedWorkspaceView.Mutation(List.of(new PreparedWorkspaceView.FileChange("src/App.java", absent, regular)), List.of("src")),
                DEADLINE, DEADLINE);
    }
    private record Fixture(WorkspaceResourceAdmissionTest.Fixture resources, ProductSessionCodeHost host, ViewAccess access, SessionRef ref)
            implements AutoCloseable {
        AppSessionProtocol.InteractionPreparedViewParams params() { return new AppSessionProtocol.InteractionPreparedViewParams(ref.scope(), ref.sessionId(),
                "turn", "interaction", "1", digest('a'), access.material.digest()); }
        public void close() { host.close(); resources.close(); }
    }
    private static final class ViewAccess implements SessionAccess {
        final SessionAccess original;
        final AtomicInteger materialReads = new AtomicInteger(), handles = new AtomicInteger(), closed = new AtomicInteger();
        PreparedWorkspaceView returned;
        CanonicalMaterial material;
        ViewAccess(SessionAccess original) { this.original = original; }
        public CompletionStage<ParentScopeView> creationScope() { return original.creationScope(); }
        public CompletionStage<CommandLookup> creationCommand(CommandLookupRef ref) { return original.creationCommand(ref); }
        public CompletionStage<CommandReply<CommandReceipt.SessionCreated>> createSession(ParentScopeRef scope, CreateSessionRequest request, CommandKey key) {
            return original.createSession(scope, request, key);
        }
        public SessionHandle session(SessionRef ref) {
            SessionHandle handle = original.session(ref); handles.incrementAndGet();
            return (SessionHandle)Proxy.newProxyInstance(SessionHandle.class.getClassLoader(), new Class<?>[]{SessionHandle.class}, (proxy, method, args) -> {
                if (method.getName().equals("interaction")) return handle.snapshot().thenApply(snapshot -> InteractionResponse.of(
                        ReadCut.of(ref.scope(), 10, "view", DEADLINE), InteractionView.of((InteractionRef)args[0], 1,
                        digest('a'), material.digest(), DEADLINE, InteractionView.State.PENDING, Optional.empty())));
                if (method.getName().equals("content")) return handle.snapshot().thenApply(snapshot -> {
                    materialReads.incrementAndGet();
                    return PublicContent.PreparedCall.of(PublicMaterialRef.of(material.digest(), PublicMaterialRef.Kind.PREPARED_CALL_VIEW), returned);
                });
                if (method.getName().equals("close")) closed.incrementAndGet();
                try { return method.invoke(handle, args); } catch (InvocationTargetException wrapped) { throw wrapped.getCause(); }
            });
        }
    }
}
