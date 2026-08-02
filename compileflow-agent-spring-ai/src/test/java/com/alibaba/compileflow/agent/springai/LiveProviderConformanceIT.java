package com.alibaba.compileflow.agent.springai;

import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.TurnId;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.model.ModelCallContext;
import com.alibaba.compileflow.agent.api.model.ModelRequest;
import com.alibaba.compileflow.agent.api.model.ModelResponse;
import com.anthropic.models.messages.Model;
import org.junit.jupiter.api.Test;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;

class LiveProviderConformanceIT {

    @Test
    void openAiLiveStreamingBoundary() throws Exception {
        String apiKey = requiredEnvironment("OPENAI_API_KEY");
        String model = environmentOrDefault(
                "COMPILEFLOW_OPENAI_MODEL", "gpt-5-mini");
        OpenAiChatModel provider = OpenAiChatModel.builder()
                .options(OpenAiChatOptions.builder()
                        .apiKey(apiKey)
                        .model(model)
                        .maxRetries(0)
                        .timeout(Duration.ofSeconds(60))
                        .build())
                .build();

        assertLiveResponse(run(provider));
    }

    @Test
    void anthropicLiveStreamingBoundary() throws Exception {
        String apiKey = requiredEnvironment("ANTHROPIC_API_KEY");
        String model = environmentOrDefault(
                "COMPILEFLOW_ANTHROPIC_MODEL", "claude-haiku-4-5");
        AnthropicChatModel provider = AnthropicChatModel.builder()
                .options(AnthropicChatOptions.builder()
                        .apiKey(apiKey)
                        .model(Model.of(model))
                        .maxTokens(64)
                        .maxRetries(0)
                        .timeout(Duration.ofSeconds(60))
                        .build())
                .build();

        assertLiveResponse(run(provider));
    }

    private static ModelResponse run(
            org.springframework.ai.chat.model.ChatModel provider)
            throws Exception {
        SpringAiModel model = SpringAiModel.builder(provider)
                .invocationMode(SpringAiInvocationMode.STREAMING)
                .build();
        CompletableFuture<ModelResponse> response = model.generate(
                        new ModelRequest(
                                List.of(AgentMessage.user(
                                        MessageId.of("live-user-1"),
                                        "Reply with only the word pong.")),
                                List.of(),
                                Map.of(
                                        "temperature", 0.0,
                                        "maxTokens", 64)),
                        new ModelCallContext(
                                RunId.of("live-run-1"),
                                TurnId.of("live-turn-1"),
                                Instant.now(),
                                () -> false),
                        ignored -> {
                        })
                .toCompletableFuture();
        try {
            return response.get(90, TimeUnit.SECONDS);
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

    private static void assertLiveResponse(ModelResponse response) {
        assertThat(response.providerResponseId()).isPresent();
        assertThat(response.finishReason()).isNotBlank();
        assertThat(response.message().text()).isNotBlank();
        assertThat(response.usage().inputTokensReported()).isTrue();
        assertThat(response.usage().outputTokensReported()).isTrue();
        assertThat(response.usage().inputTokens()).isPositive();
        assertThat(response.usage().outputTokens()).isPositive();
        assertThat(response.usage().costReported()).isFalse();
    }

    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(
                    name + " is required for the live Provider gate");
        }
        return value;
    }

    private static String environmentOrDefault(
            String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
