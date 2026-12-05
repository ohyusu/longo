package io.github.ohyusu.longo.mcp.conformance;

import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;

@Timeout(30)
class Mcp2026OfficialPeerTest {
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final String MODERN = "2026-07-28";
    private static final String PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion";
    private static final String CLIENT_INFO = "io.modelcontextprotocol/clientInfo";
    private static final String CLIENT_CAPABILITIES = "io.modelcontextprotocol/clientCapabilities";
    private static final String SERVER_INFO = "io.modelcontextprotocol/serverInfo";
    private static final String SUBSCRIPTION_ID = "io.modelcontextprotocol/subscriptionId";
    private static final String REQUEST_STATE = "longo:opaque-state:+/=:%7Bbyte-exact%7D";

    @Test
    void verifiesModernDiscoveryEnvelopeAndDistinctCapabilityShapes() throws Exception {
        try (OfficialPeer peer = OfficialPeer.start()) {
            JsonNode malformed = peer.request(1, "tools/list", Map.of("_meta", Map.of(PROTOCOL_VERSION, MODERN)));
            assertError(malformed, -32_602);
            assertThat(malformed.get("error").get("message").stringValue()).contains("Invalid _meta envelope");

            JsonNode unsupported =
                    peer.request(2, "tools/list", Map.of("_meta", envelope("future-client", "2099-01-01")));
            assertError(unsupported, -32_022);
            assertThat(strings(unsupported.get("error").get("data").get("supported"), null)).containsExactly(MODERN);

            JsonNode discover = peer.request(3, "server/discover", Map.of("_meta", envelope("discover-client", MODERN)));
            JsonNode discovery = completeResult(discover);
            assertThat(strings(discovery.get("supportedVersions"), null)).containsExactly(MODERN);
            assertThat(discovery.get("ttlMs").longValue()).isEqualTo(30_000L);
            assertThat(discovery.get("cacheScope").stringValue()).isEqualTo("private");
            assertThat(discovery.get("serverInfo")).isNull();
            assertThat(discovery.get("_meta").get(SERVER_INFO).get("name").stringValue()).isEqualTo(
                    "longo-mcp-peer");
            assertThat(discovery.get("capabilities").get("tools").get("listChanged").booleanValue()).isTrue();
            assertThat(discovery.get("capabilities").get("resources").get("listChanged").booleanValue()).isTrue();
            assertThat(discovery.get("capabilities").get("prompts").get("listChanged").booleanValue()).isTrue();

            JsonNode tools =
                    completeResult(peer.request(4, "tools/list",
                            Map.of("_meta", envelope("second-client-identity", MODERN))));
            assertThat(strings(tools.get("tools"), "name")).containsExactly("echo", "deploy", "mutate-catalog");
            assertCache(tools, 60_000L, "public");
            assertThat(tools.get("tools").get(0).get("inputSchema").get("type").stringValue()).isEqualTo("object");

            JsonNode resources = completeResult(peer.request(5, "resources/list", enveloped()));
            assertThat(strings(resources.get("resources"), "name")).containsExactly("runtime-facts");
            assertThat(strings(resources.get("resources"), "uri")).containsExactly("longo://runtime/facts");
            assertCache(resources, 20_000L, "private");

            JsonNode resource =
                    completeResult(peer.request(6, "resources/read", params("uri", "longo://runtime/facts")));
            assertCache(resource, 5_000L, "private");
            assertThat(resource.get("contents").get(0).get("text").stringValue()).isEqualTo(
                    """
                {"runtime":"native"}""");

            JsonNode prompts = completeResult(peer.request(7, "prompts/list", enveloped()));
            assertThat(strings(prompts.get("prompts"), "name")).containsExactly("review-change");
            assertCache(prompts, 15_000L, "public");

            JsonNode prompt = completeResult(peer.request(8, "prompts/get",
                    params("name", "review-change", "arguments", Map.of("change", "typed seams"))));
            assertThat(prompt.get("messages").get(0).get("role").stringValue()).isEqualTo("user");
            assertThat(prompt.get("messages").get(0).get("content").get("text").stringValue())
                .isEqualTo("Review change: typed seams");

            JsonNode call = completeResult(peer.request(9, "tools/call",
                    params("name", "echo", "arguments", Map.of("text", "cross-language"))));
            assertThat(call.get("content").get(0).get("text").stringValue()).isEqualTo("cross-language");

            JsonNode lateInitialize = peer.request(10, "initialize",
                    Map.of("protocolVersion", "2025-11-25", "capabilities", Map.of(), "clientInfo",
                            Map.of("name", "legacy", "version", "1")));
            assertError(lateInitialize, -32_022);
            assertThat(peer.sentWire()).doesNotContain("Mcp-Session-Id");
        }
    }

    @Test
    void verifiesMultiRoundTripStateEchoAndFailClosedIntegrity() throws Exception {
        try (OfficialPeer peer = OfficialPeer.start()) {
            Map<String, Object> original = params("name", "deploy", "arguments", Map.of("environment", "staging"));
            JsonNode first = peer.request(1, "tools/call", original).get("result");
            assertThat(first.get("resultType").stringValue()).isEqualTo("input_required");
            assertThat(first.get("requestState").stringValue()).isEqualTo(REQUEST_STATE);
            assertThat(first.get("inputRequests").get("confirm").get("method").stringValue()).isEqualTo(
                    "elicitation/create");

            JsonNode completed = completeResult(peer.request(2, "tools/call",
                    params("name", "deploy", "arguments", Map.of("environment", "staging"), "requestState",
                            first.get("requestState").stringValue(), "inputResponses",
                            Map.of("confirm", Map.of("action", "accept", "content", Map.of("confirm", true))))));
            assertThat(completed.get("isError")).isNull();
            assertThat(completed.get("content").get(0).get("text").stringValue()).isEqualTo("deployed to staging");

            JsonNode secondFirst = peer.request(3, "tools/call", original).get("result");
            assertThat(secondFirst.get("resultType").stringValue()).isEqualTo("input_required");
            JsonNode tampered = peer.request(4, "tools/call",
                    params("name", "deploy", "arguments", Map.of("environment", "staging"), "requestState",
                            REQUEST_STATE + "-tampered", "inputResponses",
                            Map.of("confirm", Map.of("action", "accept", "content", Map.of("confirm", true)))));
            assertError(tampered, -32_602);
            assertThat(tampered.get("error").get("data").get("reason").stringValue()).isEqualTo("invalid_request_state");
        }
    }

    @Test
    void verifiesSubscriptionAckAndScopedListChange() throws Exception {
        try (OfficialPeer peer = OfficialPeer.start()) {
            completeResult(peer.request(1, "tools/list", enveloped()));

            peer.send("listen-tools", "subscriptions/listen", params("notifications", Map.of("toolsListChanged", true)));
            JsonNode acknowledged = peer.read();
            assertThat(acknowledged.get("method").stringValue()).isEqualTo("notifications/subscriptions/acknowledged");
            assertThat(acknowledged.get("params").get("_meta").get(SUBSCRIPTION_ID).stringValue()).isEqualTo(
                    "listen-tools");
            assertThat(acknowledged.get("params").get("notifications").get("toolsListChanged").booleanValue()).isTrue();

            peer.send(2, "tools/call", params("name", "mutate-catalog", "arguments", Map.of()));
            JsonNode callResponse = null;
            JsonNode change = null;
            for (int i = 0; i < 4 && (callResponse == null || change == null); i++) {
                JsonNode message = peer.read();
                JsonNode id = message.get("id");
                JsonNode method = message.get("method");
                if (id != null && id.isNumber() && id.intValue() == 2) {
                    callResponse = message;
                } else if (method != null && "notifications/tools/list_changed".equals(method.stringValue())) {
                    change = message;
                }
            }
            assertThat(callResponse).as("mutating Tool response").isNotNull();
            assertThat(change).as("subscription-scoped Tool list change").isNotNull();
            assertThat(change.get("params").get("_meta").get(SUBSCRIPTION_ID).stringValue()).isEqualTo("listen-tools");
            assertThat(completeResult(callResponse).get("content").get(0).get("text").stringValue()).isEqualTo(
                    "catalog mutated");

            peer.notification("notifications/cancelled", Map.of("requestId", "listen-tools"));
        }
    }

    private static Map<String, Object> enveloped() {
        return new LinkedHashMap<>(Map.of("_meta", envelope("longo-java-client", MODERN)));
    }

    private static Map<String, Object> params(Object... entries) {
        if (entries.length % 2 != 0) {
            throw new IllegalArgumentException("params require key/value pairs");
        }
        Map<String, Object> params = enveloped();
        for (int i = 0; i < entries.length; i += 2) {
            params.put(Objects.requireNonNull((String) entries[i]), entries[i + 1]);
        }
        return params;
    }

    private static Map<String, Object> envelope(String name, String version) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put(PROTOCOL_VERSION, version);
        envelope.put(CLIENT_INFO, Map.of("name", name, "version", "1.0.0"));
        envelope.put(CLIENT_CAPABILITIES, Map.of("elicitation", Map.of("form", Map.of()), "sampling", Map.of()));
        return envelope;
    }

    private static JsonNode completeResult(JsonNode response) {
        assertThat(response.get("error")).as("JSON-RPC error: %s", response).isNull();
        JsonNode result = response.get("result");
        assertThat(result).as("JSON-RPC result").isNotNull();
        assertThat(result.get("resultType").stringValue()).isEqualTo("complete");
        return result;
    }

    private static void assertError(JsonNode response, int code) {
        assertThat(response.get("result")).isNull();
        assertThat(response.get("error")).isNotNull();
        assertThat(response.get("error").get("code").intValue()).isEqualTo(code);
    }

    private static void assertCache(JsonNode result, long ttlMs, String scope) {
        assertThat(result.get("ttlMs").longValue()).isEqualTo(ttlMs);
        assertThat(result.get("cacheScope").stringValue()).isEqualTo(scope);
    }

    private static List<String> strings(JsonNode values, String field) {
        List<String> result = new ArrayList<>();
        for (JsonNode value : values) {
            JsonNode selected = field == null ? value : value.get(field);
            result.add(selected.stringValue());
        }
        return result;
    }

    private static final class OfficialPeer implements Closeable {
        private static final Duration READ_TIMEOUT = Duration.ofSeconds(8);
        private static final String EOF = "<official-peer-eof>";
        private final Process process;
        private final BufferedWriter input;
        private final LinkedBlockingQueue<String> output = new LinkedBlockingQueue<>();
        private final Deque<JsonNode> pending = new ArrayDeque<>();
        private final StringBuilder errors = new StringBuilder();
        private final List<String> sent = new ArrayList<>();
        private final Thread stdoutThread;
        private final Thread stderrThread;

        private OfficialPeer(Process process) {
            this.process = process;
            this.input = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
            stdoutThread = readerThread("mcp-official-peer-stdout", process.inputReader(StandardCharsets.UTF_8),
                    line -> {
                        try {
                            output.put(line);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }, () -> output.offer(EOF));
            stderrThread = readerThread("mcp-official-peer-stderr", process.errorReader(StandardCharsets.UTF_8),
                    line -> {
                        synchronized (errors) {
                            if (errors.length() < 16_384) {
                                errors.append(line).append('\n');
                            }
                        }
                    }, () -> {});
        }

        static OfficialPeer start() throws IOException {
            Path peerDirectory = Path.of("src", "test", "mcp-peer").toAbsolutePath().normalize();
            Path server = peerDirectory.resolve("server.mjs");
            if (!Files.isRegularFile(server)) {
                throw new IOException("MCP official peer fixture not found: " + server);
            }
            Process process = new ProcessBuilder("node", server.toString()).directory(peerDirectory.toFile()).start();
            return new OfficialPeer(process);
        }

        JsonNode request(Object id, String method, Map<String, Object> params) throws Exception {
            send(id, method, params);
            List<JsonNode> skipped = new ArrayList<>();
            try {
                for (; ; ) {
                    JsonNode message = readRaw();
                    if (idEquals(message.get("id"), id)) {
                        return message;
                    }
                    skipped.add(message);
                }
            } finally {
                pending.addAll(skipped);
            }
        }

        void send(Object id, String method, Map<String, Object> params) throws IOException {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("jsonrpc", "2.0");
            request.put("id", id);
            request.put("method", method);
            request.put("params", params);
            write(request);
        }

        void notification(String method, Map<String, Object> params) throws IOException {
            Map<String, Object> notification = new LinkedHashMap<>();
            notification.put("jsonrpc", "2.0");
            notification.put("method", method);
            notification.put("params", params);
            write(notification);
        }

        JsonNode read() throws Exception {
            return pending.isEmpty() ? readRaw() : pending.removeFirst();
        }

        String sentWire() {
            return String.join("\n", sent);
        }

        private void write(Map<String, Object> message) throws IOException {
            String line = JSON.writeValueAsString(message);
            sent.add(line);
            input.write(line);
            input.newLine();
            input.flush();
        }

        private JsonNode readRaw() throws Exception {
            String line = output.poll(READ_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            if (line == null || EOF.equals(line)) {
                throw new AssertionError(
                        "official MCP peer produced no protocol message; exit="
                        + (process.isAlive() ? "alive" : process.exitValue()) + "; stderr=" + errors());
            }
            return JSON.readTree(line);
        }

        private String errors() {
            synchronized (errors) {
                return errors.toString();
            }
        }

        @Override
        public void close() throws IOException {
            IOException failure = null;
            try {
                input.close();
            } catch (IOException cleanup) {
                failure = cleanup;
            }
            try {
                if (!await(process, 2)) {
                    process.destroy();
                    if (!await(process, 2)) {
                        process.destroyForcibly();
                        if (!await(process, 2)) {
                            throw new IOException("Official MCP peer did not stop after forced termination");
                        }
                    }
                }
            } catch (IOException cleanup) {
                failure = retain(failure, cleanup);
            }
            try {
                join(stdoutThread);
            } catch (IOException cleanup) {
                failure = retain(failure, cleanup);
            }
            try {
                join(stderrThread);
            } catch (IOException cleanup) {
                failure = retain(failure, cleanup);
            }
            if (failure != null) {
                throw failure;
            }
        }

        private static IOException retain(IOException original, IOException cleanup) {
            if (original == null) {
                return cleanup;
            }
            if (original != cleanup) {
                original.addSuppressed(cleanup);
            }
            return original;
        }

        private static boolean await(Process process, long seconds) {
            boolean interrupted = Thread.interrupted();
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
                while (process.isAlive()) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        return false;
                    }
                    try {
                        process.waitFor(remaining, TimeUnit.NANOSECONDS);
                    } catch (InterruptedException ignored) {
                        interrupted = true;
                    }
                }
                return true;
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        private static void join(Thread thread) throws IOException {
            boolean interrupted = Thread.interrupted();
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                while (thread.isAlive()) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        throw new IOException("Official MCP peer reader did not stop: " + thread.getName());
                    }
                    try {
                        TimeUnit.NANOSECONDS.timedJoin(thread, remaining);
                    } catch (InterruptedException ignored) {
                        interrupted = true;
                    }
                }
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        private static Thread readerThread(String name, BufferedReader reader,
                Consumer<String> consumer, Runnable onEof) {
            Thread thread = new Thread(() -> {
                try (reader) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        consumer.accept(line);
                    }
                } catch (IOException ignored) {
                    // Process teardown closes the streams. The process status and bounded stderr
                    // are reported by readRaw if the protocol channel ended unexpectedly.
                } finally {
                    onEof.run();
                }
            }, name);
            thread.setDaemon(true);
            thread.start();
            return thread;
        }

        private static boolean idEquals(JsonNode actual, Object expected) {
            if (actual == null) {
                return false;
            }
            if (expected instanceof Number number) {
                return actual.isNumber() && actual.longValue() == number.longValue();
            }
            return actual.isString() && Objects.equals(actual.stringValue(), expected);
        }
    }
}
