package io.github.ohyusu.longo.harness.model;

import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import java.util.concurrent.CompletionStage;

/**
 * Exclusive strategy selecting one exact Host-approved Model per step.
 */
public interface StepModelSelector {
    /**
     * {@return stable selector implementation identity}
     */
    ContributionIdentity identity();

    /**
     * Selects by exact candidate identity; it cannot create a new binding.
     *
     * @param context complete immutable selection input
     * @return identity of exactly one candidate in {@code context}
     */
    CompletionStage<ContributionIdentity> select(ModelSelectionContext context);
}
