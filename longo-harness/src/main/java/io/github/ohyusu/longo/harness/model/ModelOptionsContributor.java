package io.github.ohyusu.longo.harness.model;

import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import java.util.Map;
import java.util.concurrent.CompletionStage;

/**
 * Typed source of additive Provider options for one exact selected Model.
 */
public interface ModelOptionsContributor {
    /**
     * {@return stable contributor implementation identity}
     */
    ContributionIdentity identity();

    /**
     * Returns new option keys only. Agent/User options are locked, and two
     * contributors claiming the same key are a composition error.
     *
     * @param model exact selected Model binding
     * @param lockedOptions immutable Agent/User-owned option keys
     * @param context exact step facts
     * @return immutable-compatible JSON-like option additions
     */
    CompletionStage<Map<String, Object>> contribute(ResolvedModel model, Map<String, Object> lockedOptions,
            HarnessStepContext context);
}
