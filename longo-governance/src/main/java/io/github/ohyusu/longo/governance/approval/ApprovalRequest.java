package io.github.ohyusu.longo.governance.approval;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.validation.ApiValues;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * Concrete, parameter-bound request for human or external approval.
 */
public record ApprovalRequest(String approvalId, RunId runId, TurnId turnId, ToolCall call, ToolSpec tool,
        EffectKind effectKind, Duration timeout, String policy, Instant expiresAt) {
    /**
     * Validates the identities and exact call bound to this request.
     *
     * @param approvalId unique approval-request identity
     * @param runId owning run
     * @param turnId proposing provider turn
     * @param call exact tool name, call identity, and arguments being approved
     * @param tool portable declaration used for risk review
     * @param effectKind exact causal mutation classification
     * @param timeout cooperative attempt timeout
     * @param policy policy identifier that required approval
     * @param expiresAt latest instant at which a decision is valid
     */
    public ApprovalRequest {
        approvalId = ApiValues.requireText(approvalId, "approvalId", 160);
        runId = Objects.requireNonNull(runId, "runId");
        turnId = Objects.requireNonNull(turnId, "turnId");
        call = Objects.requireNonNull(call, "call");
        tool = Objects.requireNonNull(tool, "tool");
        effectKind = Objects.requireNonNull(effectKind, "effectKind");
        timeout = Objects.requireNonNull(timeout, "timeout");
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must be positive");
        }
        policy = ApiValues.requireText(policy, "policy", 256);
        expiresAt = Objects.requireNonNull(expiresAt, "expiresAt");
    }
}
