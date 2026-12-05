package io.github.ohyusu.longo.producthost.provider;

import io.github.ohyusu.longo.api.model.ModelResponse;

/**
 * Product Provider-pack boundary that translates one wire dialect into the
 * shared token/cache evidence model. It never owns Agent execution or policy.
 */
@FunctionalInterface
public interface ProductProviderUsageNormalizer {
    /**
     * Normalizes one authoritative terminal response. Implementations must not
     * infer missing facts from model names, tokenizers, or pricing tables.
     */
    ProductProviderUsage normalize(ModelResponse response);

    /**
     * Returns a conservative normalizer that exposes only generic totals.
     */
    static ProductProviderUsageNormalizer totalsOnly() {
        return response -> ProductProviderUsage.totals(response.usage());
    }
}
