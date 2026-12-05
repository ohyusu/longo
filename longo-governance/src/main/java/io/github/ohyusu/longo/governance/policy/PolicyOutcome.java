package io.github.ohyusu.longo.governance.policy;

/**
 * Result of policy evaluation for a concrete tool proposal.
 */
public enum PolicyOutcome {
    /**
     * Dispatch may proceed without an approval round trip.
     */
    ALLOW,
    /**
     * Dispatch is forbidden.
     */
    DENY,
    /**
     * Dispatch may proceed only after exact-call approval.
     */
    REQUIRE_APPROVAL
}
