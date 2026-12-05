package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.error.ErrorInfo;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.appserver.protocol.AppSessionProtocol;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static org.junit.jupiter.api.Assertions.*;

/** A public-content peer fixture reuses real Local READ authorization without executing a Turn. */
class ProductSessionContentTest {
    @TempDir Path temporary;
    private static final CommandIntentInput.IntentActor ACTOR = new CommandIntentInput.IntentActor(
            "local-resource-test", "actor", CommandIntentInput.ActorKind.SERVICE);
    private static final List<MessageContent> TEXT = List.of(new MessageContent.Text("original answer"));
    private static final CanonicalMaterial MESSAGE = PublicContentCodec.messagePayload(TEXT);

    @Test void authorizedOriginalSessionReadsExactBodyAndDetachesWithoutExecutingWork() throws Exception {
        try (var f = fixture("message")) {
            var params = params(f.ref, "MESSAGE", MESSAGE, 4096);
            f.peer.reply = (ref, options) -> {
                assertEquals(MESSAGE.digest(), ref.digest());
                assertEquals(PublicMaterialRef.Kind.MESSAGE, ref.kind());
                assertEquals(MESSAGE.byteLength(), ref.expectedByteLength().orElseThrow());
                assertEquals(4096, options.maxBytes());
                return CompletableFuture.completedFuture(message(ref));
            };
            var result = f.host.content(params).toCompletableFuture().join();
            assertEquals("compileflow-agent.message-payload/v1", result.declaration().get("schema"));
            assertEquals(List.of(Map.of("type", "text", "text", "original answer")), result.declaration().get("content"));
            assertEquals(1, f.peer.reads.get());
            assertEquals(1, f.peer.closed.get());
            assertEquals(f.ref, f.peer.requestedSession);
            assertEquals(0, f.original.models().get());

            f.original.readAllowed().set(false);
            var denied = f.host.content(params).toCompletableFuture().join();
            assertFalse(denied.declaration().containsKey("content"));
            assertTrue(denied.declaration().toString().contains("FORBIDDEN"));
            assertEquals(2, f.peer.closed.get());
            assertEquals(0, f.original.models().get());
        }
    }

    @Test void toolStructuredPayloadAndArtifactDescriptorRemainPassiveExactMaterials() throws Exception {
        try (var f = fixture("kinds")) {
            String businessJson = "{\"request_id\":\"keep-this\",\"number\":1.2300}";
            var payload = ToolResultPayload.structured("tool answer", businessJson);
            var material = PublicContentCodec.toolResultPayload(payload);
            f.peer.reply = (ref, options) -> CompletableFuture.completedFuture(PublicContent.ToolResult.of(ref, payload));
            var tool = f.host.content(params(f.ref, "TOOL_RESULT", material, 4096)).toCompletableFuture().join();
            assertEquals("compileflow-agent.tool-result-payload/v1", tool.declaration().get("schema"));
            assertEquals(businessJson, tool.declaration().get("structuredJson"));

            var locator = new ResourceDescriptor.Reference(URI.create("https://unreachable.invalid/private-artifact"),
                    "text/plain", Optional.empty(), Optional.of("result.txt"));
            var descriptor = ArtifactDescriptor.of("artifact-one", "text/plain", 7, "sha256:" + "a".repeat(64), locator);
            var artifactMaterial = PublicContentCodec.artifactDescriptor(descriptor);
            f.peer.reply = (ref, options) -> CompletableFuture.completedFuture(PublicContent.Artifact.of(ref, descriptor));
            var artifact = f.host.content(params(f.ref, "ARTIFACT", artifactMaterial, 4096)).toCompletableFuture().join();
            assertEquals("compileflow-agent.output-artifact/v1", artifact.declaration().get("schema"));
            assertEquals("artifact-one", artifact.declaration().get("artifactId"));
            assertTrue(artifact.declaration().toString().contains(locator.uri().toString()));
            assertEquals(2, f.peer.reads.get());
            assertEquals(2, f.peer.closed.get());
            assertEquals(0, f.original.models().get());
        }
    }

    enum InvalidMaterial { RETURNED_DIGEST, RETURNED_KIND, PAYLOAD_DIGEST, DECLARED_BYTES, RECEIVE_LIMIT }

    @ParameterizedTest @EnumSource(InvalidMaterial.class)
    void invalidPeerMaterialFailsClosedAndReleasesHandle(InvalidMaterial invalid) throws Exception {
        try (var f = fixture(invalid.name())) {
            var request = params(f.ref, "MESSAGE", MESSAGE, 4096);
            f.peer.reply = (ref, options) -> CompletableFuture.completedFuture(message(ref));
            switch (invalid) {
                case RETURNED_DIGEST -> f.peer.reply = (ref, options) -> CompletableFuture.completedFuture(
                        message(PublicMaterialRef.of("sha256:" + "b".repeat(64), ref.kind(), MESSAGE.byteLength())));
                case RETURNED_KIND -> f.peer.reply = (ref, options) -> CompletableFuture.completedFuture(
                        PublicContent.ToolResult.of(PublicMaterialRef.of(ref.digest(), PublicMaterialRef.Kind.TOOL_RESULT),
                                ToolResultPayload.text("wrong kind")));
                case PAYLOAD_DIGEST -> f.peer.reply = (ref, options) -> CompletableFuture.completedFuture(
                        PublicContent.Message.of(ref, List.of(new MessageContent.Text("substituted answer"))));
                case DECLARED_BYTES -> request = new AppSessionProtocol.SessionContentParams(f.ref.scope(), f.ref.sessionId(),
                        "MESSAGE", MESSAGE.digest(), Long.toString(MESSAGE.byteLength() + 1), 4096);
                case RECEIVE_LIMIT -> request = params(f.ref, "MESSAGE", MESSAGE, (int) MESSAGE.byteLength() - 1);
            }
            var failure = assertThrows(CompletionException.class, f.host.content(request).toCompletableFuture()::join);
            assertEquals(ReadFailure.Reason.INVALID_REPLY, assertInstanceOf(ReadFailure.class, failure.getCause()).reason());
            assertEquals(1, f.peer.reads.get());
            assertEquals(1, f.peer.closed.get());
            assertEquals(0, f.original.models().get());
        }
    }

    @Test void transportReadFailureDoesNotInventContentOrReinterpretOriginalAdmission() throws Exception {
        try (var f = fixture("transport")) {
            var failure = ReadFailure.of(ReadFailure.Reason.TRANSPORT);
            f.peer.reply = (ref, options) -> CompletableFuture.failedFuture(failure);
            var observed = assertThrows(CompletionException.class,
                    f.host.content(params(f.ref, "MESSAGE", MESSAGE, 4096)).toCompletableFuture()::join);
            assertSame(failure, observed.getCause());
            assertEquals(1, f.peer.closed.get());
            var original = f.original.access().creationCommand(f.original.created().lookupRef()).toCompletableFuture().join();
            assertEquals(CommandLookup.Status.FOUND, original.status());
            assertEquals(0, f.original.models().get());
        }
    }

    @Test void authorityReadErrorIsPreservedAndSynchronousFailureStillDetaches() throws Exception {
        try (var f = fixture("authority")) {
            var error = ErrorInfo.of("FORBIDDEN", ErrorInfo.Phase.OBSERVE, ErrorInfo.AdmissionKnowledge.UNDISCLOSED,
                    List.of(), Optional.empty(), Optional.empty(), Optional.empty());
            f.peer.reply = (ref, options) -> CompletableFuture.failedFuture(ReadFailure.of(ReadFailure.Reason.AUTHORITY_ERROR, error));
            var result = f.host.content(params(f.ref, "MESSAGE", MESSAGE, 4096)).toCompletableFuture().join();
            assertEquals("FORBIDDEN", ((Map<?, ?>) result.declaration().get("error")).get("code"));
            assertFalse(result.declaration().containsKey("content"));
            assertEquals(1, f.peer.closed.get());

            var transport = ReadFailure.of(ReadFailure.Reason.TRANSPORT);
            f.peer.synchronousFailure = transport;
            var failed = assertThrows(CompletionException.class,
                    f.host.content(params(f.ref, "MESSAGE", MESSAGE, 4096)).toCompletableFuture()::join);
            assertSame(transport, failed.getCause());
            assertEquals(2, f.peer.closed.get());
            assertEquals(0, f.original.models().get());
        }
    }

    @Test void cancellingTheReadObserverCannotSuppressHandleReleaseOrCancelWork() throws Exception {
        try (var f = fixture("detached")) {
            var pending = new CompletableFuture<PublicContent>();
            f.peer.reply = (ref, options) -> pending;
            var result = f.host.content(params(f.ref, "MESSAGE", MESSAGE, 4096)).toCompletableFuture();
            assertEquals(0, f.peer.closed.get());
            assertTrue(result.cancel(true));
            pending.complete(message(PublicMaterialRef.of(MESSAGE.digest(), PublicMaterialRef.Kind.MESSAGE, MESSAGE.byteLength())));
            assertEquals(1, f.peer.closed.get());
            assertFalse(pending.isCancelled());
            assertEquals(0, f.original.models().get());
        }
    }

    @Test void unprojectedSessionAndWrongReturnedHandleFailWithoutReadingAnotherBody() throws Exception {
        try (var f = fixture("session-boundary")) {
            var unrelated = SessionRef.of(f.ref.scope(), "unprojected-session");
            assertThrows(CompletionException.class,
                    f.host.content(params(unrelated, "MESSAGE", MESSAGE, 4096)).toCompletableFuture()::join);
            assertEquals(0, f.peer.handles.get());
            f.peer.wrongRef = unrelated;
            assertThrows(CompletionException.class,
                    f.host.content(params(f.ref, "MESSAGE", MESSAGE, 4096)).toCompletableFuture()::join);
            assertEquals(0, f.peer.reads.get());
            assertEquals(1, f.peer.closed.get());
            assertEquals(0, f.original.models().get());
        }
    }

    private Fixture fixture(String name) throws Exception {
        var setup = new WorkspaceResourceAdmissionTest();
        setup.temporary = Files.createDirectory(temporary.resolve(name));
        var original = setup.fixture();
        var peer = new ContentPeer(original.access());
        var assembly = ProductSessionAssembly.ephemeralDevelopment(peer.access, ACTOR, original.store(), ref -> {
            throw new AssertionError("A content read cannot request new-work resource authorization");
        });
        var catalog = new ProductSessionCatalog(assembly);
        var accepted = original.created();
        var intent = catalog.prepare(accepted.lookupRef(), Optional.empty(), CommandReceipt.Kind.CREATE_SESSION,
                new CommandIntentInput.CreateSession(accepted.lookupRef().scope(), ACTOR,
                        new CommandIntentInput.CreateRequest(Optional.empty(), Optional.empty(), Optional.empty()), Optional.empty()));
        catalog.accepted(intent, accepted.receipt());
        return new Fixture(original, peer, new ProductSessionCodeHost(assembly), accepted.result().sessionRef());
    }

    private static PublicContent.Message message(PublicMaterialRef ref) { return PublicContent.Message.of(ref, TEXT); }
    private static AppSessionProtocol.SessionContentParams params(SessionRef ref, String kind, CanonicalMaterial material, int maximum) {
        return new AppSessionProtocol.SessionContentParams(ref.scope(), ref.sessionId(), kind,
                material.digest(), Long.toString(material.byteLength()), maximum);
    }

    private record Fixture(WorkspaceResourceAdmissionTest.Fixture original, ContentPeer peer,
            ProductSessionCodeHost host, SessionRef ref) implements AutoCloseable {
        @Override public void close() { host.close(); original.close(); }
    }

    private static final class ContentPeer {
        final AtomicInteger handles = new AtomicInteger(), reads = new AtomicInteger(), closed = new AtomicInteger();
        final SessionAccess access;
        SessionRef requestedSession, wrongRef;
        RuntimeException synchronousFailure;
        BiFunction<PublicMaterialRef, ContentReadOptions, CompletionStage<PublicContent>> reply =
                (ref, options) -> CompletableFuture.completedFuture(message(ref));

        ContentPeer(SessionAccess original) {
            access = (SessionAccess) Proxy.newProxyInstance(SessionAccess.class.getClassLoader(),
                    new Class<?>[] { SessionAccess.class }, (proxy, method, args) -> {
                        if (method.getName().equals("session")) {
                            requestedSession = (SessionRef) args[0];
                            handles.incrementAndGet();
                            return handle(original.session(requestedSession));
                        }
                        try { return method.invoke(original, args); }
                        catch (InvocationTargetException failure) { throw failure.getCause(); }
                    });
        }

        private SessionHandle handle(SessionHandle original) {
            return (SessionHandle) Proxy.newProxyInstance(SessionHandle.class.getClassLoader(),
                    new Class<?>[] { SessionHandle.class }, (proxy, method, args) -> {
                        if (method.getName().equals("ref") && wrongRef != null) return wrongRef;
                        if (method.getName().equals("close")) closed.incrementAndGet();
                        if (method.getName().equals("content")) {
                            reads.incrementAndGet();
                            if (synchronousFailure != null) throw synchronousFailure;
                            // Real Local authority owns the current Session READ decision.
                            return original.snapshot().thenCompose(ignored -> reply.apply((PublicMaterialRef) args[0],
                                    (ContentReadOptions) args[1]));
                        }
                        if (Set.of("submit", "cancelTurn", "respond").contains(method.getName()))
                            throw new AssertionError("Content must never dispatch or cancel business work");
                        try { return method.invoke(original, args); }
                        catch (InvocationTargetException failure) { throw failure.getCause(); }
                    });
        }
    }
}
