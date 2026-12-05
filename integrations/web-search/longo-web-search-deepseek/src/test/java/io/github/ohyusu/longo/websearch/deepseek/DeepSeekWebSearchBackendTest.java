package io.github.ohyusu.longo.websearch.deepseek;

import java.util.List;
import java.util.concurrent.TimeUnit;
import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import io.github.ohyusu.longo.websearch.WebSearchContext;
import io.github.ohyusu.longo.websearch.WebSearchException;
import io.github.ohyusu.longo.websearch.WebSearchExecutionMode;
import io.github.ohyusu.longo.websearch.WebSearchFailureKind;
import io.github.ohyusu.longo.websearch.WebSearchRequest;
import io.github.ohyusu.longo.websearch.WebSearchResponse;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.CookieManager;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

class DeepSeekWebSearchBackendTest {
    private static final Instant NOW = Instant.parse("2026-08-30T10:00:00Z");
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void httpSuccessWithTypedSearchErrorRemainsKnownFailure() {
        AtomicReference<String> code = new AtomicReference<>();
        server = server(exchange -> respond(exchange, 200,
                "{\"id\":\"search-error\",\"content\":[{\"type\":\"web_search_tool_result\",\"content\":"
                + "{\"type\":\"web_search_tool_result_error\",\"error_code\":\"" + code.get() + "\"}}]}"));
        DeepSeekWebSearchBackend backend = backend();
        for (String error : List.of("too_many_requests", "unavailable", "max_uses_exceeded")) {
            code.set(error);
            assertThatThrownBy(() -> backend
                .search(WebSearchRequest.of("query", 1), context(false))
                .toCompletableFuture()
                .join())
                .hasCauseInstanceOf(WebSearchException.class)
                .satisfies(failure -> {
                    WebSearchException cause = (WebSearchException) failure.getCause();
                    assertThat(cause.kind()).isEqualTo(WebSearchFailureKind.KNOWN_FAILURE);
                    assertThat(cause.errorCode()).isEqualTo("web.deepseek-" + error);
                    assertThat(cause.providerRequestId()).contains("search-error");
                });
        }
    }

    @Test
    void mapperDistinguishesEmptySuccessFromMalformedResult() {
        String prefix = "{\"content\":[{\"type\":\"web_search_tool_result\",\"content\":";
        WebSearchResponse empty = DeepSeekSearchResponseMapper.map((prefix + "[]}]}").getBytes(StandardCharsets.UTF_8),
                1, NOW, Optional.of("empty"));
        assertThat(empty.sources()).isEmpty();
        for (String malformed : List.of("null", "{}", "42", "[{}]")) {
            assertThatThrownBy(() -> DeepSeekSearchResponseMapper.map((prefix + malformed + "}]}")
                        .getBytes(StandardCharsets.UTF_8), 1, NOW, Optional.of("invalid")))
                .isInstanceOf(WebSearchException.class)
                .satisfies(failure -> assertThat(((WebSearchException) failure).kind())
                    .isEqualTo(WebSearchFailureKind.UNKNOWN));
        }
    }

    @Test
    void doesNotInventMeteredSearchRequestsFromUnmeteredResultBlocks() throws Exception {
        server = server(exchange -> respond(exchange, 200,
                "{\"content\":[{\"type\":\"web_search_tool_result\",\"content\":[]}]}"));

        WebSearchResponse response = backend()
            .search(WebSearchRequest.of("unmetered search", 1), context(false))
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);

        assertThat(response.sources()).isEmpty();
        response.usage().ifPresent(usage -> assertThat(usage.providerSearchRequests()).isEmpty());
    }

    @Test
    void performsOneNativeSearchAndPreservesUrlOnlySourcesAndUsage() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        AtomicReference<String> requestBody = new AtomicReference<>();
        server = server(exchange -> {
            requests.incrementAndGet();
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            assertThat(exchange.getRequestHeaders().getFirst("x-api-key")).isEqualTo("test-key");
            assertThat(exchange.getRequestHeaders().getFirst("Authorization")).isNull();
            respond(exchange, 200,
                    """
                    {"id":"provider-request-1","content":[
                      {"type":"text","citations":[
                        {"url":"https://a.example/doc","cited_text":"exact cited excerpt"}]},
                      {"type":"web_search_tool_result","content":[
                        {"type":"web_search_result","url":"https://a.example/doc","title":"Source A",
                         "page_age":"2026-08-30T09:00:00Z"},
                        {"type":"web_search_result","url":"https://b.example/url-only"}]}
                    ],"usage":{"input_tokens":21,"output_tokens":8,"cache_read_input_tokens":3}}
                    """);
        });
        DeepSeekWebSearchBackend backend = backend();

        WebSearchResponse response =
                backend.search(WebSearchRequest.of("latest source", 8), context(false)).toCompletableFuture().join();

        assertThat(requests).hasValue(1);
        JsonNode sent = JSON.readTree(requestBody.get());
        assertThat(sent.get("model").stringValue()).isEqualTo(DeepSeekWebSearchBackend.DEFAULT_MODEL);
        assertThat(sent.get("tools").get(0).get("max_uses").intValue()).isEqualTo(1);
        assertThat(sent.get("messages").get(0).toString()).contains("latest source");
        assertThat(response.executionMode()).isEqualTo(WebSearchExecutionMode.LIVE);
        assertThat(response.providerRequestId()).contains("provider-request-1");
        assertThat(response.sources()).hasSize(2);
        assertThat(response.sources().get(0).title()).contains("Source A");
        assertThat(response.sources().get(0).snippet()).contains("exact cited excerpt");
        assertThat(response.sources().get(0).publishedAt()).contains(Instant.parse("2026-08-30T09:00:00Z"));
        assertThat(response.sources().get(1).title()).isEmpty();
        assertThat(response.sources().get(1).snippet()).isEmpty();
        assertThat(response.usage()).hasValueSatisfying(usage -> {
            assertThat(usage.providerSearchRequests()).isEmpty();
            assertThat(usage.inputTokens()).hasValue(21);
            assertThat(usage.outputTokens()).hasValue(8);
            assertThat(usage.cacheReadTokens()).hasValue(3);
        });
    }

    @Test
    void capsSourcesToThePortableRequestWithoutASecondDispatch() {
        AtomicInteger requests = new AtomicInteger();
        server = server(exchange -> {
            requests.incrementAndGet();
            respond(exchange, 200,
                    """
                    {"id":"request-cap","content":[{"type":"web_search_tool_result","content":[
                      {"type":"web_search_result","url":"https://a.example"},
                      {"type":"web_search_result","url":"https://b.example"}]}]}
                    """);
        });

        WebSearchResponse response =
                backend().search(WebSearchRequest.of("bounded", 1), context(false)).toCompletableFuture().join();

        assertThat(requests).hasValue(1);
        assertThat(response.sources())
            .extracting(source -> source.url().toString())
            .containsExactly("https://a.example");
    }

    @Test
    void preservesUncertainOutcomeAndNeverRetriesAfterServerFailure() {
        AtomicInteger requests = new AtomicInteger();
        server = server(exchange -> {
            requests.incrementAndGet();
            respond(exchange, 503, "{\"error\":{\"message\":\"temporarily unavailable\"}}");
        });

        assertThatThrownBy(() -> backend()
            .search(WebSearchRequest.of("query", 5), context(false))
            .toCompletableFuture()
            .join())
            .isInstanceOf(CompletionException.class)
            .hasCauseInstanceOf(WebSearchException.class)
            .cause()
            .extracting(failure -> ((WebSearchException) failure).kind())
            .isEqualTo(WebSearchFailureKind.UNKNOWN);
        assertThat(requests).hasValue(1);
    }

    @Test
    void classifiesDefiniteCredentialRejectionAsKnownFailure() {
        server = server(exchange -> respond(exchange, 401, "{\"error\":{\"message\":\"invalid key\"}}"));

        Throwable thrown = catchThrowable(() -> backend()
            .search(WebSearchRequest.of("query", 5), context(false))
            .toCompletableFuture()
            .join());

        assertThat(thrown).isInstanceOf(CompletionException.class).hasCauseInstanceOf(WebSearchException.class);
        WebSearchException failure = (WebSearchException) thrown.getCause();
        assertThat(failure.kind()).isEqualTo(WebSearchFailureKind.KNOWN_FAILURE);
        assertThat(failure).hasMessage("DeepSeek search failed with HTTP 401");
    }

    @Test
    void httpFailuresDoNotPublishReflectedCredentialsOrPrivateQueries() {
        AtomicInteger status = new AtomicInteger(401);
        AtomicInteger requests = new AtomicInteger();
        server = server(exchange -> {
            requests.incrementAndGet();
            respond(exchange, status.get(),
                    "{\"id\":\"private-error-request\",\"error\":{\"message\":"
                    + "\"Authorization: Bearer sk-search-diagnostic-canary; private search query\"}}");
        });
        DeepSeekWebSearchBackend backend = backend();
        for (int code : List.of(401, 503)) {
            status.set(code);
            Throwable thrown = catchThrowable(() -> backend
                    .search(WebSearchRequest.of("private search query", 5), context(false))
                    .toCompletableFuture().join());
            assertThat(thrown).isInstanceOf(CompletionException.class).hasCauseInstanceOf(WebSearchException.class);
            WebSearchException failure = (WebSearchException) thrown.getCause();
            assertThat(failure.errorCode()).isEqualTo("web.deepseek-http-" + code);
            assertThat(failure.kind()).isEqualTo(code == 401
                    ? WebSearchFailureKind.KNOWN_FAILURE : WebSearchFailureKind.UNKNOWN);
            assertThat(failure.providerRequestId()).contains("private-error-request");
            assertThat(failure.getMessage()).isEqualTo("DeepSeek search failed with HTTP " + code)
                    .doesNotContain("sk-search-diagnostic-canary", "private search query", "Authorization");
        }
        assertThat(requests).hasValue(2);
    }

    @Test
    void rejectsCancellationBeforeQueryDisclosure() {
        AtomicInteger requests = new AtomicInteger();
        server = server(exchange -> {
            requests.incrementAndGet();
            respond(exchange, 200, "{}");
        });

        assertThatThrownBy(() -> backend().search(WebSearchRequest.of("private query", 5), context(true)))
            .isInstanceOf(AgentCancellationException.class);
        assertThat(requests).hasValue(0);
    }

    @Test
    void refusesBorrowedClientsThatCanForwardCredentialsAcrossRedirects() {
        HttpClient redirecting = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.ALWAYS).build();

        assertThatThrownBy(() -> DeepSeekWebSearchBackend.builder("test-key").client(redirecting).build())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("disable redirects");
    }

    @Test
    void refusesBorrowedClientsWithAmbientCookies() {
        HttpClient credentialed = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();

        assertThatThrownBy(() -> DeepSeekWebSearchBackend.builder("test-key").client(credentialed).build())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("ambient credentials");
    }

    @Test
    void rejectsDeclaredOversizedResponsesWithoutRetrying() {
        AtomicInteger requests = new AtomicInteger();
        server = server(exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(200, 4L * 1_024 * 1_024 + 1);
            exchange.close();
        });

        assertThatThrownBy(() -> backend()
            .search(WebSearchRequest.of("query", 5), context(false))
            .toCompletableFuture()
            .join())
            .isInstanceOf(CompletionException.class)
            .hasCauseInstanceOf(WebSearchException.class)
            .cause()
            .extracting(failure -> ((WebSearchException) failure).kind())
            .isEqualTo(WebSearchFailureKind.UNKNOWN);
        assertThat(requests).hasValue(1);
    }

    @Test
    void excludesCredentialsFromAdapterIdentity() {
        server = server(exchange -> respond(exchange, 200,
                "{\"content\":[{\"type\":\"web_search_tool_result\",\"content\":[]}]}"));
        URI endpoint = endpoint();

        assertThat(DeepSeekWebSearchBackend.builder("first-secret").endpoint(endpoint).build().identity())
            .isEqualTo(DeepSeekWebSearchBackend.builder("second-secret").endpoint(endpoint).build().identity());
        assertThat(DeepSeekWebSearchBackend
            .builder("first-secret")
            .endpoint(endpoint)
            .build()
            .identity()
            .toString())
            .doesNotContain("first-secret");
    }

    private DeepSeekWebSearchBackend backend() {
        return DeepSeekWebSearchBackend
            .builder("test-key")
            .endpoint(endpoint())
            .clock(Clock.fixed(NOW, ZoneOffset.UTC))
            .build();
    }

    private WebSearchContext context(boolean cancelled) {
        return new WebSearchContext(NOW.plusSeconds(10), () -> cancelled);
    }

    private URI endpoint() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/anthropic/v1/messages");
    }

    private static HttpServer server(ExchangeHandler handler) {
        try {
            HttpServer exact = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            exact.createContext("/anthropic/v1/messages", exchange -> handler.handle(exchange));
            exact.start();
            return exact;
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("content-type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @FunctionalInterface
    private interface ExchangeHandler {
        void handle(HttpExchange exchange) throws IOException;
    }
}
