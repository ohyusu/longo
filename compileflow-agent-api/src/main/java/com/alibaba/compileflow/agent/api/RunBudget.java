package com.alibaba.compileflow.agent.api;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Objects;

/**
 * Limits enforced by a runner for one logical agent run. Structural limits
 * are always hard. Provider token and cost limits follow the explicit
 * {@link UsageBudgetPolicy} because providers do not always report that
 * evidence. {@code maxCost} uses the AgentModel adapter's documented billing
 * unit and is meaningful only when that adapter reports cost.
 */
public record RunBudget(
        int maxProviderTurns,
        int maxToolCalls,
        int maxExternalWrites,
        int maxApprovalRequests,
        long maxInputTokens,
        long maxOutputTokens,
        long maxOutputCharacters,
        Duration maxDuration,
        BigDecimal maxCost,
        int maxEvents,
        int maxInputMessages,
        long maxInputCharacters,
        UsageBudgetPolicy usageBudgetPolicy) {

    private static final int MAX_PROVIDER_TURNS = 4_096;
    private static final int MAX_TOOL_CALLS = 65_536;
    private static final int MAX_EVENTS = 10_000;
    private static final int MAX_INPUT_MESSAGES = 65_536;
    private static final long MAX_OUTPUT_CHARACTERS = 67_108_864;
    private static final long MAX_INPUT_CHARACTERS = 268_435_456;
    private static final Duration MAX_DURATION = Duration.ofDays(7);

    public RunBudget {
        if (maxProviderTurns < 1) {
            throw new IllegalArgumentException(
                    "maxProviderTurns must be positive");
        }
        if (maxProviderTurns > MAX_PROVIDER_TURNS) {
            throw new IllegalArgumentException(
                    "maxProviderTurns must not exceed 4096");
        }
        if (maxToolCalls < 0 || maxExternalWrites < 0
                || maxApprovalRequests < 0
                || maxInputTokens < 0 || maxOutputTokens < 0
                || maxOutputCharacters < 1 || maxEvents < 8
                || maxInputMessages < 1 || maxInputCharacters < 1) {
            throw new IllegalArgumentException(
                    "Count and token limits must be non-negative and "
                            + "character/message limits positive; maxEvents "
                            + "must reserve at least eight lifecycle events");
        }
        if (maxToolCalls > MAX_TOOL_CALLS) {
            throw new IllegalArgumentException(
                    "maxToolCalls must not exceed 65536");
        }
        if (maxEvents > MAX_EVENTS) {
            throw new IllegalArgumentException(
                    "maxEvents must not exceed 10000");
        }
        if (maxInputMessages > MAX_INPUT_MESSAGES) {
            throw new IllegalArgumentException(
                    "maxInputMessages must not exceed 65536");
        }
        if (maxOutputCharacters > MAX_OUTPUT_CHARACTERS) {
            throw new IllegalArgumentException(
                    "maxOutputCharacters must not exceed 64 MiB");
        }
        if (maxInputCharacters > MAX_INPUT_CHARACTERS) {
            throw new IllegalArgumentException(
                    "maxInputCharacters must not exceed 256 MiB");
        }
        if (maxExternalWrites > maxToolCalls) {
            throw new IllegalArgumentException(
                    "maxExternalWrites cannot exceed maxToolCalls");
        }
        if (maxApprovalRequests > maxToolCalls) {
            throw new IllegalArgumentException(
                    "maxApprovalRequests cannot exceed maxToolCalls");
        }
        maxDuration = Objects.requireNonNull(maxDuration, "maxDuration");
        if (maxDuration.isZero() || maxDuration.isNegative()) {
            throw new IllegalArgumentException("maxDuration must be positive");
        }
        if (maxDuration.compareTo(MAX_DURATION) > 0) {
            throw new IllegalArgumentException(
                    "maxDuration must not exceed seven days");
        }
        maxCost = Objects.requireNonNull(maxCost, "maxCost");
        if (maxCost.signum() < 0) {
            throw new IllegalArgumentException("maxCost must be non-negative");
        }
        if (maxCost.precision() > 38
                || maxCost.scale() > 18
                || maxCost.scale() < -18) {
            throw new IllegalArgumentException(
                    "maxCost must have at most 38 digits and scale 18");
        }
        usageBudgetPolicy = Objects.requireNonNull(
                usageBudgetPolicy, "usageBudgetPolicy");
    }

    public static RunBudget defaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Builder seeded with the same conservative defaults as {@link #defaults()}. */
    public static final class Builder {

        private int maxProviderTurns = 16;
        private int maxToolCalls = 64;
        private int maxExternalWrites = 8;
        private int maxApprovalRequests = 8;
        private long maxInputTokens = 1_000_000;
        private long maxOutputTokens = 250_000;
        private long maxOutputCharacters = 4_194_304;
        private Duration maxDuration = Duration.ofMinutes(10);
        private BigDecimal maxCost = new BigDecimal("10.00");
        private int maxEvents = 10_000;
        private int maxInputMessages = 4_096;
        private long maxInputCharacters = 16_777_216;
        private UsageBudgetPolicy usageBudgetPolicy =
                UsageBudgetPolicy.BEST_EFFORT;

        private Builder() {
        }

        public Builder maxProviderTurns(int value) {
            this.maxProviderTurns = value;
            return this;
        }

        public Builder maxToolCalls(int value) {
            this.maxToolCalls = value;
            return this;
        }

        public Builder maxExternalWrites(int value) {
            this.maxExternalWrites = value;
            return this;
        }

        public Builder maxApprovalRequests(int value) {
            this.maxApprovalRequests = value;
            return this;
        }

        public Builder maxInputTokens(long value) {
            this.maxInputTokens = value;
            return this;
        }

        public Builder maxOutputTokens(long value) {
            this.maxOutputTokens = value;
            return this;
        }

        public Builder maxOutputCharacters(long value) {
            this.maxOutputCharacters = value;
            return this;
        }

        public Builder maxDuration(Duration value) {
            this.maxDuration = value;
            return this;
        }

        public Builder maxCost(BigDecimal value) {
            this.maxCost = value;
            return this;
        }

        public Builder maxEvents(int value) {
            this.maxEvents = value;
            return this;
        }

        public Builder maxInputMessages(int value) {
            this.maxInputMessages = value;
            return this;
        }

        public Builder maxInputCharacters(long value) {
            this.maxInputCharacters = value;
            return this;
        }

        public Builder usageBudgetPolicy(UsageBudgetPolicy value) {
            this.usageBudgetPolicy = value;
            return this;
        }

        public RunBudget build() {
            return new RunBudget(
                    maxProviderTurns,
                    maxToolCalls,
                    maxExternalWrites,
                    maxApprovalRequests,
                    maxInputTokens,
                    maxOutputTokens,
                    maxOutputCharacters,
                    maxDuration,
                    maxCost,
                    maxEvents,
                    maxInputMessages,
                    maxInputCharacters,
                    usageBudgetPolicy);
        }
    }
}
