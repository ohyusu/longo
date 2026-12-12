package io.github.ohyusu.longo.product.provider.zhipu;

import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.producthost.provider.ProductModelCapabilityProfile;
import io.github.ohyusu.longo.producthost.provider.ProductModelHandle;
import io.github.ohyusu.longo.producthost.provider.ProductProviderConfiguration;
import io.github.ohyusu.longo.producthost.provider.ProductProviderFactory;
import io.github.ohyusu.longo.producthost.provider.ProductProviderUsage;
import io.github.ohyusu.longo.springai.SpringAiModel;
import io.github.ohyusu.longo.springai.SpringAiReplayProtocol;
import com.openai.client.OpenAIClientAsync;
import com.openai.client.okhttp.OpenAIOkHttpClientAsync;
import java.net.URI;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;

/**
 * Service-loaded Zhipu GLM pack using the official OpenAI-compatible Chat
 * Completions boundary.
 */
public final class ZhipuProductProviderFactory implements ProductProviderFactory {
    /**
     * Official general-purpose Zhipu API base URL.
     */
    public static final URI DEFAULT_BASE_URL = URI.create("https://open.bigmodel.cn/api/paas/v4");

    /**
     * Public no-argument constructor required by ServiceLoader.
     */
    public ZhipuProductProviderFactory() {
    }

    @Override
    public String providerId() {
        return "zhipu";
    }

    @Override
    public ProductModelHandle create(ProductProviderConfiguration configuration) {
        OpenAiChatOptions options = OpenAiChatOptions
            .builder()
            .baseUrl(configuration.baseUrl().orElse(DEFAULT_BASE_URL).toString())
            .apiKey(configuration.apiKey())
            .model(configuration.model())
            .maxTokens(configuration.maxOutputTokens())
            .maxRetries(0)
            .timeout(configuration.modelTimeout())
            .parallelToolCalls(false)
            .build();
        // Spring AI owns request mapping, not the task's SDK lifetime. Supply
        // both views of one client so the model cannot create unowned clients.
        OpenAIClientAsync client = OpenAIOkHttpClientAsync
            .builder()
            .baseUrl(options.getBaseUrl())
            .apiKey(configuration.apiKey())
            .maxRetries(0)
            .followRedirects(false)
            .addInterceptor(SingleDispatchRequest::intercept)
            .timeout(configuration.modelTimeout())
            .build();
        try {
            OpenAiChatModel provider =
                    OpenAiChatModel
                .builder()
                .options(options)
                .openAiClientAsync(client)
                .openAiClient(client.sync())
                .build();
            AgentModel model = SpringAiModel.builder(provider).id("zhipu:" + configuration.model())
                    .singlePhysicalAttemptGuaranteed()
                    .executionSettings("timeout=" + configuration.modelTimeout())
                    .continuationScope(SpringAiReplayProtocol.OPENAI_CHAT_COMPLETIONS, "zhipu",
                            configuration.model(), options.getBaseUrl()).build();
            return ProductModelHandle.owned(model, ZhipuProductProviderFactory::usage,
                    ProductModelCapabilityProfile.unknown(), client::close);
        } catch (RuntimeException | Error failure) {
            client.close();
            throw failure;
        }
    }

    private static ProductProviderUsage usage(ModelResponse response) {
        Long cacheRead = usageCount(response, "spring-ai.cache_read_input_tokens");
        Long cacheWrite = usageCount(response, "spring-ai.cache_write_input_tokens");
        return new ProductProviderUsage(response.usage().inputTokens(), cacheRead == null ? 0 : cacheRead,
                cacheWrite == null ? 0 : cacheWrite, response.usage().outputTokens(), 0,
                response.usage().inputTokensReported(), cacheRead != null, cacheWrite != null,
                response.usage().outputTokensReported(), false);
    }

    private static Long usageCount(ModelResponse response, String key) {
        String value = response.metadata().get(key);
        if (value == null) {
            return null;
        }
        long count = Long.parseLong(value);
        if (count < 0) {
            throw new IllegalArgumentException("Provider cache tokens must be non-negative");
        }
        return count;
    }
}
