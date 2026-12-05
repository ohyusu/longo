package io.github.ohyusu.longo.api.model;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * Token and cost usage evidence for one provider turn or cumulative run.
 * When a reported flag is false, its numeric field is only the sum of known
 * portions and must not be interpreted as a verified zero or total. Cost is
 * expressed in the owning adapter's documented host-normalized billing unit;
 * the runtime does not fetch or guess Provider pricing.
 * Raw decimal scale is bounded to [-1_048_576, 1_048_576] before arithmetic
 * or plain-text encoding. This representation bound prevents unbounded
 * exponent expansion; it does not limit cumulative precision or total memory.
 * No rounding or scale normalization occurs. Wire encoders still enforce
 * their separate complete-envelope byte limits.
 *
 * @param inputTokens known input-token count, or the sum of known portions
 * @param outputTokens known output-token count, or the sum of known portions
 * @param cost known cost in the adapter's documented billing unit
 * @param inputTokensReported whether the input-token count is complete
 * @param outputTokensReported whether the output-token count is complete
 * @param costReported whether cost is complete and provider-reported
 */
public record ModelUsage(long inputTokens, long outputTokens, BigDecimal cost, boolean inputTokensReported,
        boolean outputTokensReported, boolean costReported) {
    private static final int MAX_COST_SCALE = 1_048_576;

    /**
     * Validates non-negative values while preserving which facts the provider
     * actually reported.
     *
     * @param inputTokens known input-token count, or the sum of known portions
     * @param outputTokens known output-token count, or the sum of known portions
     * @param cost known cost in the adapter's documented billing unit
     * @param inputTokensReported whether the input-token count is complete
     * @param outputTokensReported whether the output-token count is complete
     * @param costReported whether cost is complete and provider-reported
     */
    public ModelUsage {
        if (inputTokens < 0 || outputTokens < 0) {
            throw new IllegalArgumentException("Token counts must be non-negative");
        }
        cost = Objects.requireNonNull(cost, "cost");
        if (cost.signum() < 0) {
            throw new IllegalArgumentException("cost must be non-negative");
        }
        if (cost.scale() < -MAX_COST_SCALE || cost.scale() > MAX_COST_SCALE) {
            throw new IllegalArgumentException("cost raw scale exceeds the representation bound");
        }
    }

    /**
     * Creates a complete usage report, including an explicitly reported cost.
     *
     * @param inputTokens complete input-token count
     * @param outputTokens complete output-token count
     * @param cost complete cost in the adapter's documented billing unit
     */
    public ModelUsage(long inputTokens, long outputTokens, BigDecimal cost) {
        this(inputTokens, outputTokens, cost, true, true, true);
    }

    /**
     * {@return a complete report with explicitly zero token counts and cost}
     */
    public static ModelUsage zero() {
        return new ModelUsage(0, 0, BigDecimal.ZERO);
    }

    /**
     * {@return a report for a provider response that supplied no usage facts}
     */
    public static ModelUsage unreported() {
        return new ModelUsage(0, 0, BigDecimal.ZERO, false, false, false);
    }

    /**
     * Creates a complete token report when cost is unavailable.
     *
     * @param inputTokens complete input-token count
     * @param outputTokens complete output-token count
     * @return usage whose token facts are reported and cost is unreported
     */
    public static ModelUsage tokens(long inputTokens, long outputTokens) {
        return new ModelUsage(inputTokens, outputTokens, BigDecimal.ZERO, true, true, false);
    }

    /**
     * {@return whether all values needed for strict usage budgeting are known}
     */
    public boolean complete() {
        return inputTokensReported && outputTokensReported && costReported;
    }

    /**
     * Retains every known amount while marking all totals incomplete.
     * This does not discard previously reported usage or convert it to zero.
     *
     * @return usage with the same amounts and no complete totals
     */
    public ModelUsage asIncomplete() {
        return new ModelUsage(inputTokens, outputTokens, cost, false, false, false);
    }

    /**
     * Adds known values and reports a fact as complete only when both operands
     * report it. Arithmetic overflow fails instead of silently corrupting a
     * budget decision.
     *
     * @param other usage evidence to add
     * @return the combined usage evidence
     */
    public ModelUsage plus(ModelUsage other) {
        Objects.requireNonNull(other, "other");
        return new ModelUsage(Math.addExact(inputTokens, other.inputTokens),
                Math.addExact(outputTokens, other.outputTokens), cost.add(other.cost),
                inputTokensReported && other.inputTokensReported, outputTokensReported && other.outputTokensReported,
                costReported && other.costReported);
    }
}
