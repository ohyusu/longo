package io.github.ohyusu.longo.harness.step;

import java.util.Objects;

/**
 * Bounded, persistence-safe diagnostic for one omitted optional provider.
 *
 * @param provider omitted optional provider
 * @param code stable Harness problem code
 * @param message bounded summary that excludes provider exception content
 */
public record StepProblem(ContributionIdentity provider, String code, String message) {
    /**
     * Validates diagnostic evidence without retaining an exception graph.
     *
     * @param provider omitted optional provider
     * @param code stable Harness problem code
     * @param message bounded summary that excludes provider exception content
     */
    public StepProblem {
        provider = Objects.requireNonNull(provider, "provider");
        code = bounded(code, "code", 256);
        message = bounded(message, "message", 2_048);
    }

    private static String bounded(String value, String name, int limit) {
        Objects.requireNonNull(value, name);
        String normalized = value.isBlank() ? "unspecified" : value;
        return normalized.length() <= limit ? normalized : normalized.substring(0, limit);
    }
}
