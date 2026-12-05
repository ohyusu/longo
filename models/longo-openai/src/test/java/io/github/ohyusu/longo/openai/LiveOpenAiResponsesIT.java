package io.github.ohyusu.longo.openai;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelTool;
import com.openai.client.OpenAIClientAsync;
import com.openai.client.okhttp.OpenAIOkHttpClientAsync;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;

class LiveOpenAiResponsesIT {
    private static final String TOOL_NAME = "lookup_weather";

    @Test
    void nativeResponsesTextBoundary(TestReporter reporter) throws Exception {
        runLive(false, reporter);
    }

    @Test
    void nativeResponsesToolBoundary(TestReporter reporter) throws Exception {
        runLive(true, reporter);
    }

    private static void runLive(boolean requireTool, TestReporter reporter) throws Exception {
        String apiKey = requiredEnvironment("OPENAI_API_KEY");
        String providerModel = environmentOrDefault("LONGO_OPENAI_MODEL", "gpt-5-mini");
        boolean responseValidation =
                Boolean.parseBoolean(environmentOrDefault("LONGO_OPENAI_RESPONSE_VALIDATION", "true"));
        OpenAIOkHttpClientAsync.Builder clientBuilder = OpenAIOkHttpClientAsync
            .builder()
            .apiKey(apiKey)
            .maxRetries(0)
            .timeout(Duration.ofSeconds(60))
            .responseValidation(responseValidation);
        String baseUrl = System.getenv("OPENAI_BASE_URL");
        if (baseUrl != null && !baseUrl.isBlank()) {
            clientBuilder.baseUrl(baseUrl);
        }
        OpenAIClientAsync client = clientBuilder.build();
        try {
            boolean streaming = Boolean.parseBoolean(environmentOrDefault("LONGO_OPENAI_STREAMING", "true"));
            OpenAiResponsesModel model =
                    OpenAiResponsesModel.builder(client, providerModel).streaming(streaming).build();
            ModelRequest request = requireTool ? toolRequest() : textRequest();
            long started = System.nanoTime();
            CompletableFuture<ModelResponse> pending = model
                .generate(request, new ModelCallContext(RunId.of("live-openai-run"), TurnId.of("live-openai-turn"), Instant
                    .now()
                    .plusSeconds(90), () -> false), ignored -> {})
                .toCompletableFuture();
            ModelResponse response;
            try {
                response = pending.get(90, TimeUnit.SECONDS);
            } catch (Exception failure) {
                pending.cancel(true);
                throw failure;
            }

            assertThat(response.providerResponseId()).isPresent();
            assertThat(response.usage().inputTokensReported()).isTrue();
            assertThat(response.usage().outputTokensReported()).isTrue();
            if (requireTool) {
                assertThat(response.message().toolCalls())
                    .singleElement()
                    .satisfies(call -> {
                        assertThat(call.id().value()).isNotBlank();
                        assertThat(call.toolName()).isEqualTo(TOOL_NAME);
                        assertThat(call.input().raw().replaceAll("\\s+", "")).isEqualTo("{\"city\":\"Paris\"}");
                    });
                assertThat(response.message().providerContinuation()).isPresent();
            } else {
                assertThat(response.message().requireTextOnly()).isNotBlank();
                assertThat(response.message().toolCalls()).isEmpty();
            }
            reporter.publishEntry(Map.of("provider", "openai-native-responses", "model", providerModel, "boundary",
                    requireTool ? "tool" : "text", "elapsedMillis",
                    Long.toString(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)), "providerResponseId",
                    response.providerResponseId().orElse("unreported"), "inputTokens",
                    Long.toString(response.usage().inputTokens()), "outputTokens",
                    Long.toString(response.usage().outputTokens())));
        } finally {
            client.close();
        }
    }

    private static ModelRequest textRequest() {
        return new ModelRequest(List.of(AgentMessage.user(MessageId.of("live-openai-user-text"),
                        "Reply with only the word pong.")), List.of(), Map.of("maxTokens", 128));
    }

    private static ModelRequest toolRequest() {
        return new ModelRequest(List.of(AgentMessage.user(MessageId.of("live-openai-user-tool"),
                        "Call lookup_weather once with city Paris. " + "Do not answer with text.")),
                List.of(
                        new ModelTool(TOOL_NAME, "Look up the current weather for one city",
                                """
                                {"type":"object","properties":{"city":{"type":"string","enum":["Paris"]}},"required":["city"],"additionalProperties":false}
                                """)),
                Map.of("maxTokens", 128, "toolChoice", "required"));
    }

    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " is required for the live Provider gate");
        }
        return value;
    }

    private static String environmentOrDefault(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
