package io.github.ohyusu.longo.openai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelUsage;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.openai.client.OpenAIClientAsync;
import com.openai.client.okhttp.OpenAIOkHttpClientAsync;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class OpenAiFailureEvidenceRegressionTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long WAIT_SECONDS = 5;

    @Test
    void accountedDispatchRejectsBorrowedTransportWithoutVerifiedContract() throws Exception {
        try (Fixture fixture = new Fixture(response("resp_unverified"))) {
            var logical = new ModelCallContext(RunId.of("run"), TurnId.of("turn"),
                    Instant.now().plusSeconds(5), () -> false);
            var request = new ModelRequest(List.of(AgentMessage.user(MessageId.of("user"), "Check")),
                    List.of(), Map.of());
            ExecutionException failure = assertThrows(ExecutionException.class, () -> fixture.model
                    .generate(request, logical.physicalAttempt(1, logical.deadline()), ignored -> {})
                    .toCompletableFuture().get(WAIT_SECONDS, TimeUnit.SECONDS));
            assertThat(failure.getCause()).isInstanceOfSatisfying(ModelExecutionException.class, cause -> {
                assertThat(cause.kind()).isEqualTo(ModelFailureKind.KNOWN_FAILURE);
                assertThat(cause.errorCode()).isEqualTo("OPENAI_SINGLE_ATTEMPT_UNVERIFIED");
            });
            assertThat(fixture.requests.get()).isZero();
        }
    }

    @Test
    void oversizedResponseIdentityCompletesUnknownWithoutInventingAnIdentityOrLosingUsage() throws Exception {
        ObjectNode response = response("resp_" + "x".repeat(508));
        try (Fixture fixture = new Fixture(response)) {
            ModelExecutionException failure = unknownFailure(fixture.generate());
            assertThat(failure.providerResponseId()).isEmpty();
            assertThat(failure.usage()).isEqualTo(ModelUsage.tokens(17, 3));
            assertThat(fixture.requests.get()).isEqualTo(1);
        }
    }

    @Test
    void unusableToolCallPreservesValidResponseIdentityAndReportedUsage() throws Exception {
        ObjectNode response = response("resp_usage");
        response.withArray("output").addObject()
                .put("id", "function-short")
                .put("type", "function_call")
                .put("status", "completed")
                .put("call_id", "")
                .put("name", "lookup")
                .put("arguments", "{}");
        try (Fixture fixture = new Fixture(response)) {
            ModelExecutionException failure = unknownFailure(fixture.generate());
            assertThat(failure.providerResponseId()).contains("resp_usage");
            assertThat(failure.usage()).isEqualTo(ModelUsage.tokens(17, 3));
            assertThat(fixture.requests.get()).isEqualTo(1);
        }
    }

    @Test
    void failedResponseKeepsItsKnownOutcomeAndUsageWithoutPublishingProviderErrorText() throws Exception {
        ObjectNode response = response("resp_private_failure");
        response.put("status", "failed");
        response.putObject("error").put("code", "server_error")
                .put("message", "sk-provider-diagnostic-canary private request body ".repeat(100));
        try (Fixture fixture = new Fixture(response)) {
            ExecutionException failed = assertThrows(ExecutionException.class,
                    () -> fixture.generate().get(WAIT_SECONDS, TimeUnit.SECONDS));
            assertThat(failed.getCause()).isInstanceOf(ModelExecutionException.class);
            ModelExecutionException failure = (ModelExecutionException) failed.getCause();
            assertThat(failure.kind()).isEqualTo(ModelFailureKind.KNOWN_FAILURE);
            assertThat(failure.errorCode()).isEqualTo("OPENAI_RESPONSE_FAILED");
            assertThat(failure.providerResponseId()).contains("resp_private_failure");
            assertThat(failure.usage()).isEqualTo(ModelUsage.tokens(17, 3));
            assertThat(failure.getMessage()).doesNotContain("sk-provider-diagnostic-canary", "private request body");
            assertThat(fixture.requests.get()).isEqualTo(1);
        }
    }

    private static ModelExecutionException unknownFailure(CompletableFuture<ModelResponse> result) {
        ExecutionException failed =
                assertThrows(ExecutionException.class, () -> result.get(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(failed.getCause()).isInstanceOf(ModelExecutionException.class);
        ModelExecutionException failure = (ModelExecutionException) failed.getCause();
        assertThat(failure.kind()).isEqualTo(ModelFailureKind.UNKNOWN);
        assertThat(failure.errorCode()).isEqualTo("OPENAI_INVALID_RESPONSE");
        return failure;
    }

    private static ObjectNode response(String responseId) {
        ObjectNode response = JSON.createObjectNode();
        response.put("id", responseId);
        response.put("object", "response");
        response.put("created_at", 1);
        response.put("status", "completed");
        response.put("model", "gpt-native");
        response.put("parallel_tool_calls", false);
        response.putArray("tools");
        ObjectNode message = response.putArray("output").addObject();
        // Keep this identity valid and short so only the response identity is under test.
        message.put("id", "message-short");
        message.put("type", "message");
        message.put("status", "completed");
        message.put("role", "assistant");
        ObjectNode content = message.putArray("content").addObject();
        content.put("type", "output_text");
        content.put("text", "observed answer");
        content.putArray("annotations");
        content.putArray("logprobs");
        ObjectNode usage = response.putObject("usage");
        usage.put("input_tokens", 17);
        usage.putObject("input_tokens_details").put("cached_tokens", 0);
        usage.put("output_tokens", 3);
        usage.putObject("output_tokens_details").put("reasoning_tokens", 0);
        usage.put("total_tokens", 20);
        return response;
    }

    private static final class Fixture implements AutoCloseable {
        private final HttpServer server;
        private final ExecutorService executor;
        private final OpenAIClientAsync client;
        private final OpenAiResponsesModel model;
        private final byte[] response;
        private final AtomicInteger requests = new AtomicInteger();
        private final List<CompletableFuture<ModelResponse>> results = new ArrayList<>();

        private Fixture(ObjectNode body) throws IOException {
            response = JSON.writeValueAsBytes(body);
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            executor = Executors.newSingleThreadExecutor();
            OpenAIClientAsync created = null;
            try {
                server.setExecutor(executor);
                server.createContext("/v1/responses", this::respond);
                created = OpenAIOkHttpClientAsync.builder()
                        .apiKey("non-secret-test-key")
                        .baseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1")
                        .maxRetries(0)
                        .timeout(Duration.ofSeconds(WAIT_SECONDS))
                        .build();
                server.start();
            } catch (RuntimeException | Error failure) {
                try {
                    if (created != null) {
                        created.close();
                    }
                } finally {
                    server.stop(0);
                    executor.shutdownNow();
                }
                throw failure;
            }
            client = created;
            model = OpenAiResponsesModel.builder(client, "gpt-native").build();
        }

        private CompletableFuture<ModelResponse> generate() {
            ModelRequest request = new ModelRequest(
                    List.of(AgentMessage.user(MessageId.of("failure-evidence-user"), "reply")), List.of(), Map.of());
            ModelCallContext context = new ModelCallContext(RunId.of("failure-evidence-run"),
                    TurnId.of("failure-evidence-turn"), Instant.now().plusSeconds(10), () -> false);
            CompletableFuture<ModelResponse> result =
                    model.generate(request, context, ignored -> {}).toCompletableFuture();
            results.add(result);
            return result;
        }

        private void respond(HttpExchange exchange) throws IOException {
            try {
                requests.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(response);
                }
            } finally {
                exchange.close();
            }
        }

        @Override
        public void close() throws InterruptedException {
            try {
                results.forEach(result -> result.cancel(true));
                client.close();
            } finally {
                server.stop(0);
                executor.shutdownNow();
                assertThat(executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS))
                        .as("loopback HTTP executor terminated")
                        .isTrue();
            }
        }
    }
}
