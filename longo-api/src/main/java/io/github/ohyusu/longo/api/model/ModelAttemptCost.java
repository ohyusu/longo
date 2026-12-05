package io.github.ohyusu.longo.api.model;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * Host-normalized cost reserved for one exact physical Provider attempt.
 *
 * @param amount cost in the adapter's host-normalized billing unit
 * @param trustedUpperBound whether the Provider attests that this amount bounds the attempt cost
 */
public record ModelAttemptCost(BigDecimal amount, boolean trustedUpperBound) {
    /**
     * Validates and normalizes the non-negative cost reserved for one attempt.
     *
     * @param amount cost in the adapter's host-normalized billing unit
     * @param trustedUpperBound whether the Provider attests that this amount bounds the attempt cost
     */
    public ModelAttemptCost {
        amount = Objects.requireNonNull(amount, "amount").stripTrailingZeros();
        if (amount.signum() < 0 || amount.precision() > 38 || amount.scale() < -18 || amount.scale() > 18) {
            throw new IllegalArgumentException("Attempt cost must be non-negative and bounded");
        }
    }
}
