package io.github.ohyusu.longo.producthost.provider;

import io.github.ohyusu.longo.harness.model.ModelOptionsContributor;
import io.github.ohyusu.longo.harness.model.ResolvedModel;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Applies Product-owned Provider options to every task model step.
 *
 * <p>OpenAI's Responses adapter accepts reasoning effort per request, so a
 * visible profile selection must be materialized here rather than merely
 * retained as presentation metadata.</p>
 */
public final class ProductModelOptionsContributor implements ModelOptionsContributor {
    private static final ContributionIdentity IDENTITY = ContributionIdentity.of("product-model-options", "1");
    private final ProductHostConfiguration configuration;
    private final Map<String, Object> publishedOptions;

    public ProductModelOptionsContributor(ProductHostConfiguration configuration) {
        this.configuration = Objects.requireNonNull(configuration, "configuration");
        this.publishedOptions = null;
    }

    private ProductModelOptionsContributor(Map<String, Object> publishedOptions) {
        this.configuration = null;
        this.publishedOptions = Map.copyOf(publishedOptions);
    }

    /**
     * Materializes only explicitly published options, without loading ambient configuration or credentials.
     * DeepSeek reasoning is a model-constructor option; its request adapter accepts only maxTokens.
     * Unsupported reasoning providers and conflicting locked request values fail closed.
     * @hidden
     */
    public static ProductModelOptionsContributor published(String providerId, Map<String, String> declared) {
        Objects.requireNonNull(providerId, "providerId");
        Map<String, String> exact = Map.copyOf(declared);
        if (!Set.of("maxOutputTokens", "reasoningEffort").containsAll(exact.keySet()))
            throw new IllegalArgumentException("Unsupported published model option");
        Map<String, Object> options = new LinkedHashMap<>();
        if (exact.containsKey("maxOutputTokens")) {
            long tokens = WireScalars.parsePositiveCount(exact.get("maxOutputTokens"), "maxOutputTokens");
            if (tokens > 1_000_000) throw new IllegalArgumentException("Published output token bound exceeded");
            options.put("maxTokens", Math.toIntExact(tokens));
        }
        if (exact.containsKey("reasoningEffort")) {
            String effort = exact.get("reasoningEffort");
            if (Set.of("openai", "openai-compatible").contains(providerId)) {
                if (!Set.of("none", "minimal", "low", "medium", "high", "xhigh", "max").contains(effort))
                    throw new IllegalArgumentException("Unsupported published OpenAI reasoning effort");
                options.put("reasoningEffort", effort);
            } else if (!providerId.equals("deepseek") || !Set.of("auto", "off", "low", "high", "max").contains(effort)) {
                throw new IllegalArgumentException("Published reasoning option is unsupported by this provider");
            }
        }
        return new ProductModelOptionsContributor(options);
    }

    @Override
    public ContributionIdentity identity() {
        return IDENTITY;
    }

    @Override
    public CompletionStage<Map<String, Object>> contribute(ResolvedModel model, Map<String, Object> lockedOptions,
            HarnessStepContext context) {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(lockedOptions, "lockedOptions");
        Objects.requireNonNull(context, "context");
        if (publishedOptions != null) {
            Map<String, Object> additions = new LinkedHashMap<>(publishedOptions);
            publishedOptions.forEach((key, value) -> {
                if (lockedOptions.containsKey(key)) {
                    if (!value.equals(lockedOptions.get(key)))
                        throw new IllegalArgumentException("Locked option differs from published model option: " + key);
                    additions.remove(key);
                }
            });
            return CompletableFuture.completedFuture(Map.copyOf(additions));
        }
        if (configuration.provider() != ProductHostConfiguration.Provider.OPENAI
                && configuration.provider() != ProductHostConfiguration.Provider.OPENAI_COMPATIBLE) {
            return CompletableFuture.completedFuture(Map.of());
        }
        Map<String, Object> options = new LinkedHashMap<>();
        if (!lockedOptions.containsKey("maxTokens")) {
            options.put("maxTokens", configuration.maxOutputTokens());
        }
        if (!configuration.reasoningEffort().isEmpty() && !lockedOptions.containsKey("reasoningEffort")) {
            options.put("reasoningEffort", configuration.reasoningEffort());
        }
        return CompletableFuture.completedFuture(Map.copyOf(options));
    }
}
