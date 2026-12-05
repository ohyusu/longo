package io.github.ohyusu.longo.api.model;

import java.time.Duration;
import java.util.Objects;
import java.util.Set;

/**
 * Explicit Provider accounting contract; reported-only models do not use this profile.
 *
 * @param identity non-blank policy identity of at most 160 characters
 * @param costMode whether reservations require a trusted upper bound or allow estimates
 * @param generationOnly whether the Provider contract permits generation-only response-window closure
 * @param responseWindow positive response window of at most seven days
 * @param maxAttempts maximum physical attempts for a logical call, from one through sixteen
 * @param retryableFailureCodes exact failure codes eligible for a retry decision
 */
public record ModelAttemptPolicy(String identity, CostMode costMode, boolean generationOnly, Duration responseWindow,
        int maxAttempts, Set<String> retryableFailureCodes) {
    /**
     * A strict bound must be attested by the Provider; an estimate can be exceeded.
     */
    public enum CostMode {
        /**
         * Requires a Provider-attested upper bound for each reservation.
         */
        STRICT,
        /**
         * Allows a reservation estimate that the observed cost may exceed.
         */
        ESTIMATED
    }

    /**
     * Validates the accounting policy and copies its retryable failure codes.
     *
     * @param identity non-blank policy identity of at most 160 characters
     * @param costMode whether reservations require a trusted upper bound or allow estimates
     * @param generationOnly whether the Provider contract permits generation-only response-window closure
     * @param responseWindow positive response window of at most seven days
     * @param maxAttempts maximum physical attempts for a logical call, from one through sixteen
     * @param retryableFailureCodes exact failure codes eligible for a retry decision
     */
    public ModelAttemptPolicy {
        if (identity == null || identity.isBlank() || identity.length() > 160) {
            throw new IllegalArgumentException("Attempt policy identity must be bounded");
        }
        costMode = Objects.requireNonNull(costMode, "costMode");
        responseWindow = Objects.requireNonNull(responseWindow, "responseWindow");
        retryableFailureCodes = Set.copyOf(retryableFailureCodes);
        if (responseWindow.isNegative() || responseWindow.isZero() || responseWindow.compareTo(Duration.ofDays(7)) > 0
                || maxAttempts < 1 || maxAttempts > 16) {
            throw new IllegalArgumentException("Invalid response window or attempt bound");
        }
        for (String code : retryableFailureCodes) {
            if (code.isBlank() || code.length() > 160) {
                throw new IllegalArgumentException("Retry failure code must be bounded");
            }
        }
    }
}
