package io.github.ohyusu.longo.governance.approval;

import java.util.concurrent.CompletionStage;

/**
 * External approval boundary. Durable adapters map this to Wait/Trigger.
 * {@link #request} must return promptly; blocking work belongs on a bounded
 * provider- or host-owned executor. Runtime cancellation and deadlines cannot
 * preempt work performed before the stage is returned.
 */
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
