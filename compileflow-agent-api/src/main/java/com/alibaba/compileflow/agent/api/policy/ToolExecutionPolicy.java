package com.alibaba.compileflow.agent.api.policy;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** Policy decision point invoked before every concrete tool execution. */
@FunctionalInterface
public interface ToolExecutionPolicy {

    CompletionStage<PolicyDecision> evaluate(ToolPolicyContext context);

    static ToolExecutionPolicy allowAll() {
        return context -> CompletableFuture.completedFuture(
                PolicyDecision.allow(
                        "local.default-allow",
                        "Local runner policy allows the tool"));
    }
}
