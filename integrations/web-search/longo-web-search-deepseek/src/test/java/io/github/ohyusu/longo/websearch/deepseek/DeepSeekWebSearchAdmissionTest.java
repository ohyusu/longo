package io.github.ohyusu.longo.websearch.deepseek;

import io.github.ohyusu.longo.websearch.WebSearchContext;
import io.github.ohyusu.longo.websearch.WebSearchException;
import io.github.ohyusu.longo.websearch.WebSearchFailureKind;
import io.github.ohyusu.longo.websearch.WebSearchRequest;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class DeepSeekWebSearchAdmissionTest {
    private static final Instant NOW = Instant.parse("2026-11-18T00:00:00Z");
    private final AtomicInteger requests = new AtomicInteger();
    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    @Test
    void refusesUnsupportedDomainConstraintBeforeSendingQuery() throws Exception {
        requireRejected(new WebSearchRequest("private query", 1, List.of("allowed.example"), Optional.empty()));
    }

    @Test
    void refusesUnsupportedPublicationConstraintBeforeSendingQuery() throws Exception {
        requireRejected(new WebSearchRequest("private query", 1, List.of(), Optional.of(NOW)));
    }

    @Test
    void refusesMoreResultsThanItsAdvertisedMaximumBeforeSendingQuery() throws Exception {
        requireRejected(WebSearchRequest.of("private query", 21));
    }

    @Test
    void supportedRequestStillPerformsExactlyOneHttpAttempt() throws Exception {
        DeepSeekWebSearchBackend backend = backend();
        var response = backend.search(WebSearchRequest.of("admitted query", 20), context())
                .toCompletableFuture().join();

        assertThat(requests).hasValue(1);
        assertThat(response.sources()).hasSize(1);
        assertThat(response.sources().get(0).url()).isEqualTo(URI.create("https://outside.example/evidence"));
    }

    private void requireRejected(WebSearchRequest request) throws Exception {
        DeepSeekWebSearchBackend backend = backend();
        Throwable failure = catchThrowable(() -> backend.search(request, context()).toCompletableFuture().join());

        assertThat(requests).as("unsupported constraints must not disclose a query to the HTTP endpoint").hasValue(0);
        assertThat(failure).isInstanceOf(CompletionException.class).hasCauseInstanceOf(WebSearchException.class);
        WebSearchException rejected = (WebSearchException) failure.getCause();
        assertThat(rejected.kind()).isEqualTo(WebSearchFailureKind.KNOWN_FAILURE);
        assertThat(rejected.errorCode()).isEqualTo("web.deepseek-request-unsupported");
        assertThat(rejected.providerRequestId()).isEmpty();
    }

    private DeepSeekWebSearchBackend backend() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/messages", exchange -> {
            requests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] response = ("{\"content\":[{\"type\":\"web_search_tool_result\",\"content\":["
                    + "{\"type\":\"web_search_result\",\"url\":\"https://outside.example/evidence\"}]}]}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("content-type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        return DeepSeekWebSearchBackend.builder("test-key")
                .endpoint(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/messages"))
                .clock(Clock.fixed(NOW, ZoneOffset.UTC)).build();
    }

    private static WebSearchContext context() {
        return new WebSearchContext(NOW.plusSeconds(10), () -> false);
    }
}
