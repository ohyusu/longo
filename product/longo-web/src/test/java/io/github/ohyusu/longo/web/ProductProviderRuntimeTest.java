package io.github.ohyusu.longo.web;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.JsonOutputSchema;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelTool;
import io.github.ohyusu.longo.producthost.provider.ProductProviderConfiguration;
import io.github.ohyusu.longo.producthost.provider.ProductProviderFactory;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Both real SDKs execute on the exact single Desktop dependency graph; no paid Provider.
 */
@EnabledIfSystemProperty(named = "longo.test.productProviders", matches = "true")
class ProductProviderRuntimeTest {
    private static final String SCHEMA = """
            {"type":"object","properties":{"ok":{"type":"boolean"}},"required":["ok"],"additionalProperties":false}
            """
        .strip();
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void bothPacksLoadTogetherWithoutDuplicateFactories() {
        assertThat(ServiceLoader.load(ProductProviderFactory.class))
            .extracting(ProductProviderFactory::providerId)
            .containsExactlyInAnyOrder("openai", "zhipu");
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai", "zhipu"})
    void streamsTextOnTheCombinedClasspath(String provider) throws Exception {
        Set<Thread> existing = Thread.getAllStackTraces().keySet();
        try (Endpoint endpoint = new Endpoint(provider, textEvents(provider, "hello"))) {
            List<ModelStreamEvent> events = new ArrayList<>();
            ModelResponse result =
                    generate(provider, endpoint, new ModelRequest(messages(), List.of(), Map.of()), events);
            assertThat(result.message().requireTextOnly()).isEqualTo("hello");
            assertThat(events).anyMatch(event -> event instanceof ModelStreamEvent.OutputTextDelta);
            assertThat(JSON.readTree(endpoint.request()).path("stream").asBoolean()).isTrue();
        }
        // A successful response does not prove resource settlement. SDK stream
        // workers must not outlive their Product-owned model handle.
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (!existing.contains(thread) && !thread.isDaemon()
                    && thread.getName().startsWith("openai-stream-handler-thread-")) {
                thread.join(2_000);
                assertThat(thread.isAlive()).as("closed Provider stream worker %s", thread.getName()).isFalse();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai", "zhipu"})
    void explicitToolSchemasAndCallsRemainOwnedByCompileFlow(String provider) throws Exception {
        try (Endpoint endpoint = new Endpoint(provider, toolEvents(provider))) {
            ModelResponse result = generate(provider, endpoint,
                    new ModelRequest(messages(), List.of(new ModelTool("check", "Check", SCHEMA)), Map.of()),
                    new ArrayList<>());
            assertThat(result.message().toolCalls())
                .singleElement()
                .satisfies(call -> {
                    assertThat(call.toolName()).isEqualTo("check");
                    assertThat(call.input().raw()).isEqualTo("{\"ok\":true}");
                });
            var tool = JSON.readTree(endpoint.request()).path("tools").get(0);
            var parameters =
                    provider.equals("openai") ? tool.path("parameters") : tool.path("function").path("parameters");
            assertThat(parameters).isEqualTo(JSON.readTree(SCHEMA));
            assertThat(endpoint.requests).isEmpty();
        }
    }

    @Test
    void zhipuPreservesTerminalCacheEvidenceThroughItsProductHandle() throws Exception {
        String terminal = JSON.writeValueAsString(Map.of("id", "chat", "object", "chat.completion.chunk", "created", 1,
                "model", "fixture-model", "choices", List.of(), "usage",
                Map.of("prompt_tokens", 100, "completion_tokens", 10, "total_tokens", 110, "prompt_tokens_details",
                        Map.of("cached_tokens", 40))));
        String events =
                textEvents("zhipu", "hello").replace("data: [DONE]\n\n", "data: " + terminal + "\n\ndata: [DONE]\n\n");
        try (Endpoint endpoint = new Endpoint("zhipu", events)) {
            var result =
                    generate("zhipu", endpoint, new ModelRequest(messages(), List.of(), Map.of()), new ArrayList<>());
            assertThat(result.metadata()).containsEntry("spring-ai.cache_read_input_tokens", "40");
            var factory = ServiceLoader
                .load(ProductProviderFactory.class)
                .stream()
                .map(ServiceLoader.Provider::get)
                .filter(value -> value.providerId().equals("zhipu"))
                .findFirst()
                .orElseThrow();
            try (var handle = factory.create(
                    new ProductProviderConfiguration("fixture-model", "non-secret-fixture", Optional.of(endpoint.uri()),
                            Duration.ofSeconds(10), 512))) {
                var usage = handle.usageNormalizer().normalize(result);
                assertThat(usage.inputTokens()).isEqualTo(100);
                assertThat(usage.outputTokens()).isEqualTo(10);
                assertThat(usage.cacheReadInputTokens()).isEqualTo(40);
                assertThat(usage.cacheReadInputTokensReported()).isTrue();
                assertThat(usage.cacheWriteInputTokensReported()).isFalse();
                assertThat(result.usage().costReported()).isFalse();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai", "zhipu"})
    void explicitStructuredOutputDoesNotRequireSdkClassReflection(String provider) throws Exception {
        try (Endpoint endpoint = new Endpoint(provider, textEvents(provider, "{\"ok\":true}"))) {
            ModelResponse result = generate(provider, endpoint,
                    new ModelRequest(messages(), List.of(), Map.of(), Optional.of(JsonOutputSchema.of("result", SCHEMA))),
                    new ArrayList<>());
            assertThat(result.message().requireTextOnly()).isEqualTo("{\"ok\":true}");
            var body = JSON.readTree(endpoint.request());
            var format = provider.equals("openai") ? body.path("text").path("format") : body.path("response_format");
            assertThat(format.path("type").asText()).isEqualTo("json_schema");
            var schema = provider.equals("openai") ? format.path("schema") : format.path("json_schema").path("schema");
            assertThat(schema).isEqualTo(JSON.readTree(SCHEMA));
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "openai,302", "openai,307", "openai,503", "zhipu,302", "zhipu,307", "zhipu,503"
    })
    void accountedDispatchNeverFollowsOrReplaysProviderRequest(String provider, int status) throws Exception {
        try (Endpoint endpoint = new Endpoint(provider, "{}", status)) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> generate(provider, endpoint,
                    new ModelRequest(messages(), List.of(), Map.of()), new ArrayList<>()))
                    .hasCauseInstanceOf(io.github.ohyusu.longo.api.model.ModelExecutionException.class);
            assertThat(endpoint.request()).isNotBlank();
            assertThat(endpoint.requests).isEmpty();
            assertThat(endpoint.followups.get()).isZero();
        }
    }

    private static ModelResponse generate(String provider, Endpoint endpoint, ModelRequest request,
            List<ModelStreamEvent> events) throws Exception {
        ProductProviderFactory factory = ServiceLoader
            .load(ProductProviderFactory.class)
            .stream()
            .map(ServiceLoader.Provider::get)
            .filter(value -> value.providerId().equals(provider))
            .findFirst()
            .orElseThrow();
        try (var handle = factory.create(
                new ProductProviderConfiguration("fixture-model", "non-secret-fixture", Optional.of(endpoint.uri()),
                        Duration.ofSeconds(10), 512))) {
            return handle
                .model()
                .generate(request,
                        accountedContext(),
                        events::add)
                .toCompletableFuture()
                .get(15, TimeUnit.SECONDS);
        }
    }

    private static ModelCallContext accountedContext() {
        var logical = new ModelCallContext(RunId.of("run"), TurnId.of("turn"), Instant.now().plusSeconds(10), () -> false);
        return logical.physicalAttempt(1, logical.deadline());
    }

    private static List<AgentMessage> messages() {
        return List.of(AgentMessage.user(MessageId.of("user"), "Check the project"));
    }

    private static String textEvents(String provider, String text) {
        String quoted = JSON.writeValueAsString(text);
        if (provider.equals("openai")) {
            return "data: {\"type\":\"response.output_text.delta\",\"item_id\":\"message\",\"content_index\":0,\"output_index\":0,\"sequence_number\":1,\"delta\":"
                    + quoted + "}\n\n"
                    + "data: {\"type\":\"response.completed\",\"sequence_number\":2,\"response\":{\"id\":\"resp\",\"object\":\"response\",\"created_at\":1,\"status\":\"completed\",\"model\":\"fixture-model\",\"output\":[{\"id\":\"message\",\"type\":\"message\",\"role\":\"assistant\",\"status\":\"completed\",\"content\":[{\"type\":\"output_text\",\"text\":"
                    + quoted
                    + ",\"annotations\":[]}]}],\"parallel_tool_calls\":false,\"tools\":[]}}\n\ndata: [DONE]\n\n";
        }
        return "data: {\"id\":\"chat\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"fixture-model\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":"
                + quoted + "},\"finish_reason\":null}]}\n\n"
                + "data: {\"id\":\"chat\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"fixture-model\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";
    }

    private static String toolEvents(String provider) {
        if (provider.equals("openai")) {
            return "data: {\"type\":\"response.completed\",\"sequence_number\":1,\"response\":{"
                    + "\"id\":\"resp\",\"object\":\"response\",\"created_at\":1,"
                    + "\"status\":\"completed\",\"model\":\"fixture-model\",\"output\":["
                    + "{\"id\":\"function\",\"type\":\"function_call\",\"status\":\"completed\","
                    + "\"arguments\":\"{\\\"ok\\\":true}\",\"call_id\":\"call\",\"name\":\"check\"}],"
                    + "\"parallel_tool_calls\":false,\"tools\":[]}}\n\ndata: [DONE]\n\n";
        }
        return "data: {\"id\":\"chat\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"fixture-model\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"tool_calls\":[{\"index\":0,\"id\":\"call\",\"type\":\"function\",\"function\":{\"name\":\"check\",\"arguments\":\"{\\\"ok\\\":true}\"}}]},\"finish_reason\":null}]}\n\n"
                + "data: {\"id\":\"chat\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"fixture-model\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n";
    }

    private static final class Endpoint implements AutoCloseable {
        private final HttpServer server;
        private final LinkedBlockingQueue<String> requests = new LinkedBlockingQueue<>();
        private final java.util.concurrent.atomic.AtomicInteger followups = new java.util.concurrent.atomic.AtomicInteger();

        private Endpoint(String provider, String response) throws Exception {
            this(provider, response, 200);
        }

        private Endpoint(String provider, String response, int status) throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            String path = provider.equals("openai") ? "/v1/responses" : "/v1/chat/completions";
            server.createContext(path, exchange -> {
                try (exchange) {
                    if (!exchange.getRequestURI().getPath().equals(path) || !exchange
                        .getRequestMethod()
                        .equals("POST")) {
                        exchange.sendResponseHeaders(400, -1);
                        return;
                    }
                    requests.add(new String(exchange.getRequestBody().readNBytes(64_000), StandardCharsets.UTF_8));
                    byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", status == 200 ? "text/event-stream" : "application/json");
                    if (status != 200) {
                        exchange.getResponseHeaders().set("Location", "/other");
                        exchange.getResponseHeaders().set("Retry-After", "0");
                    }
                    exchange.sendResponseHeaders(status, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            server.createContext("/other", exchange -> {
                try (exchange) {
                    followups.incrementAndGet();
                    exchange.sendResponseHeaders(400, -1);
                }
            });
            server.start();
        }

        private URI uri() {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
        }

        private String request() throws Exception {
            String value = requests.poll(5, TimeUnit.SECONDS);
            assertThat(value).isNotNull();
            return value;
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
