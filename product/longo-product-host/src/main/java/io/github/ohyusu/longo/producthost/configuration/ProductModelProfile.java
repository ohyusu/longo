package io.github.ohyusu.longo.producthost.configuration;

import java.util.Arrays;
import java.util.Objects;

/**
 * Immutable, Provider-neutral model semantics bound to one Product Session.
 *
 * <p>The selected reasoning effort is an opaque, bounded Product value. A
 * Provider boundary owns the supported vocabulary and wire conversion; this
 * Session identity must not depend on a Provider SDK enum. The output budget mode is
 * also immutable: a later process configuration cannot turn an explicit limit into
 * a Provider-selected default, or the reverse.</p>
 *
 * <p>{@code maxOutputTokens} bounds an explicit per-request override. In
 * {@link OutputBudgetMode#FIXED} it is also the default wire limit; in
 * {@link OutputBudgetMode#PROVIDER_MANAGED} the default request omits that limit.
 * The latter does not promise that the Provider's chosen budget equals this ceiling.</p>
 */
public record ProductModelProfile(ProductHostConfiguration.Provider provider, String model, String reasoningEffort,
        int maxOutputTokens, OutputBudgetMode outputBudgetMode) {
    private static final int MAX_MODEL_CHARACTERS = 256;
    private static final int MAX_REASONING_EFFORT_CHARACTERS = 64;

    public enum OutputBudgetMode {
        FIXED,
        PROVIDER_MANAGED
    }

    public ProductModelProfile {
        provider = Objects.requireNonNull(provider, "provider");
        outputBudgetMode = Objects.requireNonNull(outputBudgetMode, "outputBudgetMode");
        model = Objects.requireNonNull(model, "model").trim();
        if (model.isEmpty() || model.length() > MAX_MODEL_CHARACTERS || unsafe(model)) {
            throw new IllegalArgumentException("Session model must be bounded and display-safe");
        }
        reasoningEffort = Objects.requireNonNull(reasoningEffort, "reasoningEffort").trim();
        if (reasoningEffort.length() > MAX_REASONING_EFFORT_CHARACTERS || unsafe(reasoningEffort)) {
            throw new IllegalArgumentException("Session reasoning effort must be bounded and display-safe");
        }
        if (maxOutputTokens < 1 || maxOutputTokens > 1_000_000) {
            throw new IllegalArgumentException("Session maxOutputTokens must be in [1, 1000000]");
        }
    }

    public static ProductModelProfile from(ProductHostConfiguration configuration) {
        Objects.requireNonNull(configuration, "configuration");
        return new ProductModelProfile(configuration.provider(), configuration.model(), configuration.reasoningEffort(),
                configuration.maxOutputTokens(), configuration.outputBudgetMode());
    }

    public static ProductModelProfile parse(String provider, String model, String reasoningEffort, int maxOutputTokens,
            String outputBudgetMode) {
        ProductHostConfiguration.Provider selected = Arrays
            .stream(ProductHostConfiguration.Provider.values())
            .filter(candidate -> candidate.id().equals(provider))
            .findFirst()
            .orElseThrow(() -> new IllegalArgumentException("Session provider is not supported"));
        return new ProductModelProfile(selected, model, reasoningEffort, maxOutputTokens,
                OutputBudgetMode.valueOf(Objects.requireNonNull(outputBudgetMode, "outputBudgetMode")));
    }

    public String providerId() {
        return provider.id();
    }

    private static boolean unsafe(String value) {
        for (int offset = 0; offset < value.length(); ) {
            int codePoint = value.codePointAt(offset);
            offset += Character.charCount(codePoint);
            if ((codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE)
                    || Character.isISOControl(codePoint) || Character.getType(codePoint) == Character.FORMAT) {
                return true;
            }
        }
        return false;
    }
}
