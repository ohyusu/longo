package io.github.ohyusu.longo.producthost;

import io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits;
import io.github.ohyusu.longo.appserver.session.CodeSessionLineage;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidence;
import io.github.ohyusu.longo.appserver.session.CodeSessionSummary;
import io.github.ohyusu.longo.appserver.session.CodeTaskOutcome;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.delivery.ProductGitDeliveryService;
import io.github.ohyusu.longo.producthost.delivery.ProductWorkspaceRevertService;
import io.github.ohyusu.longo.producthost.evidence.ProductRunEvidenceStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Projects retained Java delivery facts into the task-directory outcome.
 */
final class ProductTaskOutcomeProjection {
    private ProductTaskOutcomeProjection() {
    }

    static CodeSessionLineage lineage(CodeSessionLineage family,
            Function<List<CodeSessionSummary>, List<CodeSessionSummary>> project) {
        List<CodeSessionSummary> entries = family.sessions();
        List<CodeSessionSummary> projected = new ArrayList<>(entries.size());
        for (int start = 0; start < entries.size(); start += AppProtocolLimits.MAX_SESSION_LIST_ENTRIES) {
            int end = Math.min(start + AppProtocolLimits.MAX_SESSION_LIST_ENTRIES, entries.size());
            projected.addAll(project.apply(entries.subList(start, end)));
        }
        return new CodeSessionLineage(family.selectedSessionId(), family.rootSessionId(), family.totalSessions(),
                family.truncated(), projected);
    }

    static boolean requiresRecovery(Optional<ProductRunEvidenceStore> store, SessionId session, SessionEntry tail) {
        return store.flatMap(evidence -> evidence.exactRun(session, tail.runId()))
            .filter(record -> record.sessionVersion() == tail.sequence())
            .map(record -> taskOutcome(record).requiresRecovery(runtimeCompleted(record)))
            .orElse(false);
    }

    static CodeSessionSummary withTaskOutcome(CodeSessionSummary summary, CodeSessionRunEvidence evidence,
            Set<ProductGitDeliveryService.DeliveryRun> delivered,
            Set<ProductWorkspaceRevertService.RevertedRun> reverted) {
        if (evidence.sessionVersion() != summary.messageCount()) {
            return summary;
        }
        CodeTaskOutcome outcome = taskOutcome(evidence);
        ProductGitDeliveryService.DeliveryRun identity =
                new ProductGitDeliveryService.DeliveryRun(evidence.sessionId(), evidence.runId());
        ProductWorkspaceRevertService.RevertedRun revertedIdentity =
                new ProductWorkspaceRevertService.RevertedRun(evidence.sessionId(), evidence.runId());
        CodeSessionSummary projected = summary.withTaskOutcome(outcome, runtimeCompleted(evidence));
        if (reverted.contains(revertedIdentity)) {
            return projected.withTaskOutcome(CodeTaskOutcome.REVERTED);
        }
        if (outcome == CodeTaskOutcome.CHANGES_READY && delivered.contains(identity)) {
            return projected.withTaskOutcome(CodeTaskOutcome.DELIVERED);
        }
        return projected;
    }

    private static boolean runtimeCompleted(CodeSessionRunEvidence evidence) {
        return "COMPLETED".equals(evidence.data().get("runtimeTermination"));
    }

    private static CodeTaskOutcome taskOutcome(CodeSessionRunEvidence evidence) {
        Object statusValue = evidence.data().get("status");
        if (!(statusValue instanceof String status)) {
            throw new IllegalStateException("Retained task evidence lacks its Product disposition");
        }
        return retainedTaskOutcome(status, evidence.data());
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
