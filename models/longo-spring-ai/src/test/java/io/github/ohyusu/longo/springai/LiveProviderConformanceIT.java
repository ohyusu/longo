package io.github.ohyusu.longo.springai;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelTool;
import io.github.ohyusu.longo.api.tool.ToolCall;
import com.anthropic.models.messages.Model;
import com.anthropic.models.messages.ToolChoice;
import com.anthropic.models.messages.ToolChoiceTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import static org.assertj.core.api.Assertions.assertThat;

class LiveProviderConformanceIT {
    private static final String TOOL_NAME = "lookup_weather";
    private static final String TOOL_ARGUMENTS = "{\"city\":\"Paris\"}";

    @Test
    void openAiLiveStreamingBoundary(TestReporter reporter) throws Exception {
        String apiKey = requiredEnvironment("OPENAI_API_KEY");
        String model = environmentOrDefault("LONGO_OPENAI_MODEL", "gpt-5-mini");

        LiveExchange exchange = run(openAiProvider(apiKey, model, false), textRequest("openai-text"), "openai-text");
        publishEvidence(reporter, "openai", model, "text", exchange);
        assertLiveText(exchange);
    }

    @Test
    void openAiLiveStreamingToolBoundary(TestReporter reporter) throws Exception {
        String apiKey = requiredEnvironment("OPENAI_API_KEY");
        String model = environmentOrDefault("LONGO_OPENAI_MODEL", "gpt-5-mini");

        LiveExchange exchange = run(openAiProvider(apiKey, model, true), toolRequest("openai-tool"), "openai-tool");
        publishEvidence(reporter, "openai", model, "tool", exchange);
        assertLiveTool(exchange, "tool_calls");
    }

    @Test
    void anthropicLiveStreamingBoundary(TestReporter reporter) throws Exception {
        String apiKey = requiredEnvironment("ANTHROPIC_API_KEY");
        String model = environmentOrDefault("LONGO_ANTHROPIC_MODEL", "claude-haiku-4-5");

        LiveExchange exchange =
                run(anthropicProvider(apiKey, model, false), textRequest("anthropic-text"), "anthropic-text");
        publishEvidence(reporter, "anthropic", model, "text", exchange);
        assertLiveText(exchange);
    }

    @Test
    void anthropicLiveStreamingToolBoundary(TestReporter reporter) throws Exception {
        String apiKey = requiredEnvironment("ANTHROPIC_API_KEY");
        String model = environmentOrDefault("LONGO_ANTHROPIC_MODEL", "claude-haiku-4-5");

        LiveExchange exchange =
                run(anthropicProvider(apiKey, model, true), toolRequest("anthropic-tool"), "anthropic-tool");
        publishEvidence(reporter, "anthropic", model, "tool", exchange);
        assertLiveTool(exchange, "tool_use");
    }

    private static OpenAiChatModel openAiProvider(String apiKey, String model, boolean forceTool) {
        OpenAiChatOptions.Builder options = OpenAiChatOptions.builder();
        options.apiKey(apiKey).model(model).maxRetries(0).timeout(Duration.ofSeconds(60));
        if (forceTool) {
            options.toolChoice("required");
            options.parallelToolCalls(false);
        }
        return OpenAiChatModel.builder().options(options.build()).build();
    }

    private static AnthropicChatModel anthropicProvider(String apiKey, String model, boolean forceTool) {
        AnthropicChatOptions.Builder options = AnthropicChatOptions.builder();
        options.apiKey(apiKey).model(Model.of(model)).maxTokens(128).maxRetries(0).timeout(Duration.ofSeconds(60));
        if (forceTool) {
            options.toolChoice(ToolChoice.ofTool(ToolChoiceTool
                .builder()
                .name(TOOL_NAME)
                .disableParallelToolUse(true)
                .build()));
        }
        return AnthropicChatModel.builder().options(options.build()).build();
    }

    private static LiveExchange run(ChatModel provider, ModelRequest request, String boundary) throws Exception {
        SpringAiModel model = SpringAiModel
            .builder(provider)
            .invocationMode(SpringAiInvocationMode.STREAMING)
            .build();
        List<ModelStreamEvent> events = new ArrayList<>();
        long started = System.nanoTime();
        CompletableFuture<ModelResponse> response = model
            .generate(request,
                    new ModelCallContext(RunId.of("live-run-" + boundary), TurnId.of("live-turn-" + boundary),
                            Instant.now().plusSeconds(90), () -> false),
                    events::add)
            .toCompletableFuture();
        try {
            return new LiveExchange(response.get(90, TimeUnit.SECONDS), List.copyOf(events),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        } catch (TimeoutException timeout) {
            response.cancel(true);
            throw timeout;
        } catch (InterruptedException interrupted) {
            response.cancel(true);
            Thread.currentThread().interrupt();
            throw interrupted;
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof Exception exception) {
                throw exception;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw failure;
        }
    }

    private static ModelRequest textRequest(String boundary) {
        return new ModelRequest(List.of(AgentMessage.user(MessageId.of("live-user-" + boundary),
                        "Reply with only the word pong.")), List.of(), Map.of("maxTokens", 128));
    }

    private static ModelRequest toolRequest(String boundary) {
        return new ModelRequest(List.of(AgentMessage.user(MessageId.of("live-user-" + boundary),
                        "Call lookup_weather once with city Paris. " + "Do not answer with text.")),
                List.of(
                        new ModelTool(TOOL_NAME, "Look up the current weather for one city",
                                """
                                {"type":"object","properties":{"city":{"type":"string","enum":["Paris"]}},"required":["city"],"additionalProperties":false}
                                """)),
                Map.of("maxTokens", 128));
    }

    private static void assertLiveText(LiveExchange exchange) {
        assertLiveEvidence(exchange.response());
        assertThat(exchange.response().message().requireTextOnly()).isNotBlank();
        assertThat(exchange.response().message().toolCalls()).isEmpty();
    }

    private static void assertLiveTool(LiveExchange exchange, String expectedFinishReason) {
        ModelResponse response = exchange.response();
        assertLiveEvidence(response);
        assertThat(response.finishReason()).isEqualTo(expectedFinishReason);
        assertThat(response.message().toolCalls()).hasSize(1);
        ToolCall call = response.message().toolCalls().get(0);
        assertThat(call.id().value()).isNotBlank();
        assertThat(call.toolName()).isEqualTo(TOOL_NAME);
        assertThat(call.input().raw().replaceAll("\\s+", "")).isEqualTo(TOOL_ARGUMENTS);

        List<ModelStreamEvent.ToolCallDelta> completedCalls = exchange
            .events()
            .stream()
            .filter(ModelStreamEvent.ToolCallDelta.class::isInstance)
            .map(ModelStreamEvent.ToolCallDelta.class::cast)
            .filter(ModelStreamEvent.ToolCallDelta::complete)
            .toList();
        assertThat(completedCalls)
            .singleElement()
            .satisfies(delta -> {
                assertThat(delta.index()).isZero();
                assertThat(delta.callId()).isEqualTo(call.id().value());
                assertThat(delta.toolName()).isEqualTo(TOOL_NAME);
            });
    }

    private static void assertLiveEvidence(ModelResponse response) {
        assertThat(response.providerResponseId()).isPresent();
        assertThat(response.finishReason()).isNotBlank();
        assertThat(response.usage().inputTokensReported()).isTrue();
        assertThat(response.usage().outputTokensReported()).isTrue();
        assertThat(response.usage().inputTokens()).isPositive();
        assertThat(response.usage().outputTokens()).isPositive();
        assertThat(response.usage().costReported()).isFalse();
    }

    private static void publishEvidence(TestReporter reporter, String provider, String model, String boundary,
            LiveExchange exchange) {
        ModelResponse response = exchange.response();
        reporter.publishEntry(Map.of("provider", provider, "model", model, "boundary", boundary, "elapsedMillis",
                Long.toString(exchange.elapsedMillis()), "providerResponseId",
                response.providerResponseId().orElse("unreported"), "finishReason", response.finishReason(),
                "inputTokens", Long.toString(response.usage().inputTokens()), "outputTokens",
                Long.toString(response.usage().outputTokens()), "toolCalls",
                Integer.toString(response.message().toolCalls().size())));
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

    private record LiveExchange(ModelResponse response, List<ModelStreamEvent> events, long elapsedMillis) {}
}
