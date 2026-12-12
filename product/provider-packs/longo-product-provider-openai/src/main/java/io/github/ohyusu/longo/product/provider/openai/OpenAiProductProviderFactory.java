package io.github.ohyusu.longo.product.provider.openai;

import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.openai.OpenAiResponsesModel;
import io.github.ohyusu.longo.producthost.provider.ProductModelHandle;
import io.github.ohyusu.longo.producthost.provider.ProductModelCapabilityProfile;
import io.github.ohyusu.longo.producthost.provider.ProductProviderUsage;
import io.github.ohyusu.longo.producthost.provider.ProductProviderConfiguration;
import io.github.ohyusu.longo.producthost.provider.ProductProviderFactory;
import com.openai.client.OpenAIClientAsync;
import com.openai.client.okhttp.OpenAIOkHttpClientAsync;
import java.util.Locale;
import java.util.Set;

/**
 * Service-loaded native OpenAI Responses Provider pack.
 */
public final class OpenAiProductProviderFactory implements ProductProviderFactory {
    /**
     * Public no-argument constructor required by ServiceLoader.
     */
    public OpenAiProductProviderFactory() {
    }

    @Override
    public String providerId() {
        return "openai";
    }

    @Override
    public ProductModelCapabilityProfile capabilityProfile(ProductProviderConfiguration configuration) {
        Set<ProductModelCapabilityProfile.ToolInputMode> toolInputs = configuration.baseUrl().isEmpty()
                ? Set.of(ProductModelCapabilityProfile.ToolInputMode.JSON_SCHEMA,
                        ProductModelCapabilityProfile.ToolInputMode.FREEFORM_TEXT,
                        ProductModelCapabilityProfile.ToolInputMode.LARK_GRAMMAR,
                        ProductModelCapabilityProfile.ToolInputMode.REGEX_GRAMMAR)
                : Set.of(ProductModelCapabilityProfile.ToolInputMode.JSON_SCHEMA);
        long contextWindowTokens = configuration.baseUrl().isEmpty() ? knownContextWindow(configuration.model()) : 0;
        ProductModelCapabilityProfile.ContextWindowMode contextWindowMode = contextWindowTokens == 0
                ? ProductModelCapabilityProfile.ContextWindowMode.UNKNOWN
                : ProductModelCapabilityProfile.ContextWindowMode.SHARED;
        ProductModelCapabilityProfile.PromptCacheMode promptCacheMode = configuration.baseUrl().isEmpty()
                ? ProductModelCapabilityProfile.PromptCacheMode.KEYED_PREFIX
                : ProductModelCapabilityProfile.PromptCacheMode.UNKNOWN;
        return new ProductModelCapabilityProfile(contextWindowTokens, contextWindowMode, promptCacheMode,
                Set.of(ProductModelCapabilityProfile.InputModality.TEXT), toolInputs);
    }

    private static long knownContextWindow(String model) {
        String normalized = model.toLowerCase(Locale.ROOT);
        if (normalized.equals("gpt-5.6") || normalized.startsWith("gpt-5.6-") || normalized.equals("gpt-5.5")
                || normalized.startsWith("gpt-5.5-") || normalized.equals("gpt-5.4")
                || normalized.startsWith("gpt-5.4-")) {
            return 272_000;
        }
        return 0;
    }

    @Override
    public ProductModelHandle create(ProductProviderConfiguration configuration) {
        // Every supported endpoint implements the Responses SSE contract. Terminal
        // authority still comes only from response.completed; disabling SDK response
        // validation for private gateways merely permits the adapter's own terminal
        // normalizer to repair omitted redundant identity fields.
        boolean nativeOpenAiEndpoint = configuration.baseUrl().isEmpty();
        String baseUrl = configuration.baseUrl().map(Object::toString).orElse("https://api.openai.com/v1");
        OpenAIOkHttpClientAsync.Builder clientBuilder = OpenAIOkHttpClientAsync
            .builder()
            .apiKey(configuration.apiKey())
            .baseUrl(baseUrl)
            .maxRetries(0)
            .followRedirects(false)
            .addInterceptor(SingleDispatchRequest::intercept)
            .timeout(configuration.modelTimeout())
            .responseValidation(nativeOpenAiEndpoint);
        OpenAIClientAsync client = clientBuilder.build();
        try {
            AgentModel model = OpenAiResponsesModel
                .builder(client, configuration.model())
                .streaming(true)
                .singlePhysicalAttemptGuaranteed()
                .continuationScope(baseUrl)
                .promptCacheKeyEnabled(nativeOpenAiEndpoint)
                .build();
            return ProductModelHandle.owned(model, OpenAiProductProviderFactory::usage, capabilityProfile(configuration),
                    client::close);
        } catch (RuntimeException | Error failure) {
            client.close();
            throw failure;
        }
    }

    private static ProductProviderUsage usage(ModelResponse response) {
        Long cacheRead = optionalLong(response, "openai.cached_input_tokens");
        Long cacheWrite = optionalLong(response, "openai.cache_write_input_tokens");
        Long reasoning = optionalLong(response, "openai.reasoning_output_tokens");
        return new ProductProviderUsage(response.usage().inputTokens(), cacheRead == null ? 0 : cacheRead,
                cacheWrite == null ? 0 : cacheWrite, response.usage().outputTokens(), reasoning == null ? 0 : reasoning,
                response.usage().inputTokensReported(), cacheRead != null, cacheWrite != null,
                response.usage().outputTokensReported(), reasoning != null);
    }

    private static Long optionalLong(ModelResponse response, String name) {
        String value = response.metadata().get(name);
        if (value == null) {
            return null;
        }
        try {
            long parsed = Long.parseLong(value);
            if (parsed < 0) {
                throw new IllegalArgumentException("OpenAI usage metadata must be non-negative");
            }
            return parsed;
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("OpenAI usage metadata is not an integer", invalid);
        }
    }
}
