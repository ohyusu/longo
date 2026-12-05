package io.github.ohyusu.longo.harness.tool;

import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.api.Tool;
import java.util.List;
import java.util.concurrent.CompletionStage;

/**
 * Typed source of exact executable Tool bindings for one Harness step.
 */
public interface ToolProvider {
    /**
     * Returns the provider identity frozen when its Harness is constructed.
     * Dynamic Tool values belong in {@link #tools(HarnessStepContext)} and do
     * not mutate this native-runtime identity in place.
     *
     * @return stable provider identity and runtime revision
     */
    ContributionIdentity identity();

    /**
     * Supplies the exact executable Tool objects to advertise and retain for this Step.
     *
     * @param context bounded facts for this exact step
     * @return exact Tool objects retained through this step's Tool batch
     */
    CompletionStage<List<Tool>> tools(HarnessStepContext context);
}
