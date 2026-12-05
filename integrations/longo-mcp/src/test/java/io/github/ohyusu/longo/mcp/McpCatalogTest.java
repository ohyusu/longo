package io.github.ohyusu.longo.mcp;

import java.util.function.BooleanSupplier;
import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.harness.step.*;
import java.io.*;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.JsonNode;

@Timeout(15)
class McpCatalogTest {
    private static final String SUB = "io.modelcontextprotocol/subscriptionId";
    @Test void cachedCatalogNeverGrantsPermissionAndListChangeOnlyChangesNextStep() throws Exception {
        AtomicInteger revision = new AtomicInteger(1), lists = new AtomicInteger(), calls = new AtomicInteger();
        AtomicBoolean allowed = new AtomicBoolean(true); AtomicReference<String> subscription = new AtomicReference<>();
        var process = new ScriptProcess((request, peer) -> {
            switch (request.path("method").asString()) {
                case "subscriptions/listen" -> {
                    subscription.set(request.path("id").asString());
                    peer.emit(Map.of("jsonrpc", "2.0", "method", "notifications/subscriptions/acknowledged", "params",
                            Map.of("_meta", Map.of(SUB, subscription.get()), "notifications", Map.of("toolsListChanged", true))));
                }
                case "tools/list" -> { lists.incrementAndGet(); peer.result(request, catalog(revision.get(), 60000)); }
                case "tools/call" -> { calls.incrementAndGet(); peer.result(request, Map.of("resultType", "complete", "content", List.of())); }
                default -> fail("unexpected request");
            }
        });
        var channel = new McpStdioChannel(process, Duration.ofSeconds(4), Duration.ofSeconds(2));
        channel.subscribeTools();
        try (var provider = provider(channel, allowed)) {
            var old = get(provider.tools(step())).get(0);
            revision.set(2);
            assertEquals("revision 1", get(provider.tools(step())).get(0).spec().description());
            assertEquals(1, lists.get());
            allowed.set(false);
            var rejected = execute(old);
            assertEquals(ToolResult.Outcome.KNOWN_FAILURE, rejected.outcome());
            assertEquals(ToolResult.Disposition.STOP, rejected.disposition());
            assertEquals("mcp.permission-denied", rejected.errorCode());
            assertEquals(0, calls.get());
            long before = channel.catalogGeneration();
            process.emit(Map.of("jsonrpc", "2.0", "method", "notifications/tools/list_changed", "params",
                    Map.of("_meta", Map.of(SUB, subscription.get()))));
            waitFor(() -> channel.catalogGeneration() != before);
            assertEquals("revision 2", get(provider.tools(step())).get(0).spec().description());
            assertEquals("revision 1", old.spec().description());
            assertEquals(2, lists.get());
        }
        assertFalse(process.isAlive());
    }
    @Test void paginationCycleNeverPublishesPartialCatalog() throws Exception {
        AtomicInteger lists = new AtomicInteger();
        var process = new ScriptProcess((request, peer) -> {
            int page = lists.incrementAndGet();
            var result = new HashMap<String, Object>(catalog(page, 60000));
            result.put("tools", List.of(descriptor("read" + page, page)));
            result.put("nextCursor", "same-original-cursor"); peer.result(request, result);
        });
        try (var provider = provider(new McpStdioChannel(process, Duration.ofSeconds(3), Duration.ofSeconds(2)), new AtomicBoolean(true))) {
            var failure = assertThrows(ExecutionException.class, () -> get(provider.tools(step())));
            assertEquals("mcp.catalog-cycle", ((McpFailure) failure.getCause()).code);
            assertEquals(2, lists.get());
        }
    }
    @Test void expiredCatalogCannotFallBackAfterRefreshError() throws Exception {
        AtomicInteger lists = new AtomicInteger();
        var process = new ScriptProcess((request, peer) -> {
            if (lists.incrementAndGet() == 1) peer.result(request, catalog(1, 0));
            else peer.emit(Map.of("jsonrpc", "2.0", "id", request.path("id").asString(), "error", Map.of("code", -32603, "message", "unavailable")));
        });
        try (var provider = provider(new McpStdioChannel(process, Duration.ofSeconds(3), Duration.ofSeconds(2)), new AtomicBoolean(true))) {
            assertEquals(1, get(provider.tools(step())).size());
            assertThrows(ExecutionException.class, () -> get(provider.tools(step())));
            assertEquals(2, lists.get());
        }
    }
    @Test void boundedHandlerQueueAndCloseRetainNotDispatchedVersusUnknown() throws Exception {
        CountDownLatch admitted = new CountDownLatch(4); AtomicInteger calls = new AtomicInteger();
        var process = new ScriptProcess((request, peer) -> {
            if (request.path("method").asString().equals("tools/list")) peer.result(request, catalog(1, 60000));
            else if (request.path("method").asString().equals("tools/call")) { calls.incrementAndGet(); admitted.countDown(); }
        });
        var provider = provider(new McpStdioChannel(process, Duration.ofSeconds(8), Duration.ofSeconds(2)), new AtomicBoolean(true));
        try {
            Tool tool = get(provider.tools(step())).get(0);
            List<CompletionStage<ToolResult>> inFlight = new ArrayList<>();
            for (int i = 0; i < 4; i++) inFlight.add(tool.handler().execute(invocation(i), context()));
            assertTrue(admitted.await(2, TimeUnit.SECONDS));
            for (int i = 4; i < 36; i++) inFlight.add(tool.handler().execute(invocation(i), context()));
            var rejected = get(tool.handler().execute(invocation(36), context()));
            assertEquals("mcp.capacity", rejected.errorCode());
            assertEquals(ToolResult.Outcome.KNOWN_FAILURE, rejected.outcome());
            assertEquals(ToolResult.Disposition.STOP, rejected.disposition());
            provider.close();
            int unknown = 0, known = 0;
            for (var future : inFlight) {
                var result = get(future);
                if (result.outcome() == ToolResult.Outcome.UNKNOWN) unknown++;
                else if (result.outcome() == ToolResult.Outcome.KNOWN_FAILURE) known++;
            }
            assertEquals(4, unknown); assertEquals(32, known); assertEquals(4, calls.get());
            assertFalse(process.isAlive());
        } finally { provider.close(); }
    }
    @Test void modernServerRequestFailsOriginalCallWithoutSendingClientResponse() throws Exception {
        AtomicInteger frames = new AtomicInteger();
        var process = new ScriptProcess((request, peer) -> {
            frames.incrementAndGet();
            peer.emit(Map.of("jsonrpc", "2.0", "id", "server-owned", "method", "sampling/createMessage", "params", Map.of()));
        });
        try (var channel = new McpStdioChannel(process, Duration.ofSeconds(3), Duration.ofSeconds(2))) {
            var failure = assertThrows(McpFailure.class, () -> channel.request("tools/call", Map.of("name", "read")));
            assertTrue(failure.dispatched);
            assertEquals("mcp.server-request-unsupported", failure.code);
            assertEquals(1, frames.get());
            assertThrows(McpFailure.class, () -> channel.request("tools/call", Map.of("name", "read")));
            assertEquals(1, frames.get());
        }
    }
    @Test void cancelledDispatchedRequestDoesNotConsumeSiblingReplyOrCloseSharedConnection() throws Exception {
        assertDispatchedRequestIsolation(false);
    }

    @Test void expiredDispatchedRequestDoesNotConsumeSiblingReplyOrCloseSharedConnection() throws Exception {
        assertDispatchedRequestIsolation(true);
    }

    private static void assertDispatchedRequestIsolation(boolean expires) throws Exception {
        List<JsonNode> frames = new CopyOnWriteArrayList<>();
        Map<String, JsonNode> requests = new ConcurrentHashMap<>();
        List<String> cancelledIds = new CopyOnWriteArrayList<>();
        CountDownLatch dispatched = new CountDownLatch(2), cancellationSent = new CountDownLatch(1);
        AtomicBoolean cancelled = new AtomicBoolean();
        var process = new ScriptProcess((request, peer) -> {
            frames.add(request);
            switch (request.path("method").asString()) {
                case "tools/list" -> peer.result(request, catalog(1, 60000));
                case "tools/call" -> {
                    String marker = request.path("params").path("arguments").path("request").asString();
                    requests.put(marker, request);
                    if (marker.equals("C")) peer.result(request, textResult("C-response"));
                    else dispatched.countDown();
                }
                case "notifications/cancelled" -> {
                    cancelledIds.add(request.path("params").path("requestId").asString());
                    cancellationSent.countDown();
                }
                default -> fail("unexpected request");
            }
        });
        try (var provider = provider(new McpStdioChannel(process, Duration.ofSeconds(8), Duration.ofSeconds(2)),
                new AtomicBoolean(true))) {
            Tool tool = get(provider.tools(step())).get(0);
            var first = tool.handler().execute(isolatedInvocation("A"),
                    new ToolExecutionContext(Instant.now().plusSeconds(expires ? 3 : 10), cancelled::get));
            var sibling = tool.handler().execute(isolatedInvocation("B"), context());
            assertTrue(dispatched.await(2, TimeUnit.SECONDS), "both original requests must reach the wire");
            assertFalse(first.toCompletableFuture().isDone(), "terminate A only after both requests are dispatched");
            assertFalse(sibling.toCompletableFuture().isDone());
            JsonNode original = requests.get("A"), other = requests.get("B");
            assertNotNull(original); assertNotNull(other);
            String originalId = original.path("id").asString(), siblingId = other.path("id").asString();
            assertFalse(originalId.isBlank()); assertFalse(siblingId.isBlank());
            assertNotEquals(originalId, siblingId);
            assertEquals("A-only", original.path("params").path("arguments").path("value").asString());
            assertEquals("B-only", other.path("params").path("arguments").path("value").asString());

            if (!expires) cancelled.set(true);
            ToolResult stopped = first.toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(ToolResult.Outcome.UNKNOWN, stopped.outcome());
            assertEquals(ToolResult.Disposition.STOP, stopped.disposition());
            assertEquals("mcp.cancelled-or-timeout", stopped.errorCode());
            assertTrue(cancellationSent.await(2, TimeUnit.SECONDS));
            assertEquals(List.of(originalId), cancelledIds);
            assertFalse(sibling.toCompletableFuture().isDone(), "A termination must leave B pending");
            assertTrue(process.isAlive());

            // The reader must discard the retired A response before delivering B's own response.
            process.result(original, textResult("late-A-response"));
            process.result(other, textResult("B-response"));
            ToolResult siblingResult = get(sibling);
            assertEquals(ToolResult.Outcome.SUCCEEDED, siblingResult.outcome());
            assertEquals("B-response", siblingResult.requireTextOnly());
            assertSame(stopped, get(first), "late A success must not rewrite the original UNKNOWN result");

            ToolResult next = get(tool.handler().execute(isolatedInvocation("C"), context()));
            assertEquals(ToolResult.Outcome.SUCCEEDED, next.outcome());
            assertEquals("C-response", next.requireTextOnly());
            assertEquals("C-only", requests.get("C").path("params").path("arguments").path("value").asString());
            List<JsonNode> calls = frames.stream().filter(frame -> "tools/call".equals(frame.path("method").asString())).toList();
            assertEquals(3, calls.size(), "original A, original B and explicit C only; no automatic replay");
            assertEquals(3, calls.stream().map(frame -> frame.path("id").asString()).distinct().count());
            assertEquals(1, frames.stream().filter(frame -> "tools/list".equals(frame.path("method").asString())).count());
            assertEquals(5, frames.size());
            assertEquals(List.of(originalId), cancelledIds, "only A may send a cancellation notification");
            assertTrue(process.isAlive());
        }
        assertFalse(process.isAlive());
    }

    private static ToolInvocation isolatedInvocation(String marker) {
        return new ToolInvocation(RunId.of("run-" + marker), TurnId.of("turn-" + marker),
                ToolCallId.of("call-" + marker), "read",
                ToolInput.json(McpCodec.JSON.writeValueAsString(Map.of("request", marker, "value", marker + "-only"))), Map.of());
    }

    private static Map<String, Object> textResult(String text) {
        return Map.of("resultType", "complete", "content", List.of(Map.of("type", "text", "text", text)));
    }

    private static Map<String, Object> descriptor(String name, int revision) {
        return Map.of("name", name, "description", "revision " + revision, "inputSchema", Map.of("type", "object"));
    }
    private static Map<String, Object> catalog(int revision, long ttl) {
        return Map.of("resultType", "complete", "tools", List.of(descriptor("read", revision)), "ttlMs", ttl);
    }
    private static McpToolProvider provider(McpStdioChannel channel, AtomicBoolean allowed) {
        var spec = new McpServerSpec("script", List.of("/not-launched"), Path.of("/not-probed"), Map.of(), "a".repeat(64),
                Duration.ofSeconds(8), Duration.ofSeconds(3));
        return new McpToolProvider(spec, new McpAccessPolicy() {
            public void authorizeStart(McpServerSpec ignored) { fail("package-private fixture does not launch"); }
            public Optional<String> localToolName(McpServerSpec ignored, McpToolDescriptor tool, HarnessStepContext step) { return Optional.of(tool.name()); }
            public void authorizeCall(McpServerSpec ignored, McpToolDescriptor tool, ToolInvocation invocation) {
                if (!allowed.get()) throw new IllegalStateException("revoked");
            }
        }, ContributionIdentity.of("script", "1"), channel);
    }
    private static HarnessStepContext step() { return HarnessStepContext.builder(AgentId.of("agent"), RunId.of("run"), TurnId.of("turn"), Instant.now().plusSeconds(10)).build(); }
    private static ToolInvocation invocation(int number) { return new ToolInvocation(RunId.of("run"), TurnId.of("turn"), ToolCallId.of("call" + number), "read", ToolInput.json("{}"), Map.of()); }
    private static ToolExecutionContext context() { return new ToolExecutionContext(Instant.now().plusSeconds(10), () -> false); }
    private static ToolResult execute(Tool tool) throws Exception { return get(tool.handler().execute(invocation(0), context())); }
    private static <T> T get(CompletionStage<T> value) throws Exception { return value.toCompletableFuture().get(4, TimeUnit.SECONDS); }
    private static void waitFor(BooleanSupplier condition) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!condition.getAsBoolean() && System.nanoTime() < end) Thread.sleep(2);
        assertTrue(condition.getAsBoolean());
    }
    static final class ScriptProcess extends Process {
        private final PipedInputStream stdout = new PipedInputStream(65536);
        private final PipedOutputStream server;
        private final CountDownLatch exited = new CountDownLatch(1);
        private final OutputStream client;
        ScriptProcess(BiConsumer<JsonNode, ScriptProcess> script) throws IOException {
            server = new PipedOutputStream(stdout);
            client = new ByteArrayOutputStream() {
                @Override public synchronized void write(byte[] bytes, int offset, int length) {
                    super.write(bytes, offset, length);
                    if (bytes[offset + length - 1] == '\n') {
                        byte[] frame = toByteArray(); reset(); script.accept(McpCodec.JSON.readTree(frame), ScriptProcess.this);
                    }
                }
            };
        }
        synchronized void emit(Object message) {
            try { server.write(McpCodec.JSON.writeValueAsBytes(message)); server.write('\n'); server.flush(); }
            catch (IOException failure) { throw new UncheckedIOException(failure); }
        }
        void result(JsonNode request, Object result) { emit(Map.of("jsonrpc", "2.0", "id", request.path("id").asString(), "result", result)); }
        @Override public OutputStream getOutputStream() { return client; }
        @Override public InputStream getInputStream() { return stdout; }
        @Override public InputStream getErrorStream() { return InputStream.nullInputStream(); }
        @Override public int waitFor() throws InterruptedException { exited.await(); return 0; }
        @Override public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException { return exited.await(timeout, unit); }
        @Override public int exitValue() { if (isAlive()) throw new IllegalThreadStateException(); return 0; }
        @Override public boolean isAlive() { return exited.getCount() != 0; }
        @Override public void destroy() { try { server.close(); } catch (IOException ignored) { } exited.countDown(); }
        @Override public Process destroyForcibly() { destroy(); return this; }
    }
}
