package io.github.ohyusu.longo.websearch;

import java.util.Objects;
import java.util.OptionalLong;

/**
 * Provider-reported metering for one search occurrence.
 *
 * <p>Absent dimensions stay unknown. Monetary pricing remains a Product concern because it depends
 * on account, region, contract and observation time.</p>
 *
 * @param providerSearchRequests metered provider-side search uses when reported
 * @param inputTokens auxiliary model input tokens when the provider uses a model-backed search
 * @param outputTokens auxiliary model output tokens when the provider uses a model-backed search
 * @param cacheReadTokens input tokens served from provider cache when reported
 */
public record WebSearchUsage(OptionalLong providerSearchRequests, OptionalLong inputTokens, OptionalLong outputTokens,
        OptionalLong cacheReadTokens) {
    /**
     * Validates non-negative reported usage without inventing absent dimensions.
     *
     * @param providerSearchRequests metered provider-side search uses when reported
     * @param inputTokens auxiliary input tokens when reported
     * @param outputTokens auxiliary output tokens when reported
     * @param cacheReadTokens provider cache-read tokens when reported
     */
    public WebSearchUsage {
        providerSearchRequests = nonNegative(providerSearchRequests, "providerSearchRequests");
        inputTokens = nonNegative(inputTokens, "inputTokens");
        outputTokens = nonNegative(outputTokens, "outputTokens");
        cacheReadTokens = nonNegative(cacheReadTokens, "cacheReadTokens");
    }

    private static OptionalLong nonNegative(OptionalLong value, String name) {
        OptionalLong exact = Objects.requireNonNull(value, name);
        if (exact.isPresent() && exact.getAsLong() < 0) {
            throw new IllegalArgumentException(name + " must be non-negative");
        }
        return exact;
    }
}
