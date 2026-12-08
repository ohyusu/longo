package io.github.ohyusu.longo.product.provider.anthropic;

import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.producthost.provider.ProductModelHandle;
import io.github.ohyusu.longo.producthost.provider.ProductModelCapabilityProfile;
import io.github.ohyusu.longo.producthost.provider.ProductProviderUsage;
import io.github.ohyusu.longo.producthost.provider.ProductProviderConfiguration;
import io.github.ohyusu.longo.producthost.provider.ProductProviderFactory;
import io.github.ohyusu.longo.springai.SpringAiModel;
import io.github.ohyusu.longo.springai.SpringAiReplayProtocol;
import com.anthropic.client.AnthropicClientAsync;
import com.anthropic.models.messages.Model;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import java.util.Set;

/**
 * Service-loaded optional Anthropic SDK pack.
 */
public final class AnthropicProductProviderFactory implements ProductProviderFactory {
    /**
     * Public no-argument constructor required by ServiceLoader.
     */
    public AnthropicProductProviderFactory() {
    }

    @Override
    public String providerId() {
        return "anthropic";
    }

    @Override
    public ProductModelHandle create(ProductProviderConfiguration configuration) {
        String baseUrl = configuration.baseUrl().map(java.net.URI::toString)
                .orElse("https://api.anthropic.com");
        AnthropicChatOptions.Builder optionsBuilder = AnthropicChatOptions
            .builder()
            .apiKey(configuration.apiKey())
            .baseUrl(baseUrl)
            .model(Model.of(configuration.model()))
            .maxTokens(configuration.maxOutputTokens())
            .maxRetries(0)
            .timeout(configuration.modelTimeout());
        AnthropicChatOptions options = optionsBuilder.build();
        AnthropicClientAsync client = SingleDispatchAnthropicClient.create(
                baseUrl, configuration.apiKey(), configuration.modelTimeout());
        try {
            AnthropicChatModel provider = AnthropicChatModel.builder()
                    .anthropicClient(client.sync()).anthropicClientAsync(client).options(options).build();
            AgentModel model = SpringAiModel.builder(provider).id("anthropic:" + configuration.model())
                    .singlePhysicalAttemptGuaranteed()
                    .executionSettings("timeout=" + configuration.modelTimeout())
                    .continuationScope(SpringAiReplayProtocol.ANTHROPIC_MESSAGES, "anthropic",
                            configuration.model(), baseUrl).build();
            return ProductModelHandle.owned(model, AnthropicProductProviderFactory::usage,
                    new ProductModelCapabilityProfile(0, ProductModelCapabilityProfile.ContextWindowMode.UNKNOWN,
                            ProductModelCapabilityProfile.PromptCacheMode.NONE,
                            Set.of(ProductModelCapabilityProfile.InputModality.TEXT),
                            Set.of(ProductModelCapabilityProfile.ToolInputMode.JSON_SCHEMA)), client::close);
        } catch (RuntimeException | Error failure) {
            try {
                client.close();
            } catch (RuntimeException | Error closeFailure) {
                if (closeFailure != failure) {
                    failure.addSuppressed(closeFailure);
                }
            }
            throw failure;
        }
    }

    private static ProductProviderUsage usage(ModelResponse response) {
        Long cacheRead = optionalLong(response, "spring-ai.cache_read_input_tokens");
        Long cacheWrite = optionalLong(response, "spring-ai.cache_write_input_tokens");
        // Spring AI 2.1 normalizes Anthropic's uncached, cache-read and
        // cache-write input counts into one total. The cache counts are subsets,
        // not additional usage to add at the Product boundary.
        long read = cacheRead == null ? 0 : cacheRead;
        long write = cacheWrite == null ? 0 : cacheWrite;
        long totalInput = response.usage().inputTokens();
        // A missing bucket is unknown, not an observed zero.  Treating absent
        // cache fields as reported zeros makes cost estimates look exact and
        // can falsely advertise a cache miss/hit rate to the product UI.
        return new ProductProviderUsage(totalInput, read, write, response.usage().outputTokens(), 0,
                response.usage().inputTokensReported(), cacheRead != null, cacheWrite != null,
                response.usage().outputTokensReported(), false);
    }

    private static Long optionalLong(ModelResponse response, String name) {
        String value = response.metadata().get(name);
        if (value == null) {
            return null;
        }
        try {
            long parsed = Long.parseLong(value);
            if (parsed < 0) {
                throw new IllegalArgumentException("Anthropic usage metadata must be non-negative");
            }
            return parsed;
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("Anthropic usage metadata is not an integer", invalid);
        }
    }
}
