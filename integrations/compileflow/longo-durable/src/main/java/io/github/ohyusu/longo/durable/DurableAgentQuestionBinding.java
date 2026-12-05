package io.github.ohyusu.longo.durable;

import io.github.ohyusu.longo.api.validation.ApiValues;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import java.time.Duration;
import java.util.Objects;

/**
 * Host authorization to lower one exact question Tool binding into a Durable Wait.
 * A Tool name alone never grants interaction authority.
 */
public record DurableAgentQuestionBinding(ContributionIdentity provider, String toolName, Duration answerWindow) {
    /**
     * Pins the authorized provider, Tool and bounded answer window.
     *
     * @param provider exact question Tool provider identity
     * @param toolName logical Tool name within that provider
     * @param answerWindow positive answer window of at most one day
     */
    public DurableAgentQuestionBinding {
        provider = Objects.requireNonNull(provider, "provider");
        toolName = ApiValues.requireText(toolName, "toolName", 128);
        answerWindow = Objects.requireNonNull(answerWindow, "answerWindow");
        if (answerWindow.isNegative() || answerWindow.isZero() || answerWindow.compareTo(Duration.ofDays(1)) > 0) {
            throw new IllegalArgumentException("Question answer window must be positive and at most one day");
        }
    }
}
