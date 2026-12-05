package io.github.ohyusu.longo.producthost.provider;

import io.github.ohyusu.longo.api.model.ModelUsage;
import java.util.Objects;

/**
 * Provider-neutral Product evidence for one model response or an accumulated run.
 *
 * <p>Input and output totals retain the Provider-reported accounting envelope.
 * Cache-read and cache-write counts are subsets of total input; reasoning is a
 * subset of total output. A false reported flag means that zero is not proven.
 * Pricing and optimization policy deliberately remain outside this value.</p>
 */
public record ProductProviderUsage(long inputTokens, long cacheReadInputTokens, long cacheWriteInputTokens,
        long outputTokens, long reasoningOutputTokens, boolean inputTokensReported, boolean cacheReadInputTokensReported,
        boolean cacheWriteInputTokensReported, boolean outputTokensReported, boolean reasoningOutputTokensReported) {
    /**
     * Validates non-negative values and reported subset relationships.
     */
    public ProductProviderUsage {
        if (inputTokens < 0 || cacheReadInputTokens < 0 || cacheWriteInputTokens < 0 || outputTokens < 0
                || reasoningOutputTokens < 0) {
            throw new IllegalArgumentException("Provider token counts must be non-negative");
        }
        if (inputTokensReported && cacheReadInputTokensReported && cacheReadInputTokens > inputTokens) {
            throw new IllegalArgumentException("Cache-read input tokens must be a subset of total input tokens");
        }
        if (inputTokensReported && cacheWriteInputTokensReported && cacheWriteInputTokens > inputTokens) {
            throw new IllegalArgumentException("Cache-write input tokens must be a subset of total input tokens");
        }
        if (inputTokensReported && cacheReadInputTokensReported && cacheWriteInputTokensReported
                && Math.addExact(cacheReadInputTokens, cacheWriteInputTokens) > inputTokens) {
            throw new IllegalArgumentException("Cache-read and cache-write tokens exceed total input tokens");
        }
        if (outputTokensReported && reasoningOutputTokensReported && reasoningOutputTokens > outputTokens) {
            throw new IllegalArgumentException("Reasoning tokens must be a subset of total output tokens");
        }
    }

    /**
     * Creates a report that preserves only the generic Runtime totals.
     */
    public static ProductProviderUsage totals(ModelUsage usage) {
        Objects.requireNonNull(usage, "usage");
        return new ProductProviderUsage(usage.inputTokens(), 0, 0, usage.outputTokens(), 0, usage.inputTokensReported(),
                false, false, usage.outputTokensReported(), false);
    }

    /**
     * Returns a report containing no asserted Provider usage facts.
     */
    public static ProductProviderUsage unreported() {
        return new ProductProviderUsage(0, 0, 0, 0, 0, false, false, false, false, false);
    }

    /**
     * Adds two reports without turning missing evidence into zero. Arithmetic
     * overflow fails instead of corrupting Product cost or cache evidence.
     */
    public ProductProviderUsage plus(ProductProviderUsage other) {
        Objects.requireNonNull(other, "other");
        return new ProductProviderUsage(Math.addExact(inputTokens, other.inputTokens),
                Math.addExact(cacheReadInputTokens, other.cacheReadInputTokens),
                Math.addExact(cacheWriteInputTokens, other.cacheWriteInputTokens),
                Math.addExact(outputTokens, other.outputTokens),
                Math.addExact(reasoningOutputTokens, other.reasoningOutputTokens),
                inputTokensReported && other.inputTokensReported,
                cacheReadInputTokensReported && other.cacheReadInputTokensReported,
                cacheWriteInputTokensReported && other.cacheWriteInputTokensReported,
                outputTokensReported && other.outputTokensReported,
                reasoningOutputTokensReported && other.reasoningOutputTokensReported);
    }
}
