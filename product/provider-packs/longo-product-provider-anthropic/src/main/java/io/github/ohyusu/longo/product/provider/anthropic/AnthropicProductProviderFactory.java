package io.github.ohyusu.longo.product.provider.anthropic;

import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.producthost.provider.ProductModelHandle;
import io.github.ohyusu.longo.producthost.provider.ProductModelCapabilityProfile;
import io.github.ohyusu.longo.producthost.provider.ProductProviderUsage;
import io.github.ohyusu.longo.producthost.provider.ProductProviderConfiguration;
import io.github.ohyusu.longo.producthost.provider.ProductProviderFactory;
import io.github.ohyusu.longo.springai.SpringAiModel;
import com.anthropic.client.AnthropicClient;
import com.anthropic.client.AnthropicClientAsync;
import com.anthropic.models.messages.Model;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.anthropic.AnthropicSetup;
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
        AnthropicChatOptions.Builder optionsBuilder = AnthropicChatOptions
            .builder()
            .apiKey(configuration.apiKey())
            .model(Model.of(configuration.model()))
            .maxTokens(configuration.maxOutputTokens())
            .maxRetries(0)
            .timeout(configuration.modelTimeout());
        configuration
            .baseUrl()
            .ifPresent(uri -> optionsBuilder.baseUrl(uri.toString()));
        AnthropicChatOptions options = optionsBuilder.build();
        AnthropicClient synchronous = AnthropicSetup.setupSyncClient(options.getBaseUrl(), options.getApiKey(),
                options.getTimeout(), options.getMaxRetries(), options.getProxy(), options.getCustomHeaders());
        try {
            AnthropicClientAsync asynchronous = AnthropicSetup.setupAsyncClient(options.getBaseUrl(),
                    options.getApiKey(), options.getTimeout(), options.getMaxRetries(), options.getProxy(),
                    options.getCustomHeaders());
            try {
                AnthropicChatModel provider = AnthropicChatModel
                    .builder()
                    .anthropicClient(synchronous)
                    .anthropicClientAsync(asynchronous)
                    .options(options)
                    .build();
                AgentModel model = SpringAiModel.builder(provider).id("anthropic:" + configuration.model()).build();
                return ProductModelHandle.owned(model, AnthropicProductProviderFactory::usage, new ProductModelCapabilityProfile(0,
                        ProductModelCapabilityProfile.ContextWindowMode.UNKNOWN,
                        ProductModelCapabilityProfile.PromptCacheMode.NONE,
                        Set.of(ProductModelCapabilityProfile.InputModality.TEXT),
                        Set.of(ProductModelCapabilityProfile.ToolInputMode.JSON_SCHEMA)), () -> ProviderCloseActions.close(asynchronous::close,
                        synchronous::close));
            } catch (RuntimeException | Error failure) {
                asynchronous.close();
                throw failure;
            }
        } catch (RuntimeException | Error failure) {
            synchronous.close();
            throw failure;
        }
    }

    private static ProductProviderUsage usage(ModelResponse response) {
        Long cacheRead = optionalLong(response, "spring-ai.cache_read_input_tokens");
        Long cacheWrite = optionalLong(response, "spring-ai.cache_write_input_tokens");
        // This pack currently sends no Anthropic cache_control markers. When
        // cache options are introduced, the same normalizer already accounts
        // for Spring AI's disjoint read/write buckets.
        long read = cacheRead == null ? 0 : cacheRead;
        long write = cacheWrite == null ? 0 : cacheWrite;
        long totalInput = Math.addExact(response.usage().inputTokens(), Math.addExact(read, write));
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
