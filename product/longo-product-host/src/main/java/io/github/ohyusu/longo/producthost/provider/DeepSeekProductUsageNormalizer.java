package io.github.ohyusu.longo.producthost.provider;

import io.github.ohyusu.longo.api.model.ModelResponse;
import java.util.Map;

/**
 * DeepSeek Chat Completions usage dialect mapped into Product evidence.
 */
final class DeepSeekProductUsageNormalizer implements ProductProviderUsageNormalizer {
    @Override
    public ProductProviderUsage normalize(ModelResponse response) {
        Map<String, String> metadata = response.metadata();
        Long cacheRead = optionalLong(metadata, "deepseek.cache_hit_tokens");
        Long cacheMiss = optionalLong(metadata, "deepseek.cache_miss_tokens");
        Long reasoning = optionalLong(metadata, "deepseek.reasoning_tokens");
        boolean cacheComplete = cacheRead != null && cacheMiss != null
                && Math.addExact(cacheRead, cacheMiss) == response.usage().inputTokens();
        return new ProductProviderUsage(response.usage().inputTokens(), cacheComplete ? cacheRead : 0, 0,
                response.usage().outputTokens(), reasoning == null ? 0 : reasoning,
                response.usage().inputTokensReported(), cacheComplete, false, response.usage().outputTokensReported(),
                reasoning != null);
    }

    private static Long optionalLong(Map<String, String> metadata, String key) {
        String value = metadata.get(key);
        if (value == null) {
            return null;
        }
        try {
            long parsed = Long.parseLong(value);
            if (parsed < 0) {
                throw new IllegalArgumentException("DeepSeek usage metadata must be non-negative");
            }
            return parsed;
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("DeepSeek usage metadata is not an integer", invalid);
        }
    }
}
