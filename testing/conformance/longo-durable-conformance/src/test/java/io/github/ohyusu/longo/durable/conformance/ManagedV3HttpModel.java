package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Actual loopback HTTP model adapter; both Releases use these exact implementation bytes. Test-only wire.
 */
final class ManagedV3HttpModel implements AgentModel {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final URI endpoint;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    ManagedV3HttpModel(URI endpoint) {
        this.endpoint = Objects.requireNonNull(endpoint);
    }

    public String id() {
        return "managed-v2-test-model";
    }

    public ModelCapabilities capabilities() {
        return ModelCapabilities.toolCallingModel();
    }

    public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
            Consumer<ModelStreamEvent> sink) {
        try {
            int latest = -1;
            for (int i = 0; i < request.messages().size(); i++) {
                if (request.messages().get(i).role() == MessageRole.USER) {
                    latest = i;
                }
            }
            if (latest < 0) {
                throw new AssertionError("Original user input missing");
            }
            var content = request.messages().get(latest).content();
            if (content.size() != 1 || !(content.get(0) instanceof MessageContent.Text text)) {
                throw new AssertionError("This fixture requires one original text input");
            }
            Map<ToolCallId, ToolCall> calls = new HashMap<>();
            List<Map<String, String>> observations = new ArrayList<>();
            for (int i = latest + 1; i < request.messages().size(); i++) {
                AgentMessage message = request.messages().get(i);
                for (ToolCall call : message.toolCalls()) {
                    if (calls.putIfAbsent(call.id(), call) != null) {
                        throw new AssertionError("Duplicate original call");
                    }
                }
                if (message.role() != MessageRole.TOOL) {
                    continue;
                }
                ToolCall source = calls.get(message.inResponseTo().orElseThrow());
                var fact = message.toolResult().orElseThrow();
                if (source == null || !source.toolName().equals(fact.toolName())
                        || fact.outcome() != ToolResult.Outcome.SUCCEEDED) {
                    throw new AssertionError("Endpoint input must preserve a correlated successful Tool observation");
                }
                observations.add(Map.of("tool", source.toolName(), "callId", source.id().value(), "payload",
                        message
                            .toolResultPayload()
                            .orElseThrow()
                            .structuredJson()
                            .orElseGet(() -> message.toolResultPayload().orElseThrow().requireTextOnly())));
            }
            byte[] payload = JSON.writeValueAsBytes(Map.of("user", text.value(), "turn", context.turnId().value(),
                    "observations", observations));
            return http
                .sendAsync(HttpRequest
                            .newBuilder(endpoint)
                            .timeout(Duration.ofSeconds(10))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                            .build(), HttpResponse.BodyHandlers.ofByteArray())
                .thenApply(response -> decode(response, context));
        } catch (Exception failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    private static ModelResponse decode(HttpResponse<byte[]> response, ModelCallContext context) {
        if (response.statusCode() != 200 || response.body().length > 65536) {
            throw new AssertionError("Actual model endpoint failed");
        }
        JsonNode value = JSON.readTree(response.body());
        if (value.path("kind").asText().equals("FINAL")) {
            return ModelResponse.completed(AgentMessage.assistant(MessageId.of("answer-" + context.turnId().value()),
                    value.path("text").asText(), List.of()));
        }
        if (!value.path("kind").asText().equals("TOOL")) {
            throw new AssertionError("Unknown test model result");
        }
        String name = value.path("name").asText();
        if (!Set.of(ManagedV2Fixture.READ_TOOL, "refund").contains(name)) {
            throw new AssertionError("Unexpected model tool");
        }
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                        "proposal-" + name + "-" + context.turnId().value()), "",
                List.of(
                        new ToolCall(ToolCallId.of(name + "-" + context.turnId().value()), name,
                                value.path("input").asText()))));
    }

    static String implementationDigest() throws Exception {
        try (var in = ManagedV3HttpModel.class.getResourceAsStream("ManagedV3HttpModel.class")) {
            if (in == null) {
                throw new IllegalStateException("Missing actual HTTP adapter bytes");
            }
            return EvidenceDigests.sha256(in.readAllBytes());
        }
    }

    /**
     * The parent owns these servers, so counters survive the killed worker JVM.
     */
    static final class Endpoint implements AutoCloseable {
        private final HttpServer server;
        private final ExecutorService workers = Executors.newFixedThreadPool(2);
        private final String version;
        final AtomicInteger requests = new AtomicInteger();
        final Queue<String> observedRequests = new ConcurrentLinkedQueue<>();
        final Queue<String> failures = new ConcurrentLinkedQueue<>();

        Endpoint(String version) throws Exception {
            this.version = version;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
            server.setExecutor(workers);
            server.createContext("/model", exchange -> {
                try (exchange) {
                    if (!exchange.getRequestMethod().equals("POST")) {
                        throw new IllegalArgumentException("POST required");
                    }
                    byte[] bytes = exchange.getRequestBody().readNBytes(65537);
                    if (bytes.length > 65536) {
                        throw new IllegalArgumentException("Test request too large");
                    }
                    JsonNode input = JSON.readTree(bytes);
                    requests.incrementAndGet();
                    observedRequests.add(new String(bytes, StandardCharsets.UTF_8));
                    byte[] output = JSON.writeValueAsBytes(answer(input));
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, output.length);
                    exchange.getResponseBody().write(output);
                } catch (Throwable failure) {
                    failures.add(failure.getClass().getName() + ":" + failure.getMessage());
                }
            });
            server.start();
        }

        URI uri() {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/model");
        }

        private Map<String, String> answer(JsonNode input) throws Exception {
            String observed = null;
            for (JsonNode fact : input.path("observations")) {
                String name = fact.path("tool").asText();
                if (name.equals("refund")) {
                    return Map.of("kind", "FINAL", "text", version + ":" + fact.path("payload").asText());
                }
                if (!name.equals(ManagedV2Fixture.READ_TOOL) || observed != null) {
                    throw new IllegalArgumentException("Unexpected actual Tool observation");
                }
                observed = fact.path("payload").asText();
            }
            if (observed == null) {
                return Map.of("kind", "TOOL", "name", ManagedV2Fixture.READ_TOOL, "input",
                        JSON.writeValueAsString(Map.of("orderId", "order")));
            }
            if (input.path("user").asText().equals(ManagedV2Fixture.READ_ONLY_INPUT)) {
                return Map.of("kind", "FINAL", "text", version + ":" + observed);
            }
            JsonNode order = JSON.readTree(observed);
            if (!order.path("orderId").asText().equals("order") || !order.path("currency").asText().equals("CNY")) {
                throw new IllegalArgumentException("Wrong original order");
            }
            long version = Long.parseLong(order.path("version").asText());
            if (Long.parseLong(order.path("refundableMinor").asText()) < 100) {
                throw new IllegalArgumentException("Insufficient original balance");
            }
            return Map.of("kind", "TOOL", "name", "refund", "input",
                    JSON.writeValueAsString(Map.of("orderId", "order", "amountMinor", "100", "currency", "CNY",
                            "expectedOrderVersion", Long.toString(version))));
        }

        public void close() {
            server.stop(0);
            workers.shutdownNow();
        }
    }
}
