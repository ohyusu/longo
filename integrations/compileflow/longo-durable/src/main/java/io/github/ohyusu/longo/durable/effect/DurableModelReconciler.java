package io.github.ohyusu.longo.durable.effect;

import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;

/**
 * Recovery-only query adapter for a Provider Effect whose result is uncertain.
 */
@FunctionalInterface
public interface DurableModelReconciler {
    /**
     * Returns proof of completion, non-execution, or continued uncertainty.
     *
     * @param request exact frozen Provider request
     * @param context Agent call identity, deadline and cancellation facts
     * @param attempt stable recovery attempt identity and deadline
     * @return explicit recovery proof classification
     */
    EffectReconcileOutcome<ModelResponse> reconcile(ModelRequest request, ModelCallContext context,
            DurableEffectContext attempt);
}
