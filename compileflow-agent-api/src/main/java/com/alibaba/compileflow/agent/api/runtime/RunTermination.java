package com.alibaba.compileflow.agent.api.runtime;

/** Stable reason a run reached a terminal state. */
public enum RunTermination {
    COMPLETED,
    CANCELLED,
    BUDGET_EXHAUSTED,
    BUDGET_UNVERIFIABLE,
    MODEL_FAILURE,
    MODEL_OUTCOME_UNKNOWN,
    TOOL_FAILURE,
    TOOL_OUTCOME_UNKNOWN,
    SESSION_FAILURE,
    SESSION_OUTCOME_UNKNOWN,
    CONTEXT_FAILURE,
    GUARDRAIL_REJECTED,
    GUARDRAIL_FAILURE,
    POLICY_DENIED,
    GOVERNANCE_FAILURE,
    INTERNAL_FAILURE
}
