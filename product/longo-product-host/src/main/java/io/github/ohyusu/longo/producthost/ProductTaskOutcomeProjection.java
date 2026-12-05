package io.github.ohyusu.longo.producthost;

import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidence;
import io.github.ohyusu.longo.appserver.session.CodeSessionSummary;
import io.github.ohyusu.longo.appserver.session.CodeTaskOutcome;
import io.github.ohyusu.longo.producthost.delivery.ProductGitDeliveryService;
import io.github.ohyusu.longo.producthost.delivery.ProductWorkspaceRevertService;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Projects retained Java delivery facts into the task-directory outcome.
 */
final class ProductTaskOutcomeProjection {
    private ProductTaskOutcomeProjection() {
    }

    static CodeSessionSummary withTaskOutcome(CodeSessionSummary summary, CodeSessionRunEvidence evidence,
            Set<ProductGitDeliveryService.DeliveryRun> delivered,
            Set<ProductWorkspaceRevertService.RevertedRun> reverted) {
        Object statusValue = evidence.data().get("status");
        if (!(statusValue instanceof String status)) {
            throw new IllegalStateException("Retained task evidence lacks its Product disposition");
        }
        CodeTaskOutcome outcome = retainedTaskOutcome(status, evidence.data());
        ProductGitDeliveryService.DeliveryRun identity =
                new ProductGitDeliveryService.DeliveryRun(evidence.sessionId(), evidence.runId());
        ProductWorkspaceRevertService.RevertedRun revertedIdentity =
                new ProductWorkspaceRevertService.RevertedRun(evidence.sessionId(), evidence.runId());
        return summary.withTaskOutcome(
                reverted.contains(revertedIdentity)
                ? CodeTaskOutcome.REVERTED
                : outcome == CodeTaskOutcome.CHANGES_READY && delivered.contains(identity)
                ? CodeTaskOutcome.DELIVERED
                : outcome, "COMPLETED".equals(evidence.data().get("runtimeTermination")));
    }

    static CodeTaskOutcome retainedTaskOutcome(String status, Map<String, Object> data) {
        return switch (status) {
            case "ANSWERED" -> CodeTaskOutcome.ANSWERED;
            case "COMPLETED" -> completedChangesOutcome(data);
            case "PARTIAL" -> "COMPLETED".equals(data.get("runtimeTermination"))
                    ? "code.verification-required".equals(data.get("reasonCode"))
                    ? completedChangesOutcome(data)
                    : CodeTaskOutcome.FAILED
                    : CodeTaskOutcome.INCOMPLETE;
            case "UNKNOWN" -> CodeTaskOutcome.UNKNOWN;
            case "CANCELLED" -> CodeTaskOutcome.CANCELLED;
            case "FAILED" -> CodeTaskOutcome.FAILED;
            default -> throw new IllegalStateException("Retained task evidence has an unknown Product status");
        };
    }

    /**
     * A terminal Runtime completion is not by itself a review-ready coding
     * result. Verification is part of the Java-owned retained evidence and
     * must be projected identically for selected and inactive Sessions.
     */
    static CodeTaskOutcome completedChangesOutcome(Map<String, Object> data) {
        Object raw = data.get("verification");
        if (!(raw instanceof Map<?, ?> verification)) {
            return CodeTaskOutcome.CHANGES_NEED_VERIFICATION;
        }
        Object attemptsValue = verification.get("attempts");
        if (attemptsValue instanceof List<?> attempts && !attempts.isEmpty()) {
            Object latest = attempts.get(attempts.size() - 1);
            if (latest instanceof Map<?, ?> attempt && "FAILED".equals(attempt.get("outcome"))) {
                return CodeTaskOutcome.CHANGES_VERIFICATION_FAILED;
            }
        }
        if (Boolean.TRUE.equals(verification.get("admitted")) && "CURRENT".equals(verification.get("relation"))
                && Boolean.TRUE.equals(verification.get("scopeComplete"))
                && Boolean.TRUE.equals(verification.get("evidenceComplete"))) {
            return CodeTaskOutcome.CHANGES_READY;
        }
        return CodeTaskOutcome.CHANGES_NEED_VERIFICATION;
    }
}
