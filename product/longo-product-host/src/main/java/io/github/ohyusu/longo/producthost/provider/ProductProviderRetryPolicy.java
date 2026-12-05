package io.github.ohyusu.longo.producthost.provider;

import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Product-owned retry policy for Provider calls whose non-success outcome is
 * already proven. UNKNOWN outcomes and responses with Provider identity are
 * never retryable.
 */
public record ProductProviderRetryPolicy(int maxAttempts, Duration initialDelay, Duration maximumDelay,
        Set<String> retryableFailureCodes) {
    private static final ProductProviderRetryPolicy NONE =
            new ProductProviderRetryPolicy(1, Duration.ofMillis(500), Duration.ofSeconds(2), Set.of());
    private static final ProductProviderRetryPolicy DEEPSEEK = new ProductProviderRetryPolicy(3, Duration.ofMillis(500),
            Duration.ofSeconds(2), Set.of("DEEPSEEK_HTTP_429", "DEEPSEEK_CONNECT_FAILED", "DEEPSEEK_CONNECT_TIMEOUT"));
    private static final ProductProviderRetryPolicy OPENAI =
            new ProductProviderRetryPolicy(3, Duration.ofSeconds(5), Duration.ofSeconds(10), Set.of("OPENAI_HTTP_429"));

    public ProductProviderRetryPolicy {
        if (maxAttempts < 1 || maxAttempts > 5) {
            throw new IllegalArgumentException("maxAttempts must be in [1, 5]");
        }
        initialDelay = positive(initialDelay, "initialDelay");
        maximumDelay = positive(maximumDelay, "maximumDelay");
        if (initialDelay.compareTo(maximumDelay) > 0) {
            throw new IllegalArgumentException("initialDelay must not exceed maximumDelay");
        }
        retryableFailureCodes = Set.copyOf(Objects.requireNonNull(retryableFailureCodes, "retryableFailureCodes"));
        retryableFailureCodes.forEach(code -> {
            if (code == null || code.isBlank() || code.length() > 128) {
                throw new IllegalArgumentException("retryable failure code must be bounded text");
            }
        });
        if (maxAttempts == 1 && !retryableFailureCodes.isEmpty()) {
            throw new IllegalArgumentException("a disabled retry policy cannot declare retryable failures");
        }
    }

    /**
     * Returns the built-in policy for one exact Product Provider.
     */
    public static ProductProviderRetryPolicy forProvider(ProductHostConfiguration.Provider provider) {
        return switch (Objects.requireNonNull(provider, "provider")) {
            case DEEPSEEK -> DEEPSEEK;
            case OPENAI, OPENAI_COMPATIBLE -> OPENAI;
            default -> NONE;
        };
    }

    Optional<Duration> delayAfter(ModelExecutionException failure, int failedAttempt) {
        return delayAfter(failure, failedAttempt, failure.retryAfter());
    }

    Optional<Duration> delayAfter(ModelExecutionException failure, int failedAttempt, Optional<Duration> minimumWait) {
        Objects.requireNonNull(failure, "failure");
        if (failedAttempt < 1 || failedAttempt >= maxAttempts || failure.kind() != ModelFailureKind.KNOWN_FAILURE
                || failure.providerResponseId().isPresent() || !retryableFailureCodes.contains(failure.errorCode())) {
            return Optional.empty();
        }
        Duration delay = initialDelay;
        for (int index = 1; index < failedAttempt; index++) {
            try {
                delay = delay.multipliedBy(2);
            } catch (ArithmeticException overflow) {
                delay = maximumDelay;
            }
            if (delay.compareTo(maximumDelay) >= 0) {
                delay = maximumDelay;
                break;
            }
        }
        Duration serverDelay = Objects.requireNonNull(minimumWait, "minimumWait").orElse(Duration.ZERO);
        return Optional.of(serverDelay.compareTo(delay) > 0 ? serverDelay : delay);
    }

    private static Duration positive(Duration value, String name) {
        Duration exact = Objects.requireNonNull(value, name);
        if (exact.isZero() || exact.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return exact;
    }
}
