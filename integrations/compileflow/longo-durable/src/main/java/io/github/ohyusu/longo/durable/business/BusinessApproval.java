package io.github.ohyusu.longo.durable.business;

import java.time.Instant;
import java.util.Objects;

/**
 * Trusted policy-issued approval of the final business invocation. Hosts must never deserialize
 * an untrusted model-produced value as approval authority. This value cannot broaden permissions.
 *
 * @param approvalId identifier issued by the trusted approval policy
 * @param operation exact approved business identity and intent
 * @param expiresAt exclusive deadline after which this approval no longer permits dispatch
 */
public record BusinessApproval(String approvalId, BusinessOperation operation, Instant expiresAt) {
    /**
     * Validates the approval identity and required fields without authenticating its issuer.
     *
     * @param approvalId nonblank policy-issued identifier, at most 256 characters
     * @param operation exact business intent covered by the approval
     * @param expiresAt exclusive approval deadline
     * @throws IllegalArgumentException if the identifier is invalid
     */
    public BusinessApproval {
        approvalId = BusinessOperation.text(approvalId, "approvalId");
        operation = Objects.requireNonNull(operation, "operation");
        expiresAt = Objects.requireNonNull(expiresAt, "expiresAt");
    }

    /**
     * Changed parameters, destination, business key or trusted scope require fresh approval.
     *
     * @param finalInvocation exact operation about to be dispatched
     * @param now trusted time used to evaluate the exclusive expiry
     * @return whether the exact intent matches and the approval has not expired
     */
    public boolean permits(BusinessOperation finalInvocation, Instant now) {
        return operation.equals(Objects.requireNonNull(finalInvocation, "finalInvocation"))
                && Objects.requireNonNull(now, "now").isBefore(expiresAt);
    }
}
