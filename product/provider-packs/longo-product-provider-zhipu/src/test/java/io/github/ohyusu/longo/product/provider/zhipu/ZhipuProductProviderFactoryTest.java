package io.github.ohyusu.longo.product.provider.zhipu;

import io.github.ohyusu.longo.producthost.provider.ProductModelHandle;
import io.github.ohyusu.longo.producthost.provider.ProductProviderConfiguration;
import io.github.ohyusu.longo.producthost.provider.ProductProviderFactory;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelUsage;
import java.time.Duration;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ZhipuProductProviderFactoryTest {
    @Test
    void bindsEffectiveSettingsAcrossModelReconstruction() {
        var factory = new ZhipuProductProviderFactory();
        var config = new ProductProviderConfiguration("glm-fixture", "first", Optional.empty(), Duration.ofSeconds(10), 128);
        try (var first = factory.create(config);
                var rotated = factory.create(new ProductProviderConfiguration(config.model(), "rotated",
                        config.baseUrl(), config.modelTimeout(), config.maxOutputTokens()));
                var shorterOutput = factory.create(new ProductProviderConfiguration(config.model(), "first",
                        config.baseUrl(), config.modelTimeout(), 64));
                var shorterTimeout = factory.create(new ProductProviderConfiguration(config.model(), "first",
                        config.baseUrl(), Duration.ofSeconds(5), config.maxOutputTokens()))) {
            var original = first.model().executionScope();
            assertThat(original).isPresent().isEqualTo(rotated.model().executionScope());
            assertThat(shorterOutput.model().executionScope()).isNotEqualTo(original);
            assertThat(shorterTimeout.model().executionScope()).isNotEqualTo(original);
        }
    }

    @Test
    void servicePackPublishesTheZhipuIdentity() {
        assertThat(ServiceLoader.load(ProductProviderFactory.class))
            .extracting(ProductProviderFactory::providerId)
            .containsExactly("zhipu");
    }

    @Test
    void createsAStableGlmModelIdentityWithoutDispatching() {
        ProductProviderConfiguration configuration = new ProductProviderConfiguration("glm-5.2", "fixture-secret",
                Optional.empty(), Duration.ofSeconds(10), 8_192);
        try (ProductModelHandle handle = new ZhipuProductProviderFactory().create(configuration)) {
            assertThat(handle.model().id()).isEqualTo("zhipu:glm-5.2");
            assertThat(handle.capabilityProfile().contextWindowTokens()).isZero();
        }
    }

    @Test
    void normalizesReportedCacheWithoutInventingMissingUsage() {
        try (var handle = handle()) {
            var unknown = handle.usageNormalizer().normalize(response(Map.of()));
            assertThat(unknown.cacheReadInputTokensReported()).isFalse();
            assertThat(unknown.cacheWriteInputTokensReported()).isFalse();
            var zero = handle.usageNormalizer().normalize(response(Map.of("spring-ai.cache_read_input_tokens", "0")));
            assertThat(zero.cacheReadInputTokensReported()).isTrue();
            assertThat(zero.cacheReadInputTokens()).isZero();
            var reported = handle
                .usageNormalizer()
                .normalize(
                        response(Map.of("spring-ai.cache_read_input_tokens", "40", "spring-ai.cache_write_input_tokens",
                                "20")));
            assertThat(reported.inputTokens()).isEqualTo(100);
            assertThat(reported.cacheReadInputTokens()).isEqualTo(40);
            assertThat(reported.cacheWriteInputTokens()).isEqualTo(20);
            assertThat(reported.cacheWriteInputTokensReported()).isTrue();
            assertThat(reported.reasoningOutputTokensReported()).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"-1", "broken", "9223372036854775808", "101"})
    void rejectsInvalidCacheFacts(String value) {
        try (var handle = handle()) {
            assertThatThrownBy(() -> handle
                .usageNormalizer()
                .normalize(response(Map.of("spring-ai.cache_read_input_tokens", value))))
                .isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static ProductModelHandle handle() {
        return new ZhipuProductProviderFactory()
            .create(
                    new ProductProviderConfiguration("glm-5.2", "fixture-secret", Optional.empty(),
                            Duration.ofSeconds(10), 512));
    }

    private static ModelResponse response(Map<String, String> metadata) {
        return new ModelResponse(AgentMessage.assistant(MessageId.of("assistant"), "done", List.of()), Optional.empty(),
                ModelResponseStatus.COMPLETE, "stop", ModelUsage.tokens(100, 10), metadata);
    }
}
