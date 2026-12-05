package io.github.ohyusu.longo.durable.effect;

import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;

/**
 * Recovery-only query adapter for a Tool Effect whose result is uncertain.
 */
@FunctionalInterface
public interface DurableToolReconciler {
    /**
     * Returns proof of completion, non-execution, or continued uncertainty.
     *
     * @param invocation exact Tool invocation whose outcome is uncertain
     * @param attempt stable recovery attempt identity and deadline
     * @return explicit recovery proof classification
     */
    EffectReconcileOutcome<ToolResult> reconcile(ToolInvocation invocation, DurableEffectContext attempt);
}
