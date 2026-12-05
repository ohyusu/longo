package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.appserver.LongoAppServer;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises reattachment through the real JSONL reader, dispatcher and Writer. */
final class RuntimeAttachProtocolTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String INITIALIZE = "{\"protocolVersion\":\"2\",\"clientVersion\":\"attach-test\",\"capabilities\":{"
            + "\"assistantDeltas\":false,\"approvalRequests\":false,\"questionRequests\":false,"
            + "\"artifactRanges\":false,\"workspaceDiffPages\":false}}";

    @Test
    void attachmentKeepsOriginalNegotiationAndRequestIdentityWithoutReinitializing() throws Exception {
        try (var fixture = new Fixture(false, false)) {
            fixture.send("probe", "runtime/attach", "{}");
            assertError(fixture.output.awaitResponse("probe", 1), -32001, "protocol.not-initialized");
            fixture.initialize();
            JsonNode original = fixture.output.awaitResponse("init", 1).path("result");

            fixture.send("attach", "runtime/attach", "{}");
            assertEquals(original, fixture.output.awaitResponse("attach", 1).path("result"));
            fixture.send("attach", "runtime/attach", "{}");
            assertEquals(original, fixture.output.awaitResponse("attach", 2).path("result"));

            fixture.send("init", "runtime/attach", "{}");
            assertError(fixture.output.awaitResponse("init", 2), -32600, "protocol.request-id-reused");
            fixture.send("unexpected-param", "runtime/attach", "{\"renegotiate\":true}");
            assertError(fixture.output.awaitResponse("unexpected-param", 1), -32602, "protocol.invalid-params");
            fixture.send("second-init", "initialize", INITIALIZE);
            assertError(fixture.output.awaitResponse("second-init", 1), -32002, "protocol.invalid-state");
            fixture.send("inventory", "runtime/list", "{}");
            assertEquals(0, fixture.output.awaitResponse("inventory", 1).path("result").path("runs").size());
            assertEquals(1, fixture.inventoryReads.get());
            assertEquals(1, fixture.hostInfoReads.get());
            assertEquals(1, fixture.output.initializedCount());
        }
    }

    @Test
    void attachmentCannotOvertakeOriginalInitializedAndDoesNotBlockTheRequestLane() throws Exception {
        try (var fixture = new Fixture(true, false)) {
            fixture.send("init", "initialize", INITIALIZE);
            assertTrue(fixture.output.firstFlushEntered.await(5, TimeUnit.SECONDS));
            fixture.send("attach", "runtime/attach", "{}");
            fixture.send("lane-probe", "session/creationScope", "{}");
            assertTrue(fixture.readEntered.await(5, TimeUnit.SECONDS), "A pending attach must leave the request lane free");
            fixture.output.releaseFirstFlush.countDown();

            JsonNode attached = fixture.output.awaitResponse("attach", 1);
            assertTrue(attached.has("result"), attached.toString());
            fixture.output.awaitResponse("lane-probe", 1);
            assertTrue(fixture.output.initializedIndex() < fixture.output.responseIndex("attach"),
                    "The original initialized notification must enter output before attach success");
            assertEquals(1, fixture.output.initializedCount());
        }
    }

    @Test
    void attachmentWaitsForOriginalRetainedRestorationBeforeReturningMetadata() throws Exception {
        try (var fixture = new Fixture(false, true)) {
            fixture.initialize();
            assertTrue(fixture.restoreEntered.await(5, TimeUnit.SECONDS));
            fixture.send("attach", "runtime/attach", "{}");
            fixture.send("lane-probe", "session/creationScope", "{}");
            fixture.output.awaitResponse("lane-probe", 1);
            assertFalse(fixture.output.hasResponse("attach"), "Restoration still owns the initialization boundary");
            assertFalse(fixture.server.shutdownIfIdle(), "Pending attach must retain dispatcher admission");

            fixture.releaseRestore.countDown();
            JsonNode attached = fixture.output.awaitResponse("attach", 1);
            assertEquals(fixture.output.awaitResponse("init", 1).path("result"), attached.path("result"));
            fixture.send("inventory", "runtime/list", "{}");
            assertTrue(fixture.output.awaitResponse("inventory", 1).has("result"));
            assertEquals(1, fixture.restoreCalls.get(), "Attach must not repeat Host restoration");
            assertEquals(1, fixture.inventoryReads.get());
        }
    }

    @Test
    void shutdownRetiresPendingAttachmentWithoutInterruptingOriginalRestoration() throws Exception {
        var fixture = new Fixture(false, true);
        try {
            fixture.initialize();
            assertTrue(fixture.restoreEntered.await(5, TimeUnit.SECONDS));
            fixture.send("attach", "runtime/attach", "{}");
            fixture.send("lane-probe", "session/creationScope", "{}");
            fixture.output.awaitResponse("lane-probe", 1);
            assertFalse(fixture.output.hasResponse("attach"));
            fixture.send("shutdown", "runtime/shutdown", "{}");
            assertTrue(fixture.output.awaitResponse("shutdown", 1).has("result"));
            fixture.releaseRestore.countDown();
        } finally {
            fixture.close();
        }
        assertFalse(fixture.output.hasResponse("attach"), "Retired transport must not publish late attach success");
        assertFalse(fixture.restoreInterrupted.get(), "Transport retirement does not own the original Host call");
        assertEquals(1, fixture.restoreCalls.get());
    }

    private static void assertError(JsonNode response, int code, String reason) {
        assertEquals(code, response.path("error").path("code").intValue(), response.toString());
        assertEquals(reason, response.path("error").path("data").path("reasonCode").stringValue());
    }

    private static final class Fixture implements AutoCloseable {
        final PipedOutputStream requests = new PipedOutputStream();
        final PipedInputStream source = new PipedInputStream(requests, 1_048_576);
        final RecordingOutput output;
        final CountDownLatch readEntered = new CountDownLatch(1);
        final CountDownLatch restoreEntered = new CountDownLatch(1);
        final CountDownLatch releaseRestore = new CountDownLatch(1);
        final AtomicInteger inventoryReads = new AtomicInteger();
        final AtomicInteger hostInfoReads = new AtomicInteger();
        final AtomicInteger restoreCalls = new AtomicInteger();
        final AtomicBoolean restoreInterrupted = new AtomicBoolean();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final LongoAppServer server;
        final Thread reader;

        Fixture(boolean holdFirstFlush, boolean retained) throws Exception {
            output = new RecordingOutput(holdFirstFlush);
            var authority = (CodeSessionAuthority) Proxy.newProxyInstance(CodeSessionAuthority.class.getClassLoader(),
                    new Class<?>[]{CodeSessionAuthority.class}, (proxy, method, arguments) -> {
                        if (method.getName().equals("creationScope")) {
                            readEntered.countDown();
                            return CompletableFuture.completedFuture(new AppSessionProtocol.SessionReadResult(Map.of("probe", true)));
                        }
                        throw new AssertionError("Unexpected authority call: " + method.getName());
                    });
            var host = (CodeProductHost) Proxy.newProxyInstance(CodeProductHost.class.getClassLoader(),
                    new Class<?>[]{CodeProductHost.class}, (proxy, method, arguments) -> {
                        if (method.getName().equals("sessionAuthority")) return Optional.of(authority);
                        if (method.getName().equals("retainedRunIds")) {
                            inventoryReads.incrementAndGet();
                            return retained ? List.of(RunId.of("retained-attach-test")) : List.of();
                        }
                        if (method.getName().equals("productHostInfo")) hostInfoReads.incrementAndGet();
                        if (method.getName().equals("retainedRunSession")) {
                            restoreCalls.incrementAndGet();
                            restoreEntered.countDown();
                            try {
                                assertTrue(releaseRestore.await(5, TimeUnit.SECONDS), "Original restoration was not released");
                            } catch (InterruptedException interrupted) {
                                restoreInterrupted.set(true);
                                throw interrupted;
                            }
                            return Optional.empty();
                        }
                        if (method.isDefault()) return InvocationHandler.invokeDefault(proxy, method,
                                arguments == null ? new Object[0] : arguments);
                        throw new AssertionError("Unexpected Host call: " + method.getName());
                    });
            server = new LongoAppServer("attach-test", host);
            reader = new Thread(() -> {
                try { server.serve(source, output); }
                catch (Throwable problem) { failure.set(problem); }
            }, "owned-runtime-attach-test-reader");
            reader.setDaemon(true);
            reader.start();
        }

        void initialize() throws Exception {
            send("init", "initialize", INITIALIZE);
            assertTrue(output.awaitResponse("init", 1).has("result"));
        }

        void send(String id, String method, String params) throws IOException {
            String frame = "{\"jsonrpc\":\"2.0\",\"id\":\"" + id + "\",\"method\":\"" + method + "\",\"params\":" + params + "}\n";
            requests.write(frame.getBytes(StandardCharsets.UTF_8));
            requests.flush();
        }

        @Override public void close() throws Exception {
            output.releaseFirstFlush.countDown();
            releaseRestore.countDown();
            requests.close();
            reader.join(8000);
            source.close();
            assertFalse(reader.isAlive(), "Owned protocol reader did not stop");
            assertNull(failure.get(), () -> "Unexpected protocol failure: " + failure.get());
        }
    }

    private static final class RecordingOutput extends OutputStream {
        private final ByteArrayOutputStream partial = new ByteArrayOutputStream();
        private final List<JsonNode> lines = new ArrayList<>();
        private final AtomicBoolean holdFirstFlush;
        final CountDownLatch firstFlushEntered = new CountDownLatch(1);
        final CountDownLatch releaseFirstFlush = new CountDownLatch(1);

        RecordingOutput(boolean hold) { holdFirstFlush = new AtomicBoolean(hold); }

        @Override public synchronized void write(int value) {
            if (value == '\n') {
                lines.add(JSON.readTree(partial.toString(StandardCharsets.UTF_8)));
                partial.reset();
                notifyAll();
            } else partial.write(value);
        }

        @Override public synchronized void write(byte[] bytes, int offset, int length) {
            for (int i = offset; i < offset + length; i++) write(bytes[i]);
        }

        @Override public void flush() throws IOException {
            if (!holdFirstFlush.compareAndSet(true, false)) return;
            firstFlushEntered.countDown();
            try {
                if (!releaseFirstFlush.await(5, TimeUnit.SECONDS)) throw new IOException("Initialization output was not released");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Initialization output was interrupted", interrupted);
            }
        }

        synchronized boolean hasResponse(String id) { return responseIndex(id) >= 0; }

        synchronized int responseIndex(String id) {
            for (int i = 0; i < lines.size(); i++) if (textEquals(lines.get(i).path("id"), id)) return i;
            return -1;
        }

        synchronized int initializedIndex() {
            for (int i = 0; i < lines.size(); i++) {
                if (textEquals(lines.get(i).path("params").path("type"), "initialized")) return i;
            }
            return -1;
        }

        synchronized long initializedCount() {
            return lines.stream().filter(line -> textEquals(line.path("params").path("type"), "initialized")).count();
        }

        private static boolean textEquals(JsonNode value, String expected) {
            return value.isString() && expected.equals(value.stringValue());
        }

        synchronized JsonNode awaitResponse(String id, int count) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (true) {
                List<JsonNode> matches = lines.stream().filter(line -> textEquals(line.path("id"), id)).toList();
                if (matches.size() >= count) return matches.get(count - 1);
                long remaining = deadline - System.nanoTime();
                assertTrue(remaining > 0L, "Response missing for " + id);
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            }
        }
    }
}
