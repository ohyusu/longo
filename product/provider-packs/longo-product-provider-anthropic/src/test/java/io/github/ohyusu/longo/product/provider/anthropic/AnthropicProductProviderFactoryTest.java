package io.github.ohyusu.longo.product.provider.anthropic;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.producthost.provider.ProductModelHandle;
import io.github.ohyusu.longo.producthost.provider.ProductModelCapabilityProfile;
import io.github.ohyusu.longo.producthost.provider.ProductProviderConfiguration;
import io.github.ohyusu.longo.producthost.provider.ProductProviderFactory;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.concurrent.atomic.AtomicInteger;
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
    void closeAttemptsBothSdkClientsAndPreservesTheFirstFailure() {
        AtomicInteger attempts = new AtomicInteger();
        AssertionError first = new AssertionError("async close failed");

        assertThatThrownBy(() -> ProviderCloseActions.close(() -> {
            attempts.incrementAndGet();
            throw first;
        }, () -> {
            attempts.incrementAndGet();
            throw new IllegalStateException("sync close failed");
        }))
            .isSameAs(first)
            .satisfies(failure -> assertThat(failure.getSuppressed())
                .singleElement()
                .isInstanceOf(IllegalStateException.class));
        assertThat(attempts).hasValue(2);
    }
}
