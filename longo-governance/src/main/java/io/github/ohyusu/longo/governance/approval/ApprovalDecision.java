package io.github.ohyusu.longo.governance.approval;

import io.github.ohyusu.longo.api.validation.ApiValues;
import java.time.Instant;
import java.util.Objects;

/**
 * Authenticated terminal decision for an ApprovalRequest.
 */
public record ApprovalDecision(Outcome outcome, String actor, String reason, Instant decidedAt) {
    /**
     * Validates the authenticated terminal decision.
     *
     * @param outcome approved, rejected, or expired
     * @param actor authenticated decision-maker identity
     * @param reason auditable decision reason
     * @param decidedAt decision timestamp
     */
    public ApprovalDecision {
        outcome = Objects.requireNonNull(outcome, "outcome");
        actor = ApiValues.requireText(actor, "actor", 256);
        reason = ApiValues.requireText(reason, "reason", 2_048);
        decidedAt = Objects.requireNonNull(decidedAt, "decidedAt");
    }

    /**
     * Terminal outcome for one exact approval request.
     */
    public enum Outcome {
        /**
         * The exact proposed call may proceed.
         */
        APPROVED,
        /**
         * The exact proposed call is denied.
         */
        REJECTED,
        /**
         * No valid decision was produced before the request deadline.
         */
        EXPIRED
    }
}
