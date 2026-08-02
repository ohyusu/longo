package com.alibaba.compileflow.agent.api.approval;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

import java.time.Instant;
import java.util.Objects;

/** Authenticated terminal decision for an ApprovalRequest. */
public record ApprovalDecision(
        Outcome outcome,
        String actor,
        String reason,
        Instant decidedAt) {

    public ApprovalDecision {
        outcome = Objects.requireNonNull(outcome, "outcome");
        actor = AgentApiValues.requireText(actor, "actor", 256);
        reason = AgentApiValues.requireText(reason, "reason", 2_048);
        decidedAt = Objects.requireNonNull(decidedAt, "decidedAt");
    }

    public enum Outcome {
        APPROVED,
        REJECTED,
        EXPIRED
    }
}
