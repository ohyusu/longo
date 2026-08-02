package com.alibaba.compileflow.agent.api.policy;

/** Result of policy evaluation for a concrete tool proposal. */
public enum PolicyOutcome {
    ALLOW,
    DENY,
    REQUIRE_APPROVAL
}
