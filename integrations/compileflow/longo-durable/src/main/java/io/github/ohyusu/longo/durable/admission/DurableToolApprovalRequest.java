package io.github.ohyusu.longo.durable.admission;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import io.github.ohyusu.longo.api.validation.ApiValues;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * Frozen approval body for authorized Host presentation, without the Wait capability.
 */
public record DurableToolApprovalRequest(String approvalId, RunId runId, TurnId turnId, ToolCall call, ToolSpec tool,
        EffectKind effectKind, Duration timeout, String policy, Instant expiresAt) {
    /**
     * Validates frozen presentation facts without authorizing or dispatching the Tool call.
     *
     * @param approvalId bounded identity of this approval request
     * @param runId Agent Run owning the request
     * @param turnId model Turn containing the proposed call
     * @param call exact Tool occurrence and arguments proposed for approval
     * @param tool Tool specification presented with that call
     * @param effectKind declared external-effect classification
     * @param timeout positive execution timeout for the proposed Tool attempt
     * @param policy bounded identity of the policy that requires approval
     * @param expiresAt frozen absolute approval deadline
     * @throws IllegalArgumentException if bounded text is invalid or the timeout is not positive
     * @throws NullPointerException if a required value is null
     */
    public DurableToolApprovalRequest {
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

    @Override
    public String toString() {
        return "DurableToolApprovalRequest[approvalId=" + approvalId + ", runId=" + runId + ", turnId=" + turnId
                + ", effectKind=" + effectKind + ", expiresAt=" + expiresAt + "]";
    }
}
