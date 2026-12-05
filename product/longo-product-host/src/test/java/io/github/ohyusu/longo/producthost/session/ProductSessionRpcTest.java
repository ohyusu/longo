package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.appserver.protocol.AppSessionProtocol;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.runtime.AppServerRuntime;
import io.github.ohyusu.longo.appserver.task.CodeProductHost;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.session.AgentSession;
import io.github.ohyusu.longo.harness.session.LocalSessionAccess;
import io.github.ohyusu.longo.producthost.LongoCodeProductHost;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

/** Real Local authority consumed through public JSONL RPC; no Managed execution/recovery claim. */
@Timeout(20)
class ProductSessionRpcTest {
    @TempDir Path temporary;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final CommandIntentInput.IntentActor ACTOR = new CommandIntentInput.IntentActor(
            "rpc-test", "trusted-actor", CommandIntentInput.ActorKind.SERVICE);

    @Test void repeatedRpcIdentityRechecksAuthorityAndEofDetachesOnlyTheFacade() throws Exception {
        try (var f = new Fixture(temporary)) {
            String scope;
            try (var rpc = new Rpc(f.host)) {
                assertFalse(rpc.initialized.path("capabilities").path("approvalRequests").booleanValue());
                var info = rpc.result("read_discover", "session/authority", Map.of());
                assertTrue(info.path("available").booleanValue());
                assertEquals("EPHEMERAL_DEVELOPMENT", info.path("mode").stringValue());
                scope = rpc.result("scope", "session/creationScope", Map.of()).path("declaration").path("scope").stringValue();
                var params = new AppSessionProtocol.SessionCreateParams(scope, "create", "cfa.command-intent/1", Map.of(), false);
                var original = rpc.result("same", "session/create", params);
                assertEquals("ACCEPTED", original.path("disposition").stringValue());
                assertEquals(original, rpc.result("same", "session/create", params));
                assertEquals(1, f.sessions.size());
                var lookup = new AppSessionProtocol.SessionCreationLookupParams(scope, "create");
                assertEquals("FOUND", rpc.result("read_lookup", "session/creationCommand", lookup)
                        .path("declaration").path("status").stringValue());
                f.readAllowed.set(false);
                assertEquals("FORBIDDEN", rpc.result("read_lookup", "session/creationCommand", lookup)
                        .path("declaration").path("error").path("code").stringValue());
                assertEquals("ACCEPTANCE_UNCONFIRMED", rpc.result("same", "session/create", params).path("disposition").stringValue());
                f.readAllowed.set(true);
                assertEquals(original, rpc.result("same", "session/create", params));
                assertTrue(rpc.call("legacy", "run/start", Map.of()).has("error"));
                assertTrue(rpc.call("legacy-open", "session/open", Map.of()).has("error"));
                assertTrue(rpc.call("legacy-approval", "approval/respond", Map.of()).has("error"));
                assertThrows(IllegalStateException.class, () -> f.host.open(null));
                assertEquals(0, f.models.get());
            }
            assertEquals(CommandLookup.Status.FOUND, f.access.creationCommand(CommandLookupRef.of(scope, CommandKey.of("create")))
                    .toCompletableFuture().join().status());
            assertInstanceOf(IllegalStateException.class, assertThrows(CompletionException.class,
                    () -> f.host.sessionAuthority().orElseThrow().creationScope().toCompletableFuture().join()).getCause());
        }
    }

    @Test void retainedOriginalRequiresExplicitRetryAndCannotBeRewritten() throws Exception {
        try (var f = new Fixture(temporary); var rpc = new Rpc(f.host)) {
            String scope = f.access.creationScope().toCompletableFuture().join().scope();
            var key = CommandKey.of("original-only");
            var input = new CommandIntentInput.CreateSession(scope, ACTOR,
                    new CommandIntentInput.CreateRequest(Optional.empty(), Optional.empty(), Optional.empty()), Optional.empty());
            var original = new ProductSessionCatalog(f.assembly).prepare(CommandLookupRef.of(scope, key), Optional.empty(),
                    CommandReceipt.Kind.CREATE_SESSION, input);
            assertEquals("ACCEPTANCE_UNCONFIRMED", rpc.result("retry", "session/create",
                    new AppSessionProtocol.SessionCreateParams(scope, key.value(), "cfa.command-intent/1", Map.of(), false))
                    .path("disposition").stringValue());
            assertEquals(0, f.sessions.size());
            var changed = Map.<String, Object>of("requestedLimits", Map.of("maxAcceptedTurns", "50", "maxQueuedTurns", "4", "maxInputBytesPerCommand", "2048"));
            assertTrue(rpc.call("retry", "session/create", new AppSessionProtocol.SessionCreateParams(scope, key.value(),
                    "cfa.command-intent/1", changed, true)).has("error"));
            assertEquals(0, f.sessions.size());
            var accepted = rpc.result("retry", "session/create", new AppSessionProtocol.SessionCreateParams(scope, key.value(),
                    "cfa.command-intent/1", Map.of(), true));
            assertEquals("ACCEPTED", accepted.path("disposition").stringValue());
            assertEquals(1, f.sessions.size());
            var receipt = f.access.creationCommand(CommandLookupRef.of(scope, key)).toCompletableFuture().join().commandView().orElseThrow().receipt();
            assertEquals(original.fingerprint(), receipt.intentFingerprint().digest());
            assertTrue(rpc.call("inject", "session/create", Map.of("parentScope", scope, "commandKey", "injected",
                    "intentVersion", "cfa.command-intent/1", "request", Map.of("actor", "attacker"), "retryOriginal", false)).has("error"));
            assertEquals(1, f.sessions.size());
        }
    }

    @Test void queuedCancelAndUnsupportedRespondUseOriginalTargetsWithoutAnotherModel() throws Exception {
        try (var f = new Fixture(temporary); var rpc = new Rpc(f.host)) {
            var ref = create(f, rpc);
            var active = f.submit(ref, "active"); assertTrue(f.entered.await(5, TimeUnit.SECONDS));
            var queued = f.submit(ref, "queued");
            var cancel = new AppSessionProtocol.TurnCancelParams(ref.scope(), ref.sessionId(), queued.turnId(), "cancel", "cfa.command-intent/1", false);
            var original = rpc.result("cancel-rpc", "turn/cancel", cancel);
            assertEquals("ACCEPTED", original.path("disposition").stringValue());
            assertEquals(original, rpc.result("cancel-rpc", "turn/cancel", new AppSessionProtocol.TurnCancelParams(ref.scope(),
                    ref.sessionId(), queued.turnId(), "cancel", "cfa.command-intent/1", true)));
            var read = rpc.result("queued", "turn/read", new AppSessionProtocol.TurnTargetParams(ref.scope(), ref.sessionId(), queued.turnId()));
            assertEquals("CANCELLED", read.path("declaration").path("turn").path("progress").path("termination").path("reason").stringValue());
            var target = InteractionRef.of(queued, "original-interaction");
            var body = object(CommandIntentCodec.encodeRequest(new CommandIntentInput.Respond(target, ACTOR,
                    new CommandIntentInput.RespondRequest(3, new CommandIntentInput.Reject("USER_REJECTED")), Optional.empty())).bytes());
            int modelsBeforeResponses = f.models.get();
            var rejected = rpc.call("respond", "interaction/respond", new AppSessionProtocol.InteractionRespondParams(ref.scope(),
                    ref.sessionId(), queued.turnId(), target.interactionId(), "respond-key", "cfa.command-intent/1", body, false));
            assertEquals(-32004, rejected.path("error").path("code").intValue());
            assertEquals("protocol.capability-not-negotiated", rejected.path("error").path("data").path("reasonCode").stringValue());
            assertEquals("product.response-not-supported", rejected.path("error").path("message").stringValue());
            assertFalse(rejected.has("result"));
            var approval = new CommandIntentInput.Respond(target, ACTOR, new CommandIntentInput.RespondRequest(7,
                    new CommandIntentInput.Approve("sha256:" + "a".repeat(64))), Optional.empty());
            var approveBody = object(CommandIntentCodec.encodeRequest(approval).bytes());
            var unsupportedApproval = rpc.call("approve", "interaction/respond", new AppSessionProtocol.InteractionRespondParams(
                    ref.scope(), ref.sessionId(), queued.turnId(), target.interactionId(), "approve-original",
                    "cfa.command-intent/1", approveBody, false));
            assertEquals(-32004, unsupportedApproval.path("error").path("code").intValue());
            assertEquals("protocol.capability-not-negotiated", unsupportedApproval.path("error").path("data").path("reasonCode").stringValue());
            assertEquals("product.response-not-supported", unsupportedApproval.path("error").path("message").stringValue());
            assertFalse(unsupportedApproval.has("result"));
            var catalog = new ProductSessionCatalog(f.assembly);
            assertTrue(catalog.find(CommandLookupRef.of(ref.scope(), CommandKey.of("respond-key")), Optional.of(ref)).isEmpty());
            assertTrue(catalog.find(CommandLookupRef.of(ref.scope(), CommandKey.of("approve-original")), Optional.of(ref)).isEmpty());
            assertEquals(0, f.responseCalls.get(), "Unsupported new responses must not reach the original authority");
            assertEquals(modelsBeforeResponses, f.models.get());
            f.response.complete(answer());
            f.sessions.get(0).completion(active.turnId()).toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(1, f.models.get());
            var observed = rpc.result("active", "turn/read", new AppSessionProtocol.TurnTargetParams(ref.scope(), ref.sessionId(), active.turnId()));
            var outputs = rpc.result("outputs", "turn/outputs", new AppSessionProtocol.SessionOutputsParams(
                    object(JSON.writeValueAsBytes(observed.path("declaration"))), Map.of(), 100, 262144));
            assertTrue(outputs.path("declaration").has("items"));
            assertEquals(0, f.resourceChecks.get());
        }
    }

    @Test void submitRpcRetainsExactIntentAndRefusesNewWorkWithoutReadyResources() throws Exception {
        try (var f = new Fixture(temporary); var rpc = new Rpc(f.host)) {
            var ref = create(f, rpc);
            var request = SubmitRequest.text("same original input"); var key = CommandKey.of("original-submit");
            var input = new CommandIntentInput.Submit(ref, ACTOR, new CommandIntentInput.SubmitRequest(
                    new CommandIntentInput.UserInput(request.content(), request.metadata()), Optional.empty(),
                    OptionalLong.empty(), Optional.empty()), Optional.empty());
            var body = object(CommandIntentCodec.encodeRequest(input).bytes());
            new ProductSessionCatalog(f.assembly).prepare(CommandLookupRef.of(ref.scope(), key), Optional.of(ref), CommandReceipt.Kind.SUBMIT, input);
            CommandReceipt receipt;
            try (var session = f.access.session(ref)) {
                receipt = ((CommandReply.Accepted<?>) session.submit(request, key).toCompletableFuture().join()).receipt();
            }
            assertTrue(f.entered.await(5, TimeUnit.SECONDS));
            var result = rpc.result("submit", "session/submit", new AppSessionProtocol.SessionSubmitParams(ref.scope(), ref.sessionId(),
                    key.value(), "cfa.command-intent/1", body, false));
            assertEquals(JSON.readTree(CommandReceiptCodec.encodeAccepted(receipt).bytes()), result.path("declaration"));
            assertTrue(rpc.call("new-submit", "session/submit", new AppSessionProtocol.SessionSubmitParams(ref.scope(), ref.sessionId(),
                    "new-submit", "cfa.command-intent/1", body, false)).has("error"));
            assertEquals(1, f.models.get()); assertEquals(0, f.resourceChecks.get());
        }
    }

    private static SessionRef create(Fixture f, Rpc rpc) throws Exception {
        String scope = rpc.result("scope", "session/creationScope", Map.of()).path("declaration").path("scope").stringValue();
        assertEquals("ACCEPTED", rpc.result("create", "session/create", new AppSessionProtocol.SessionCreateParams(scope, "create",
                "cfa.command-intent/1", Map.of(), false)).path("disposition").stringValue());
        return ((CommandReceipt.SessionCreated) f.access.creationCommand(CommandLookupRef.of(scope, CommandKey.of("create")))
                .toCompletableFuture().join().commandView().orElseThrow().receipt().result()).sessionRef();
    }
    private static Map<String, Object> object(byte[] bytes) { return JSON.readValue(bytes, new TypeReference<>() {}); }
    private static ModelResponse answer() { return ModelResponse.completed(AgentMessage.assistant(MessageId.of("rpc-answer"), "done", List.of())); }
    private static final class Fixture implements AutoCloseable {
        final AtomicInteger models = new AtomicInteger(), resourceChecks = new AtomicInteger(), responseCalls = new AtomicInteger();
        final AtomicBoolean readAllowed = new AtomicBoolean(true);
        final CompletableFuture<ModelResponse> response = new CompletableFuture<>();
        final CountDownLatch entered = new CountDownLatch(1);
        final List<AgentSession> sessions = new ArrayList<>();
        final LocalSessionAccess.Owner owner;
        final LocalSessionAccess access;
        final ProductSessionAssembly assembly;
        final CodeProductHost host;
        Fixture(Path root) throws Exception {
            var model = new AgentModel() {
                public String id() { return "rpc-model"; }
                public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
                public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink) {
                    models.incrementAndGet(); entered.countDown(); return response;
                }
            };
            var definition = Agent.builder().id("rpc-local").instructions("test").model(model).build();
            owner = new LocalSessionAccess.Owner(turns -> {
                var session = new AgentSession(definition, AgentHarness.builder().build(), AgentRunnerOptions.defaults(), turns);
                sessions.add(session); return session;
            }, Clock.systemUTC());
            access = owner.access(ACTOR, "owner", permission -> permission != LocalSessionAccess.Permission.READ || readAllowed.get());
            Path workspace = Files.createDirectory(root.toRealPath().resolve("workspace"));
            var store = ProductResourceStore.initializeFresh(root.toRealPath().resolve("data"), workspace,
                    ProductModelProfile.parse("deepseek", "fixture", "max", 131072, "FIXED"));
            SessionAccess counted = (SessionAccess) java.lang.reflect.Proxy.newProxyInstance(
                    SessionAccess.class.getClassLoader(), new Class<?>[]{SessionAccess.class}, (proxy, method, args) -> {
                        try {
                            Object value = method.invoke(access, args);
                            if (!method.getName().equals("session")) return value;
                            var original = (SessionHandle) value;
                            return java.lang.reflect.Proxy.newProxyInstance(SessionHandle.class.getClassLoader(),
                                    new Class<?>[]{SessionHandle.class}, (handleProxy, operation, arguments) -> {
                                        if (operation.getName().equals("respond")) responseCalls.incrementAndGet();
                                        try { return operation.invoke(original, arguments); }
                                        catch (java.lang.reflect.InvocationTargetException failure) { throw failure.getCause(); }
                                    });
                        } catch (java.lang.reflect.InvocationTargetException failure) { throw failure.getCause(); }
                    });
            assembly = ProductSessionAssembly.ephemeralDevelopment(counted, ACTOR, store, ref -> resourceChecks.incrementAndGet());
            host = LongoCodeProductHost.forSessionAuthority(assembly);
        }
        TurnRef submit(SessionRef ref, String key) {
            try (var session = access.session(ref)) {
                return ((CommandReceipt.TurnAccepted) ((CommandReply.Accepted<?>) session.submit(SubmitRequest.text(key),
                        CommandKey.of(key)).toCompletableFuture().join()).result()).turnRef();
            }
        }
        public void close() { response.complete(answer()); host.close(); owner.end(); sessions.forEach(AgentSession::close); }
    }
    private static final class Rpc implements AutoCloseable {
        final PipedOutputStream requests = new PipedOutputStream();
        final PipedInputStream input = new PipedInputStream(requests, 65536);
        final PipedOutputStream output = new PipedOutputStream();
        final PipedInputStream responses = new PipedInputStream(output, 65536);
        final BufferedReader reader = new BufferedReader(new InputStreamReader(responses, StandardCharsets.UTF_8));
        final ExecutorService executor = Executors.newSingleThreadExecutor();
        final Future<?> serving;
        final JsonNode initialized;
        Rpc(CodeProductHost host) throws Exception {
            serving = executor.submit(() -> { new AppServerRuntime("rpc-test", host).serve(input, output); return null; });
            initialized = result("init", "initialize", new AppProtocol.InitializeParams(AppProtocol.VERSION, "rpc-test",
                    new AppProtocol.ClientCapabilities(true, true, true, true, true)));
        }
        JsonNode call(String id, String method, Object params) throws Exception {
            requests.write(JSON.writeValueAsBytes(Map.of("jsonrpc", "2.0", "id", id, "method", method, "params", params)));
            requests.write('\n'); requests.flush();
            while (true) {
                String line = reader.readLine(); assertNotNull(line);
                var frame = JSON.readTree(line);
                if (frame.has("id")) { assertEquals(id, frame.path("id").stringValue()); return frame; }
            }
        }
        JsonNode result(String id, String method, Object params) throws Exception {
            JsonNode response = call(id, method, params);
            assertTrue(response.has("result"), () -> "RPC failed: " + response); return response.path("result");
        }
        public void close() throws Exception {
            requests.close(); serving.get(5, TimeUnit.SECONDS); reader.close(); input.close(); output.close(); executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
