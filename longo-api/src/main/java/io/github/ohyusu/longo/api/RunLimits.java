package io.github.ohyusu.longo.api;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Objects;

/**
 * Immutable hard limits for one exact run invocation.
 *
 * <p>Limits are invocation facts, not part of an {@link Agent} definition.
 * Structural limits are always hard. Provider token and cost limits follow
 * {@link UsageEvidencePolicy} because a provider may omit that evidence.</p>
 */
public final class RunLimits {
    private static final int MAX_PROVIDER_TURNS = 4_096;
    private static final int MAX_TOOL_CALLS = 65_536;
    /** Absolute format and engineering bound for a complete conversation, independent of a Run's lower budget. */
    public static final int MAX_INPUT_MESSAGES = 65_536;
    private static final long MAX_OUTPUT_CHARACTERS = 67_108_864;
    private static final long MAX_INPUT_CHARACTERS = 268_435_456;
    private static final Duration MAX_DURATION = Duration.ofDays(7);
    private final int maxProviderTurns;
    private final int maxToolCalls;
    private final long maxInputTokens;
    private final long maxOutputTokens;
    private final long maxOutputCharacters;
    private final Duration maxDuration;
    private final BigDecimal maxCost;
    private final int maxInputMessages;
    private final long maxInputCharacters;
    private final UsageEvidencePolicy usageEvidencePolicy;

    private RunLimits(Builder builder) {
        this.maxProviderTurns = builder.maxProviderTurns;
        this.maxToolCalls = builder.maxToolCalls;
        this.maxInputTokens = builder.maxInputTokens;
        this.maxOutputTokens = builder.maxOutputTokens;
        this.maxOutputCharacters = builder.maxOutputCharacters;
        this.maxDuration = Objects.requireNonNull(builder.maxDuration, "maxDuration");
        this.maxCost = Objects.requireNonNull(builder.maxCost, "maxCost");
        this.maxInputMessages = builder.maxInputMessages;
        this.maxInputCharacters = builder.maxInputCharacters;
        this.usageEvidencePolicy = Objects.requireNonNull(builder.usageEvidencePolicy, "usageEvidencePolicy");
        validate();
    }

    private void validate() {
        if (maxProviderTurns < 1 || maxProviderTurns > MAX_PROVIDER_TURNS) {
            throw new IllegalArgumentException("maxProviderTurns must be in [1, 4096]");
        }
        if (maxToolCalls < 0 || maxInputTokens < 0 || maxOutputTokens < 0 || maxOutputCharacters < 1
                || maxInputMessages < 1 || maxInputCharacters < 1) {
            throw new IllegalArgumentException(
                    "Count and token limits must be non-negative and " + "character/message limits positive");
        }
        if (maxToolCalls > MAX_TOOL_CALLS) {
            throw new IllegalArgumentException("maxToolCalls must not exceed 65536");
        }
        if (maxInputMessages > MAX_INPUT_MESSAGES) {
            throw new IllegalArgumentException("maxInputMessages must not exceed 65536");
        }
        if (maxOutputCharacters > MAX_OUTPUT_CHARACTERS) {
            throw new IllegalArgumentException("maxOutputCharacters must not exceed 64 MiB");
        }
        if (maxInputCharacters > MAX_INPUT_CHARACTERS) {
            throw new IllegalArgumentException("maxInputCharacters must not exceed 256 MiB");
        }
        if (maxDuration.isZero() || maxDuration.isNegative() || maxDuration.compareTo(MAX_DURATION) > 0) {
            throw new IllegalArgumentException("maxDuration must be positive and not exceed seven days");
        }
        if (maxCost.signum() < 0) {
            throw new IllegalArgumentException("maxCost must be non-negative");
        }
        // Both session and durable encodings use plain decimal text, expanding a negative scale.
        long plainPrecision = (long) maxCost.precision() - Math.min(maxCost.scale(), 0);
        if (plainPrecision > 38 || maxCost.scale() > 18 || maxCost.scale() < -18) {
            throw new IllegalArgumentException("maxCost must have at most 38 plain decimal digits and scale within ±18");
        }
    }

    /**
     * {@return conservative limits suitable for ordinary interactive runs}
     */
    public static RunLimits defaults() {
        return builder().build();
    }

    /**
     * {@return a builder initialized with conservative defaults}
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * {@return a builder initialized from this immutable value}
     */
    public Builder toBuilder() {
        return new Builder(this);
    }

    /**
     * {@return maximum Provider turns}
     */
    public int maxProviderTurns() {
        return maxProviderTurns;
    }

    /**
     * {@return maximum Tool calls across the run}
     */
    public int maxToolCalls() {
        return maxToolCalls;
    }

    /**
     * {@return maximum reported Provider input tokens}
     */
    public long maxInputTokens() {
        return maxInputTokens;
    }

    /**
     * {@return maximum reported Provider output tokens}
     */
    public long maxOutputTokens() {
        return maxOutputTokens;
    }

    /**
     * {@return maximum accumulated output characters}
     */
    public long maxOutputCharacters() {
        return maxOutputCharacters;
    }

    /**
     * {@return maximum wall-clock run duration}
     */
    public Duration maxDuration() {
        return maxDuration;
    }

    /**
     * {@return maximum reported Provider cost}
     */
    public BigDecimal maxCost() {
        return maxCost;
    }

    /**
     * Returns the maximum messages in each complete Provider request, after authorized source projections.
     * Bounded source-history reads use the absolute engineering bound separately.
     *
     * @return maximum messages in one final Provider request
     */
    public int maxInputMessages() {
        return maxInputMessages;
    }

    /**
     * {@return maximum accumulated input characters}
     */
    public long maxInputCharacters() {
        return maxInputCharacters;
    }

    /**
     * {@return behavior when Provider token or cost evidence is unavailable}
     */
    public UsageEvidencePolicy usageEvidencePolicy() {
        return usageEvidencePolicy;
    }

    /**
     * Mutable assembly surface for one immutable invocation limit value.
     */
    public static final class Builder {
        private int maxProviderTurns = 16;
        private int maxToolCalls = 64;
        private long maxInputTokens = 1_000_000;
        private long maxOutputTokens = 250_000;
        private long maxOutputCharacters = 4_194_304;
        private Duration maxDuration = Duration.ofMinutes(10);
        private BigDecimal maxCost = new BigDecimal("10.00");
        private int maxInputMessages = 4_096;
        private long maxInputCharacters = 16_777_216;
        private UsageEvidencePolicy usageEvidencePolicy = UsageEvidencePolicy.BEST_EFFORT;

        private Builder() {
        }

        private Builder(RunLimits limits) {
            this.maxProviderTurns = limits.maxProviderTurns;
            this.maxToolCalls = limits.maxToolCalls;
            this.maxInputTokens = limits.maxInputTokens;
            this.maxOutputTokens = limits.maxOutputTokens;
            this.maxOutputCharacters = limits.maxOutputCharacters;
            this.maxDuration = limits.maxDuration;
            this.maxCost = limits.maxCost;
            this.maxInputMessages = limits.maxInputMessages;
            this.maxInputCharacters = limits.maxInputCharacters;
            this.usageEvidencePolicy = limits.usageEvidencePolicy;
        }

        /**
         * Sets the maximum Provider turns.
         *
         * @param value maximum Provider turns
         * @return this builder
         */
        public Builder maxProviderTurns(int value) {
            this.maxProviderTurns = value;
            return this;
        }

        /**
         * Sets the maximum Tool calls.
         *
         * @param value maximum Tool calls
         * @return this builder
         */
        public Builder maxToolCalls(int value) {
            this.maxToolCalls = value;
            return this;
        }

        /**
         * Sets the maximum reported Provider input tokens.
         *
         * @param value maximum reported Provider input tokens
         * @return this builder
         */
        public Builder maxInputTokens(long value) {
            this.maxInputTokens = value;
            return this;
        }

        /**
         * Sets the maximum reported Provider output tokens.
         *
         * @param value maximum reported Provider output tokens
         * @return this builder
         */
        public Builder maxOutputTokens(long value) {
            this.maxOutputTokens = value;
            return this;
        }

        /**
         * Sets the maximum accumulated output characters.
         *
         * @param value maximum accumulated output characters
         * @return this builder
         */
        public Builder maxOutputCharacters(long value) {
            this.maxOutputCharacters = value;
            return this;
        }

        /**
         * Sets the maximum wall-clock duration.
         *
         * @param value maximum wall-clock duration
         * @return this builder
         */
        public Builder maxDuration(Duration value) {
            this.maxDuration = value;
            return this;
        }

        /**
         * Sets the maximum reported Provider cost.
         *
         * @param value maximum reported Provider cost
         * @return this builder
         */
        public Builder maxCost(BigDecimal value) {
            this.maxCost = value;
            return this;
        }

        /**
         * Sets the maximum messages in each complete Provider request after source projection.
         *
         * @param value maximum messages in one final Provider request
         * @return this builder
         */
        public Builder maxInputMessages(int value) {
            this.maxInputMessages = value;
            return this;
        }

        /**
         * Sets the maximum accumulated input characters.
         *
         * @param value maximum accumulated input characters
         * @return this builder
         */
        public Builder maxInputCharacters(long value) {
            this.maxInputCharacters = value;
            return this;
        }

        /**
         * Sets the policy for missing Provider token or cost evidence.
         *
         * @param value policy for missing Provider token or cost evidence
         * @return this builder
         */
        public Builder usageEvidencePolicy(UsageEvidencePolicy value) {
            this.usageEvidencePolicy = value;
            return this;
        }

        /**
         * {@return the validated immutable limits}
         */
        public RunLimits build() {
            return new RunLimits(this);
        }
    }
}
