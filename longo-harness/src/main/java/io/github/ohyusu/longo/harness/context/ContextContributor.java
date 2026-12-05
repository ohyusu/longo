package io.github.ohyusu.longo.harness.context;

import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import java.util.List;
import java.util.concurrent.CompletionStage;

/**
 * Typed source of bounded ephemeral CONTEXT facts for one Harness step.
 */
public interface ContextContributor {
    /**
     * Returns the provider identity frozen when its Harness is constructed.
     * Dynamic Context values belong in
     * {@link #contribute(HarnessStepContext)}.
     *
     * @return stable provider identity and runtime revision
     */
    ContributionIdentity identity();

    /**
     * Contributes bounded ephemeral CONTEXT facts for this exact Step.
     * The returned facts do not grant security authority or become conversation history by themselves.
     *
     * @param context bounded facts for this exact step
     * @return stage of immutable context facts
     */
    CompletionStage<List<ContextItem>> contribute(HarnessStepContext context);
}
