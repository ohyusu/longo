package com.alibaba.compileflow.agent.api.model;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * Token and cost usage evidence for one provider turn or cumulative run.
 * When a reported flag is false, its numeric field is only the sum of known
 * portions and must not be interpreted as a verified zero or total. Cost is
 * expressed in the owning adapter's documented host-normalized billing unit;
 * the runtime does not fetch or guess Provider pricing.
 */
public record ModelUsage(
        long inputTokens,
        long outputTokens,
        BigDecimal cost,
        boolean inputTokensReported,
        boolean outputTokensReported,
        boolean costReported) {

    public ModelUsage {
        if (inputTokens < 0 || outputTokens < 0) {
            throw new IllegalArgumentException("Token counts must be non-negative");
        }
        cost = Objects.requireNonNull(cost, "cost");
        if (cost.signum() < 0) {
            throw new IllegalArgumentException("cost must be non-negative");
        }
    }

    /** Creates a complete usage report, including an explicitly reported cost. */
    public ModelUsage(
            long inputTokens, long outputTokens, BigDecimal cost) {
        this(inputTokens, outputTokens, cost, true, true, true);
    }

    /** @return a complete report whose three values are all genuinely zero */
    public static ModelUsage zero() {
        return new ModelUsage(0, 0, BigDecimal.ZERO);
    }

    /** @return a report for a provider response that supplied no usage facts */
    public static ModelUsage unreported() {
        return new ModelUsage(
                0, 0, BigDecimal.ZERO, false, false, false);
    }

    /** Creates a token report when provider-independent cost is unavailable. */
    public static ModelUsage tokens(long inputTokens, long outputTokens) {
        return new ModelUsage(
                inputTokens,
                outputTokens,
                BigDecimal.ZERO,
                true,
                true,
                false);
    }

    /** @return whether all values needed for strict usage budgeting are known */
    public boolean complete() {
        return inputTokensReported && outputTokensReported && costReported;
    }

    public ModelUsage plus(ModelUsage other) {
        Objects.requireNonNull(other, "other");
        return new ModelUsage(
                Math.addExact(inputTokens, other.inputTokens),
                Math.addExact(outputTokens, other.outputTokens),
                cost.add(other.cost),
                inputTokensReported && other.inputTokensReported,
                outputTokensReported && other.outputTokensReported,
                costReported && other.costReported);
    }
}
