package com.alibaba.compileflow.agent.api.approval;

import java.util.concurrent.CompletionStage;

/** External approval boundary. Durable adapters map this to Wait/Trigger. */
@FunctionalInterface
public interface ApprovalProvider {

    /**
     * Requests a decision bound to the exact proposed tool call.
     *
     * @param request immutable approval request
     * @return asynchronous terminal decision
     */
    CompletionStage<ApprovalDecision> request(ApprovalRequest request);
}
