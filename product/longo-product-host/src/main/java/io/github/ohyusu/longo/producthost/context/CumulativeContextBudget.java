package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import java.util.Objects;

/**
 * Derives a soft Provider-request checkpoint from exact cumulative run facts.
 */
final class CumulativeContextBudget {
    private static final int MAX_RESERVED_PROVIDER_TURNS = 16;
    private static final long MINIMUM_TARGET_TOKENS = 4_096L;

    private CumulativeContextBudget() {
    }

    static Window select(HarnessStepContext context, long contextHighWatermark, long contextTarget) {
        Objects.requireNonNull(context, "context");
        if (contextHighWatermark < 2 || contextTarget < 1 || contextTarget >= contextHighWatermark) {
            throw new IllegalArgumentException("Context budget requires 0 < target < high watermark");
        }
        ModelUsage usage = context.cumulativeUsage();
        RunLimits limits = context.runLimits();
        if (!usage.inputTokensReported()) {
            return new Window(contextHighWatermark, contextTarget, false, "CONTEXT_CAPACITY");
        }

        long remainingInputTokens = Math.max(0L, limits.maxInputTokens() - usage.inputTokens());
        int remainingTurns = Math.max(1, limits.maxProviderTurns() - context.providerTurnNumber() + 1);
        int reservedTurns = Math.min(MAX_RESERVED_PROVIDER_TURNS, remainingTurns);
        long fairShare = remainingInputTokens / reservedTurns;
        long dynamicTarget = Math.max(MINIMUM_TARGET_TOKENS, fairShare);
        long dynamicHigh = saturatingAdd(dynamicTarget, dynamicTarget / 2);
        dynamicHigh = Math.max(saturatingAdd(dynamicTarget, 1L), dynamicHigh);

        long highWatermark = Math.min(contextHighWatermark, dynamicHigh);
        long target = Math.min(contextTarget, dynamicTarget);
        if (target >= highWatermark) {
            target = Math.max(1L, highWatermark * 3 / 4);
        }
        boolean constrained = highWatermark < contextHighWatermark;
        return new Window(highWatermark, target, constrained,
                constrained ? "CUMULATIVE_INPUT_BUDGET" : "CONTEXT_CAPACITY");
    }

    static boolean elevated(HarnessStepContext context) {
        Objects.requireNonNull(context, "context");
        ModelUsage usage = context.cumulativeUsage();
        RunLimits limits = context.runLimits();
        boolean inputElevated = usage.inputTokensReported() && limits.maxInputTokens() > 0
                && usage.inputTokens() >= ratioCeiling(limits.maxInputTokens(), 3, 5);
        boolean turnElevated = context.providerTurnNumber() >= ratioCeiling(limits.maxProviderTurns(), 1, 2);
        return inputElevated || turnElevated;
    }

    private static long ratioCeiling(long value, long numerator, long denominator) {
        long quotient = value / denominator;
        long remainder = value % denominator;
        return Math.addExact(Math.multiplyExact(quotient, numerator),
                (Math.multiplyExact(remainder, numerator) + denominator - 1) / denominator);
    }

    private static long saturatingAdd(long left, long right) {
        try {
            return Math.addExact(left, right);
        } catch (ArithmeticException overflow) {
            return Long.MAX_VALUE;
        }
    }

    record Window(long highWatermarkTokens, long targetTokens, boolean cumulativeBudgetConstrained, String reason) {}
}
