package io.github.ohyusu.longo.governance.policy;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Policy decision point invoked before every concrete tool execution.
 * {@link #evaluate} must return promptly; blocking work belongs on a bounded
 * policy- or host-owned executor. Runtime cancellation and deadlines cannot
 * preempt work performed before the stage is returned.
 */
@FunctionalInterface
public interface ToolExecutionPolicy {
    /**
     * Evaluates one concrete tool proposal before approval and dispatch.
     *
     * @param context immutable proposal and runtime facts
     * @return asynchronous policy decision
     */
    CompletionStage<PolicyDecision> evaluate(ToolPolicyContext context);

    /**
     * Returns the explicit local-development policy that permits every call.
     *
     * @return stateless allow-all policy
     */
    static ToolExecutionPolicy allowAll() {
        return context -> CompletableFuture.completedFuture(PolicyDecision.allow("local.default-allow",
                "Local runner policy allows the tool"));
    }
}
