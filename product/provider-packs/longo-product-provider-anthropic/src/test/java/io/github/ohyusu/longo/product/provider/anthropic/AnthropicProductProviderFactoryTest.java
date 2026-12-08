package io.github.ohyusu.longo.product.provider.anthropic;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.producthost.provider.ProductModelHandle;
import io.github.ohyusu.longo.producthost.provider.ProductModelCapabilityProfile;
import io.github.ohyusu.longo.producthost.provider.ProductProviderConfiguration;
import io.github.ohyusu.longo.producthost.provider.ProductProviderFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.SocketPolicy;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AnthropicProductProviderFactoryTest {
    @Test
    void servicePackSuppliesOnlyTheSpringAnthropicBridge() {
        assertThat(ServiceLoader.load(ProductProviderFactory.class))
            .extracting(ProductProviderFactory::providerId)
            .containsExactly("anthropic");
    }

    @Test
    void createsStableOptionalProviderModelIdentity() {
        ProductProviderConfiguration configuration = new ProductProviderConfiguration("claude-product", "secret",
                Optional.empty(), Duration.ofSeconds(10), 1_024);

        try (ProductModelHandle anthropicModel = new AnthropicProductProviderFactory().create(configuration)) {
            assertThat(anthropicModel.model().id()).isEqualTo("anthropic:claude-product");
            assertThat(anthropicModel.capabilityProfile().contextWindowTokens()).isZero();
            assertThat(anthropicModel.capabilityProfile().promptCacheMode())
                .isEqualTo(ProductModelCapabilityProfile.PromptCacheMode.NONE);
            ModelResponse response = new ModelResponse(AgentMessage.assistant(MessageId.of("assistant"), "done",
                            List.of()), Optional.of("message"), ModelResponseStatus.COMPLETE, "end_turn",
                    ModelUsage.tokens(100, 10),
                    Map.of("spring-ai.cache_read_input_tokens", "50", "spring-ai.cache_write_input_tokens", "20"));
            assertThat(anthropicModel.usageNormalizer().normalize(response)).satisfies(usage -> {
                assertThat(usage.inputTokens()).isEqualTo(100);
                assertThat(usage.cacheReadInputTokens()).isEqualTo(50);
                assertThat(usage.cacheWriteInputTokens()).isEqualTo(20);
                assertThat(usage.cacheReadInputTokensReported()).isTrue();
            });
        }
    }

    @Test
    void preservesUnknownCacheBucketsWhenProviderOmitsUsageFields() {
        ProductProviderConfiguration configuration = new ProductProviderConfiguration("claude-product", "secret",
                Optional.empty(), Duration.ofSeconds(10), 1_024);

        try (ProductModelHandle anthropicModel = new AnthropicProductProviderFactory().create(configuration)) {
            ModelResponse response = new ModelResponse(AgentMessage.assistant(MessageId.of("assistant-unknown"), "done",
                            List.of()), Optional.of("message"), ModelResponseStatus.COMPLETE, "end_turn",
                    ModelUsage.tokens(30, 10), Map.of());
            assertThat(anthropicModel.usageNormalizer().normalize(response)).satisfies(usage -> {
                assertThat(usage.inputTokens()).isEqualTo(30);
                assertThat(usage.cacheReadInputTokens()).isZero();
                assertThat(usage.cacheWriteInputTokens()).isZero();
                assertThat(usage.cacheReadInputTokensReported()).isFalse();
                assertThat(usage.cacheWriteInputTokensReported()).isFalse();
            });
        }
    }

    @Test
    void accountedStreamingPreservesResponseAndUsageOnTheOwnedTransport() throws Exception {
        try (var server = new MockWebServer()) {
            server.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream").setBody("""
                    event: message_start
                    data: {"type":"message_start","message":{"id":"msg_1","type":"message","role":"assistant","model":"fixture-model","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":30,"output_tokens":0,"cache_read_input_tokens":50,"cache_creation_input_tokens":20}}}

                    event: content_block_start
                    data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":"","citations":null}}

                    event: content_block_delta
                    data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"answer"}}

                    event: content_block_stop
                    data: {"type":"content_block_stop","index":0}

                    event: message_delta
                    data: {"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},"usage":{"output_tokens":10}}

                    event: message_stop
                    data: {"type":"message_stop"}

                    """));
            try (var handle = new AnthropicProductProviderFactory().create(configuration(server))) {
                var result = handle.model().generate(request(), accountedContext(), ignored -> {})
                        .toCompletableFuture().get(8, TimeUnit.SECONDS);
                assertThat(result.message().requireTextOnly()).isEqualTo("answer");
                assertThat(result.usage().inputTokens()).isEqualTo(100);
                assertThat(handle.usageNormalizer().normalize(result)).satisfies(usage -> {
                    assertThat(usage.inputTokens()).isEqualTo(100);
                    assertThat(usage.cacheReadInputTokens()).isEqualTo(50);
                    assertThat(usage.cacheWriteInputTokens()).isEqualTo(20);
                });
                var sent = server.takeRequest(5, TimeUnit.SECONDS);
                assertThat(sent).isNotNull();
                assertThat(sent.getPath()).isEqualTo("/v1/messages");
                assertThat(sent.getHeader("Authorization")).isEqualTo("Bearer fixture-key");
                assertThat(sent.getBody().readUtf8()).doesNotContain("fixture-key");
                assertThat(server.getRequestCount()).isEqualTo(1);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {302, 307, 503})
    void accountedModelNeverFollowsOrReplaysProviderRequests(int status) throws Exception {
        try (var server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(status)
                    .addHeader("Location", server.url("/other"))
                    .addHeader("Retry-After", "0").setBody("{\"type\":\"error\"}"));
            server.enqueue(new MockResponse().setResponseCode(400).setBody("{}"));
            try (var handle = new AnthropicProductProviderFactory().create(configuration(server))) {
                assertThatThrownBy(() -> handle.model().generate(request(), accountedContext(), ignored -> {})
                        .toCompletableFuture().get(8, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(ModelExecutionException.class);
                assertThat(server.getRequestCount()).isEqualTo(1);
                assertThat(server.takeRequest(5, TimeUnit.SECONDS)).isNotNull()
                        .satisfies(sent -> assertThat(sent.getPath()).isEqualTo("/v1/messages"));
            }
        }
    }

    @Test
    void connectionLossAfterRequestDoesNotReplayIt() throws Exception {
        try (var server = new MockWebServer()) {
            server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST));
            server.enqueue(new MockResponse().setResponseCode(400).setBody("{}"));
            try (var handle = new AnthropicProductProviderFactory().create(configuration(server))) {
                assertThatThrownBy(() -> handle.model().generate(request(), accountedContext(), ignored -> {})
                        .toCompletableFuture().get(8, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(ModelExecutionException.class);
                assertThat(server.getRequestCount()).isEqualTo(1);
            }
        }
    }

    private static ProductProviderConfiguration configuration(MockWebServer server) {
        return new ProductProviderConfiguration("fixture-model", "fixture-key", Optional.of(server.url("/").uri()),
                Duration.ofSeconds(5), 512);
    }

    private static ModelRequest request() {
        return new ModelRequest(List.of(AgentMessage.user(MessageId.of("user"), "Check")), List.of(), Map.of());
    }

    private static ModelCallContext accountedContext() {
        var logical = new ModelCallContext(RunId.of("run"), TurnId.of("turn"),
                Instant.now().plusSeconds(5), () -> false);
        return logical.physicalAttempt(1, logical.deadline());
    }
}
