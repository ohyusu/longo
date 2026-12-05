package io.github.ohyusu.longo.appserver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.protocol.AppSessionProtocol;
import io.github.ohyusu.longo.appserver.task.CodeProductHost;
import io.github.ohyusu.longo.appserver.task.CodeSessionAuthority;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Public JSONL correlation boundary; no model, workspace, or business task is opened. */
@Timeout(20)
class AppServerRpcCorrelationTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String SCOPE = "scope-request-admission";
    private static final String SESSION = "session-request-admission";
    private static final String TURN = "turn-request-admission";
    private static final String INTENT = "cfa.command-intent/1";

    @Test
    void pendingRpcIdCannotSelectAnotherAuthorityLane() throws Exception {
        var held = new CompletableFuture<AppSessionProtocol.SessionReadResult>();
        var entered = new CountDownLatch(1);
        var cancels = new AtomicInteger();
        try (Connection connection = new Connection((method, params) -> {
            if (method.equals("snapshot")) { entered.countDown(); return held; }
            cancels.incrementAndGet();
            return completedCommand(params);
        }, () -> held.complete(read("original-read")))) {
            connection.send("shared-rpc", "session/snapshot", target());
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            connection.send("shared-rpc", "turn/cancel", cancel("not-entered", false));
            assertConflict(connection.response("shared-rpc"));
            assertEquals(0, cancels.get(), "A conflicting envelope must not enter the control authority");
            held.complete(read("original-read"));
            assertEquals("original-read", connection.response("shared-rpc").get("result")
                    .get("declaration").get("value").stringValue());
        }
    }

    @Test
    void canonicalRetransmissionHasOneInvocationAndOneResponse() throws Exception {
        var held = new CompletableFuture<AppSessionProtocol.SessionReadResult>();
        var calls = new AtomicInteger();
        try (Connection connection = new Connection((method, params) -> {
            // A later ordinary offer is an invocation barrier for the duplicate envelope.
            if (JSON.valueToTree(params).get("sessionId").stringValue().equals("session-barrier")) {
                return CompletableFuture.completedFuture(read("barrier"));
            }
            calls.incrementAndGet();
            return held;
        }, () -> held.complete(read("single-read")))) {
            var reordered = new java.util.LinkedHashMap<String, Object>();
            reordered.put("sessionId", SESSION);
            reordered.put("scope", SCOPE);
            connection.send("same-envelope", "session/snapshot", target());
            connection.send("same-envelope", "session/snapshot", reordered);
            connection.send("barrier", "session/snapshot", Map.of("scope", SCOPE, "sessionId", "session-barrier"));
            assertTrue(connection.response("barrier").has("result"));
            assertEquals(1, calls.get(), "A canonical duplicate must not create another authority call");
            held.complete(read("single-read"));
            assertEquals("single-read", connection.response("same-envelope").get("result")
                    .get("declaration").get("value").stringValue());
            connection.endInput();
            connection.awaitStopped();
            assertNull(connection.replies.get("same-envelope").poll(), "A coalesced offer has one response");
        }
    }

    @Test
    void pendingRpcIdCannotExecuteShutdownBarrier() throws Exception {
        var held = new CompletableFuture<AppSessionProtocol.SessionReadResult>();
        var entered = new CountDownLatch(1);
        try (Connection connection = new Connection((method, params) -> {
            entered.countDown();
            return held;
        }, () -> held.complete(read("original-read")))) {
            connection.send("read-or-shutdown", "session/snapshot", target());
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            connection.send("read-or-shutdown", "runtime/shutdown", Map.of());
            assertConflict(connection.response("read-or-shutdown"));
            assertFalse(connection.hostClosed.get(), "A conflicting shutdown must not close the connection");
            held.complete(read("original-read"));
            assertEquals("original-read", connection.response("read-or-shutdown").get("result")
                    .get("declaration").get("value").stringValue());
        }
    }

    private static void assertConflict(JsonNode response) {
        assertTrue(response.has("error"), response.toString());
        assertEquals("protocol.request-id-reused", response.get("error").get("data").get("reasonCode").stringValue());
    }

    private static CompletableFuture<AppSessionProtocol.SessionCommandResult> completedCommand(Object params) {
        String key = params instanceof AppSessionProtocol.TurnCancelParams cancel
                ? cancel.commandKey() : ((AppSessionProtocol.InteractionRespondParams) params).commandKey();
        return CompletableFuture.completedFuture(new AppSessionProtocol.SessionCommandResult(
                AppSessionProtocol.SessionCommandDisposition.ACCEPTED, SCOPE, key,
                Map.of("receipt", Map.of("commandKey", key)), "", ""));
    }

    private static AppSessionProtocol.SessionReadResult read(String value) {
        return new AppSessionProtocol.SessionReadResult(Map.of("value", value));
    }

    private static void assertCommand(JsonNode response, String key) {
        assertTrue(response.has("result"), response.toString());
        assertEquals(key, response.get("result").get("commandKey").stringValue());
        assertEquals(key, response.get("result").get("declaration").get("receipt").get("commandKey").stringValue());
    }

    private static Map<String, Object> target() {
        return Map.of("scope", SCOPE, "sessionId", SESSION);
    }

    private static Map<String, Object> cancel(String key, boolean retry) {
        return Map.of("scope", SCOPE, "sessionId", SESSION, "turnId", TURN, "commandKey", key,
                "intentVersion", INTENT, "retryOriginal", retry);
    }

    private static Map<String, Object> respond(String key) {
        return Map.of("scope", SCOPE, "sessionId", SESSION, "turnId", TURN,
                "interactionId", "interaction-request-admission", "commandKey", key,
                "intentVersion", INTENT, "retryOriginal", false,
                "request", Map.of("expectedRevision", "7", "rejectionReason", "original-reason"));
    }

    @FunctionalInterface
    private interface AuthorityCall {
        Object invoke(String method, Object params) throws Throwable;
    }

    private static final class Connection implements AutoCloseable {
        private final PipedOutputStream requests = new PipedOutputStream();
        private final Map<String, BlockingQueue<JsonNode>> replies = new ConcurrentHashMap<>();
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final AtomicBoolean hostClosed = new AtomicBoolean();
        private final AtomicInteger outputFrames = new AtomicInteger();
        private final AtomicBoolean inputEnded = new AtomicBoolean();
        private final LongoAppServer server;
        private final Thread serving;
        private final Runnable release;

        Connection(AuthorityCall action, Runnable release) throws Exception {
            this.release = release;
            PipedInputStream input = new PipedInputStream(requests, 1_048_576);
            CodeSessionAuthority authority = (CodeSessionAuthority) Proxy.newProxyInstance(
                    CodeSessionAuthority.class.getClassLoader(), new Class<?>[]{CodeSessionAuthority.class},
                    (proxy, method, arguments) -> {
                        if (method.getName().equals("information")) {
                            return new AppSessionProtocol.SessionAuthorityInfo(true, "EPHEMERAL_DEVELOPMENT", INTENT, Map.of());
                        }
                        return action.invoke(method.getName(), arguments == null || arguments.length == 0 ? null : arguments[0]);
                    });
            CodeProductHost host = (CodeProductHost) Proxy.newProxyInstance(
                    CodeProductHost.class.getClassLoader(), new Class<?>[]{CodeProductHost.class},
                    (proxy, method, arguments) -> {
                        if (method.getName().equals("sessionAuthority")) return Optional.of(authority);
                        if (method.getName().equals("close")) { hostClosed.set(true); return null; }
                        if (method.getName().equals("open")) throw new AssertionError("No business task may be opened");
                        if (method.isDefault()) {
                            return InvocationHandler.invokeDefault(proxy, method, arguments == null ? new Object[0] : arguments);
                        }
                        if (method.getName().equals("toString")) return "AdmissionTestHost";
                        throw new AssertionError("Unexpected Host operation: " + method.getName());
                    });
            server = new LongoAppServer("request-admission-test", host);
            OutputStream sink = new OutputStream() {
                private final ByteArrayOutputStream line = new ByteArrayOutputStream();

                @Override
                public synchronized void write(int value) {
                    if (value != '\n') { line.write(value); return; }
                    JsonNode frame = JSON.readTree(line.toByteArray());
                    line.reset();
                    outputFrames.incrementAndGet();
                    if (frame.has("id") && frame.get("id").isString()) {
                        replies.computeIfAbsent(frame.get("id").stringValue(), ignored -> new LinkedBlockingQueue<>()).add(frame);
                    }
                }
            };
            serving = new Thread(() -> {
                try { server.serve(input, sink); }
                catch (Throwable problem) { failure.set(problem); }
            }, "app-request-admission-test-server");
            serving.setDaemon(true);
            serving.start();
            send("initialize", "initialize", Map.of("protocolVersion", AppProtocol.VERSION,
                    "clientVersion", "request-admission-test", "capabilities", Map.of(
                            "assistantDeltas", false, "approvalRequests", false, "questionRequests", false,
                            "artifactRanges", false, "workspaceDiffPages", false)));
            assertTrue(response("initialize").has("result"));
        }

        void send(String id, String method, Map<String, Object> params) throws IOException {
            requests.write(JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "id", id, "method", method, "params", params))
                    .getBytes(StandardCharsets.UTF_8));
            requests.write('\n');
            requests.flush();
        }

        JsonNode response(String id) throws InterruptedException {
            JsonNode result = replies.computeIfAbsent(id, ignored -> new LinkedBlockingQueue<>()).poll(3, TimeUnit.SECONDS);
            assertNotNull(result, () -> "Missing response for " + id + "; server failure=" + failure.get());
            return result;
        }

        void endInput() throws IOException {
            if (inputEnded.compareAndSet(false, true)) requests.close();
        }

        void awaitStopped() throws InterruptedException {
            serving.join(8_000);
            assertFalse(serving.isAlive(), "The public serve call did not stop within its bounded close budget");
            assertNull(failure.get(), () -> "Server failed: " + failure.get());
        }

        @Override
        public void close() throws Exception {
            release.run();
            endInput();
            awaitStopped();
        }
    }
}
