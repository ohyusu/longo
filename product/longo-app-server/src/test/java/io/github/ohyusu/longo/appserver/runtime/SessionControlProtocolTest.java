package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.protocol.AppSessionProtocol;
import io.github.ohyusu.longo.appserver.task.CodeProductCapability;
import io.github.ohyusu.longo.appserver.task.CodeProductHost;
import io.github.ohyusu.longo.appserver.task.CodeSessionAuthority;
import io.github.ohyusu.longo.appserver.task.CodeTask;
import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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
import static org.junit.jupiter.api.Assertions.*;

/** Exercises real JSONL framing and the original Session facade, with no model or business action. */
@Timeout(20)
class SessionControlProtocolTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String SCOPE = "scope-control-test";
    private static final String SESSION = "session-control-test";
    private static final String TURN = "turn-control-test";

    @Test
    void sessionAuthorityNeverAdvertisesOrFallsBackToTaskExecution() throws Exception {
        var authorityCalls = new AtomicInteger();
        try (Connection connection = new Connection((method, params) -> {
            authorityCalls.incrementAndGet();
            return CompletableFuture.completedFuture(read("unused"));
        }, () -> {}, Set.of(CodeProductCapability.QUESTION_INTERACTIONS, CodeProductCapability.PLAN_RUNS,
                CodeProductCapability.SESSION_FORK, CodeProductCapability.SESSION_RECOVERY))) {
            var capabilities = connection.initialized.get("capabilities");
            for (String name : List.of("assistantDeltas", "approvalRequests", "questionRequests", "planRuns",
                    "artifactRanges", "workspaceDiffPages", "sessionFork", "sessionModelProfileFork",
                    "sessionHistoricalFork", "sessionRecovery", "sessionInputs", "steer", "followUp", "parallelRuns")) {
                assertTrue(capabilities.has(name), name);
                assertFalse(capabilities.get(name).booleanValue(), name);
            }
            connection.send("task", "run/start", Map.of());
            assertEquals(AppProtocol.AppErrorReason.INVALID_STATE.code(), reason(connection.response("task")));
            assertEquals(0, authorityCalls.get());
        }
    }

    @Test
    void unavailableTerminalOperationsRetainCapabilityFailureOnTheWire() throws Exception {
        var authorityCalls = new AtomicInteger();
        try (Connection connection = new Connection((method, params) -> {
            authorityCalls.incrementAndGet();
            return CompletableFuture.completedFuture(read("unused"));
        }, () -> {})) {
            Map<String, Map<String, Object>> requests = Map.of(
                    "terminal/list", Map.of("sessionId", SESSION),
                    "terminal/open", Map.of("sessionId", SESSION, "columns", 80, "rows", 24),
                    "terminal/read", Map.of("terminalId", "terminal-unavailable", "cursor", 0, "maxCharacters", 1024),
                    "terminal/write", Map.of("terminalId", "terminal-unavailable", "input", "echo ready\n"),
                    "terminal/resize", Map.of("terminalId", "terminal-unavailable", "columns", 80, "rows", 24),
                    "terminal/close", Map.of("terminalId", "terminal-unavailable"));
            for (var request : requests.entrySet()) {
                String id = "unsupported-" + request.getKey().substring("terminal/".length());
                connection.send(id, request.getKey(), request.getValue());
                JsonNode response = connection.response(id);
                assertEquals(id, response.get("id").stringValue());
                assertEquals(-32004, response.get("error").get("code").intValue());
                assertEquals(AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED.code(), reason(response));
            }

            connection.send("invalid-terminal-read", "terminal/read",
                    Map.of("terminalId", "terminal-unavailable", "cursor", -1, "maxCharacters", 1024));
            JsonNode invalid = connection.response("invalid-terminal-read");
            assertEquals(-32602, invalid.get("error").get("code").intValue());
            assertEquals(AppProtocol.AppErrorReason.INVALID_PARAMS.code(), reason(invalid));
            assertEquals(0, authorityCalls.get());
        }
    }

    @Test
    void pendingReadDoesNotBlockCancelOrRespond() throws Exception {
        var held = new CompletableFuture<AppSessionProtocol.SessionReadResult>();
        var entered = new CountDownLatch(1);
        var controls = new CopyOnWriteArrayList<String>();
        try (Connection connection = new Connection((method, params) -> {
            if (method.equals("content")) { entered.countDown(); return held; }
            controls.add(method);
            return CompletableFuture.failedFuture(new IllegalStateException("controlled authority response"));
        }, () -> held.complete(read("released")))) {
            connection.send("slow", "session/content", content());
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            connection.send("cancel", "turn/cancel", cancel("cancel-original", false));
            assertEquals("cancel", connection.response("cancel").get("id").stringValue());
            connection.send("respond", "interaction/respond", respond("respond-original"));
            assertEquals("respond", connection.response("respond").get("id").stringValue());
            assertEquals(List.of("cancel", "respond"), controls);
            assertFalse(held.isDone(), "Control must enter before the read is released");
        }
    }

    @Test
    void synchronousReadBeforeReturningAStageDoesNotBlockControls() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        try (Connection connection = new Connection((method, params) -> {
            if (method.equals("content")) {
                entered.countDown();
                release.await();
                return CompletableFuture.completedFuture(read("released"));
            }
            calls.incrementAndGet();
            return CompletableFuture.failedFuture(new IllegalStateException("controlled authority response"));
        }, release::countDown)) {
            connection.send("slow", "session/content", content());
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            connection.send("cancel", "turn/cancel", cancel("cancel-original", false));
            connection.response("cancel");
            connection.send("respond", "interaction/respond", respond("respond-original"));
            connection.response("respond");
            assertEquals(2, calls.get());
            assertEquals(1L, release.getCount());
        }
    }

    @Test
    void incompleteStagesRetainOrdinaryCapacityAndReserveControls() throws Exception {
        var held = new CompletableFuture<AppSessionProtocol.SessionReadResult>();
        var reads = new AtomicInteger();
        var controls = new AtomicInteger();
        try (Connection connection = new Connection((method, params) -> {
            if (method.equals("content")) { reads.incrementAndGet(); return held; }
            controls.incrementAndGet();
            return CompletableFuture.failedFuture(new IllegalStateException("controlled authority response"));
        }, () -> held.complete(read("released")))) {
            for (int i = 0; i < 32; i++) connection.send("read-" + i, "session/content", content());
            connection.send("overflow", "session/content", content());
            assertEquals("protocol.request-capacity", reason(connection.response("overflow")));
            connection.send("cancel", "turn/cancel", cancel("cancel-original", false));
            connection.response("cancel");
            assertEquals(1, controls.get());
            assertTrue(reads.get() <= 32);
            assertFalse(held.isDone());
            held.complete(read("released"));
            for (int i = 0; i < 32; i++) connection.response("read-" + i);
            assertEquals(32, reads.get());
            connection.send("available", "session/content", content());
            assertTrue(connection.response("available").has("result"));
            assertEquals(33, reads.get());
        }
    }

    @Test
    void controlsAreBoundedIndependentlyOfOrdinaryRequests() throws Exception {
        var held = new CompletableFuture<AppSessionProtocol.SessionCommandResult>();
        var calls = new AtomicInteger();
        try (Connection connection = new Connection((method, params) -> {
            if (method.equals("cancel")) { calls.incrementAndGet(); return held; }
            return CompletableFuture.completedFuture(read("ordinary"));
        }, () -> held.completeExceptionally(new IllegalStateException("cleanup")))) {
            for (int i = 0; i < 8; i++) connection.send("cancel-" + i, "turn/cancel", cancel("key-" + i, false));
            connection.send("overflow", "turn/cancel", cancel("overflow-key", false));
            assertEquals("protocol.request-capacity", reason(connection.response("overflow")));
            connection.send("read", "session/content", content());
            assertTrue(connection.response("read").has("result"));
            assertTrue(calls.get() <= 8);
            assertFalse(held.isDone());
            held.completeExceptionally(new IllegalStateException("controlled authority response"));
            for (int i = 0; i < 8; i++) connection.response("cancel-" + i);
            assertEquals(8, calls.get());
        }
    }

    @Test
    void preservesOriginalCommandKeyAndRechecksReusedRpcIds() throws Exception {
        var calls = new CopyOnWriteArrayList<AppSessionProtocol.TurnCancelParams>();
        try (Connection connection = new Connection((method, params) -> {
            calls.add((AppSessionProtocol.TurnCancelParams) params);
            return CompletableFuture.failedFuture(new IllegalStateException("authority-observation-" + calls.size()));
        }, () -> {})) {
            connection.send("same-rpc", "turn/cancel", cancel("same-original-key", false));
            assertTrue(connection.response("same-rpc").get("error").get("message").stringValue().contains("observation-1"));
            connection.send("same-rpc", "turn/cancel", cancel("same-original-key", true));
            assertTrue(connection.response("same-rpc").get("error").get("message").stringValue().contains("observation-2"));
            assertEquals(2, calls.size());
            assertEquals(calls.get(0).commandKey(), calls.get(1).commandKey());
            assertFalse(calls.get(0).retryOriginal());
            assertTrue(calls.get(1).retryOriginal());
        }
    }

    @Test
    void responsesAreCorrelatedWhenAYoungerReadFinishesFirst() throws Exception {
        var held = new CompletableFuture<AppSessionProtocol.SessionReadResult>();
        var calls = new AtomicInteger();
        try (Connection connection = new Connection((method, params) ->
                calls.incrementAndGet() == 1 ? held : CompletableFuture.completedFuture(read("second")),
                () -> held.complete(read("first")))) {
            connection.send("first", "session/content", content());
            connection.send("second", "session/content", content());
            assertEquals("second", connection.response("second").get("result").get("declaration").get("value").stringValue());
            assertFalse(held.isDone());
            held.complete(read("first"));
            assertEquals("first", connection.response("first").get("result").get("declaration").get("value").stringValue());
        }
    }

    @Test
    void idleShutdownIncludesOutstandingSessionResponses() throws Exception {
        var held = new CompletableFuture<AppSessionProtocol.SessionReadResult>();
        var entered = new CountDownLatch(1);
        try (Connection connection = new Connection((method, params) -> { entered.countDown(); return held; },
                () -> held.complete(read("released")))) {
            connection.send("read", "session/content", content());
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            assertFalse(connection.runtime.shutdownIfIdle());
            held.complete(read("released"));
            connection.response("read");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            boolean accepted = false;
            while (!(accepted = connection.runtime.shutdownIfIdle()) && System.nanoTime() < deadline) Thread.sleep(1);
            assertTrue(accepted);
            connection.awaitStopped();
        }
    }

    @Test
    void shutdownDetachesPendingResponsesWithoutCancellingAuthorityWork() throws Exception {
        var held = new CompletableFuture<AppSessionProtocol.SessionReadResult>();
        var entered = new CountDownLatch(1);
        try (Connection connection = new Connection((method, params) -> { entered.countDown(); return held; },
                () -> held.complete(read("released")))) {
            connection.send("read", "session/content", content());
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            connection.send("stop", "runtime/shutdown", Map.of());
            assertTrue(connection.response("stop").get("result").get("accepted").booleanValue());
            connection.awaitStopped();
            assertTrue(connection.hostClosed.get());
            assertFalse(held.isDone(), "Transport must not cancel the authority's original stage");
            int before = connection.outputFrames.get();
            held.complete(read("late"));
            assertEquals(before, connection.outputFrames.get());
            assertFalse(connection.hasResponse("read"));
        }
    }

    @Test
    void shutdownDropsUnclaimedRequestsWithoutInterruptingTheEnteredOwner() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var interrupted = new AtomicBoolean();
        var worker = new AtomicReference<Thread>();
        try (Connection connection = new Connection((method, params) -> {
            calls.incrementAndGet();
            worker.compareAndSet(null, Thread.currentThread());
            entered.countDown();
            try { release.await(); }
            catch (InterruptedException stop) { interrupted.set(true); throw stop; }
            return CompletableFuture.completedFuture(read("released"));
        }, release::countDown)) {
            connection.send("entered", "session/content", content());
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            connection.send("queued", "session/content", content());
            connection.send("stop", "runtime/shutdown", Map.of());
            connection.response("stop");
            connection.awaitStopped();
            assertFalse(interrupted.get());
            assertEquals(1, calls.get());
            release.countDown();
            worker.get().join(3_000);
            assertFalse(worker.get().isAlive(), "Entered worker must retire after the owner call returns");
            assertFalse(interrupted.get());
            assertEquals(1, calls.get(), "Queued calls must not enter after transport close");
        }
    }

    @Test
    void eofDetachesPendingResponsesWithoutCancellingAuthorityWork() throws Exception {
        var held = new CompletableFuture<AppSessionProtocol.SessionReadResult>();
        var entered = new CountDownLatch(1);
        try (Connection connection = new Connection((method, params) -> { entered.countDown(); return held; },
                () -> held.complete(read("released")))) {
            connection.send("read", "session/content", content());
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            connection.requests.close();
            connection.awaitStopped();
            assertTrue(connection.hostClosed.get());
            assertFalse(held.isDone(), "EOF must not cancel the authority's original stage");
            int before = connection.outputFrames.get();
            held.complete(read("late"));
            assertEquals(before, connection.outputFrames.get());
            assertFalse(connection.hasResponse("read"));
        }
    }

    @Test
    void malformedParametersNeverReachAuthorityAndAsyncFailuresKeepTheirId() throws Exception {
        var calls = new AtomicInteger();
        try (Connection connection = new Connection((method, params) -> {
            calls.incrementAndGet();
            return CompletableFuture.failedFuture(new IllegalArgumentException("controlled invalid request"));
        }, () -> {})) {
            var invalid = new java.util.LinkedHashMap<>(content());
            invalid.put("byteLength", 1);
            connection.send("invalid", "session/content", invalid);
            assertEquals("protocol.invalid-params", reason(connection.response("invalid")));
            assertEquals(0, calls.get());
            connection.send("async", "session/content", content());
            assertEquals("protocol.invalid-params", reason(connection.response("async")));
            assertEquals(1, calls.get());
        }
    }

    @Test
    void synchronousUnsupportedSessionResponseReportsCapabilityWithoutAResult() throws Exception {
        var calls = new AtomicInteger();
        try (Connection connection = new Connection((method, params) -> {
            assertEquals("respond", method);
            calls.incrementAndGet();
            throw new UnsupportedOperationException("controlled synchronous Session capability");
        }, () -> {})) {
            connection.send("unsupported-sync", "interaction/respond", respond("original-sync-key"));
            var response = connection.response("unsupported-sync");
            assertEquals("unsupported-sync", response.get("id").stringValue());
            assertEquals(-32004, response.get("error").get("code").intValue());
            assertEquals("protocol.capability-not-negotiated", reason(response));
            assertEquals("controlled synchronous Session capability", response.get("error").get("message").stringValue());
            assertFalse(response.has("result"), "Transport cannot fabricate an authority rejection receipt");
            assertEquals(1, calls.get());
        }
    }

    @Test
    void failedSessionStageReportsCapabilityWithoutAResult() throws Exception {
        var held = new CompletableFuture<AppSessionProtocol.SessionCommandResult>();
        var entered = new CountDownLatch(1);
        var calls = new AtomicInteger();
        try (Connection connection = new Connection((method, params) -> {
            assertEquals("respond", method);
            calls.incrementAndGet();
            entered.countDown();
            return held;
        }, () -> held.completeExceptionally(new IllegalStateException("cleanup")))) {
            connection.send("unsupported-stage", "interaction/respond", respond("original-stage-key"));
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            held.completeExceptionally(new UnsupportedOperationException("controlled asynchronous Session capability"));
            var response = connection.response("unsupported-stage");
            assertEquals("unsupported-stage", response.get("id").stringValue());
            assertEquals(-32004, response.get("error").get("code").intValue());
            assertEquals("protocol.capability-not-negotiated", reason(response));
            assertEquals("controlled asynchronous Session capability", response.get("error").get("message").stringValue());
            assertFalse(response.has("result"), "Transport cannot fabricate an authority rejection receipt");
            assertEquals(1, calls.get());
        }
    }

    @Test
    void originalCommandKeyCanBeRetriedWithAnotherRpcIdWhileTheFirstResponseIsPending() throws Exception {
        var held = new CompletableFuture<AppSessionProtocol.SessionCommandResult>();
        var entered = new CountDownLatch(1);
        var calls = new CopyOnWriteArrayList<AppSessionProtocol.TurnCancelParams>();
        try (Connection connection = new Connection((method, params) -> {
            assertEquals("cancel", method);
            calls.add((AppSessionProtocol.TurnCancelParams) params);
            if (calls.size() == 1) { entered.countDown(); return held; }
            return CompletableFuture.failedFuture(new IllegalStateException("original authority checked retry"));
        }, () -> held.completeExceptionally(new IllegalStateException("cleanup")))) {
            connection.send("first-rpc", "turn/cancel", cancel("same-original-key", false));
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            connection.send("retry-rpc", "turn/cancel", cancel("same-original-key", true));
            assertTrue(connection.response("retry-rpc").get("error").get("message").stringValue().contains("checked retry"));
            assertFalse(held.isDone());
            assertEquals(2, calls.size());
            assertEquals(calls.get(0).commandKey(), calls.get(1).commandKey());
            assertFalse(calls.get(0).retryOriginal());
            assertTrue(calls.get(1).retryOriginal());
        }
    }

    // Reuse after a delivered response is exercised deterministically by SessionRpcReuseTest.

    private static String reason(JsonNode response) {
        return response.get("error").get("data").get("reasonCode").stringValue();
    }

    private static AppSessionProtocol.SessionReadResult read(String value) {
        return new AppSessionProtocol.SessionReadResult(Map.of("value", value));
    }

    private static Map<String, Object> content() {
        return Map.of("scope", SCOPE, "sessionId", SESSION, "kind", "MESSAGE", "contentRef", "sha256:" + "a".repeat(64),
                "byteLength", "1", "maxBytes", 1);
    }

    private static Map<String, Object> cancel(String key, boolean retry) {
        return Map.of("scope", SCOPE, "sessionId", SESSION, "turnId", TURN, "commandKey", key,
                "intentVersion", "cfa.command-intent/1", "retryOriginal", retry);
    }

    private static Map<String, Object> respond(String key) {
        return Map.of("scope", SCOPE, "sessionId", SESSION, "turnId", TURN, "interactionId", "interaction-control-test",
                "commandKey", key, "intentVersion", "cfa.command-intent/1", "request", Map.of(), "retryOriginal", false);
    }

    @FunctionalInterface
    private interface AuthorityCall {
        Object invoke(String method, Object params) throws Throwable;
    }

    private static final class Connection implements AutoCloseable {
        private final PipedOutputStream requests = new PipedOutputStream();
        private final PipedInputStream input;
        private final Map<String, BlockingQueue<JsonNode>> replies = new ConcurrentHashMap<>();
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final AtomicBoolean hostClosed = new AtomicBoolean();
        private final AtomicInteger outputFrames = new AtomicInteger();
        private final AppServerRuntime runtime;
        private final Thread server;
        private final Runnable cleanup;
        private final JsonNode initialized;

        private Connection(AuthorityCall action, Runnable cleanup) throws Exception {
            this(action, cleanup, Set.of());
        }

        private Connection(AuthorityCall action, Runnable cleanup, Set<CodeProductCapability> capabilities) throws Exception {
            this.cleanup = cleanup;
            input = new PipedInputStream(requests, 1_048_576) {
                private volatile boolean closed;
                @Override public int read() throws IOException {
                    int value = super.read();
                    if (closed) throw new IOException("Controlled input closed while reading");
                    return value;
                }
                @Override public void close() throws IOException {
                    closed = true;
                    requests.close();
                    super.close();
                }
            };
            CodeSessionAuthority authority = (CodeSessionAuthority) Proxy.newProxyInstance(
                    CodeSessionAuthority.class.getClassLoader(), new Class<?>[]{CodeSessionAuthority.class},
                    (proxy, method, arguments) -> action.invoke(method.getName(),
                            arguments == null || arguments.length == 0 ? null : arguments[0]));
            runtime = new AppServerRuntime("session-control-test", new CodeProductHost() {
                @Override public Optional<CodeSessionAuthority> sessionAuthority() { return Optional.of(authority); }
                @Override public Set<CodeProductCapability> capabilities() { return capabilities; }
                @Override public CodeTask open(CodeTaskRequest request) { throw new AssertionError("No business task"); }
                @Override public void close() { hostClosed.set(true); }
            });
            OutputStream sink = new OutputStream() {
                private final ByteArrayOutputStream line = new ByteArrayOutputStream();
                @Override public synchronized void write(int value) {
                    if (value == '\n') {
                        JsonNode frame = JSON.readTree(line.toByteArray());
                        line.reset();
                        outputFrames.incrementAndGet();
                        if (frame.has("id") && frame.get("id").isString())
                            replies.computeIfAbsent(frame.get("id").stringValue(), ignored -> new LinkedBlockingQueue<>(4)).add(frame);
                    } else line.write(value);
                }
            };
            server = new Thread(() -> {
                try { runtime.serve(input, sink); }
                catch (Throwable problem) { failure.set(problem); }
            }, "session-control-test-server");
            server.setDaemon(true);
            server.start();
            send("init", "initialize", Map.of("protocolVersion", "2", "clientVersion", "session-control-test",
                    "capabilities", Map.of("assistantDeltas", false, "approvalRequests", false,
                            "questionRequests", false, "artifactRanges", false, "workspaceDiffPages", false)));
            var response = response("init");
            assertTrue(response.has("result"));
            initialized = response.get("result");
        }

        private void send(String id, String method, Map<String, Object> params) throws IOException {
            requests.write(JSON.writeValueAsBytes(Map.of("jsonrpc", "2.0", "id", id, "method", method, "params", params)));
            requests.write('\n');
            requests.flush();
        }

        private JsonNode response(String id) throws Exception {
            JsonNode response = replies.computeIfAbsent(id, ignored -> new LinkedBlockingQueue<>(4)).poll(3, TimeUnit.SECONDS);
            assertNotNull(response, "Response not observed: " + id + "; server failure: " + failure.get());
            return response;
        }

        private boolean hasResponse(String id) {
            BlockingQueue<JsonNode> queue = replies.get(id);
            return queue != null && !queue.isEmpty();
        }

        private void awaitStopped() throws Exception {
            server.join(8_000);
            assertFalse(server.isAlive(), "Owned connection thread did not stop");
            assertNull(failure.get(), "Connection failed");
        }

        @Override public void close() throws Exception {
            cleanup.run();
            requests.close();
            awaitStopped();
            input.close();
        }
    }
}
