package io.github.ohyusu.longo.durable.effect;

import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;

/**
 * Exact synchronous adapter used by the Durable Agent Tool Effect.
 */
@FunctionalInterface
public interface DurableToolExecutor {
    /**
     * Executes one attempt. Retry-capable implementations must use the stable
     * invocation key from {@code attempt} as their external idempotency key.
     *
     * @param invocation exact Tool invocation
     * @param attempt stable Effect attempt identity and deadline
     * @return one authoritative Tool result
     */
    ToolResult execute(ToolInvocation invocation, DurableEffectContext attempt);
}
