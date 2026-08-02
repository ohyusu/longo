package com.alibaba.compileflow.agent.api;

/** How token and cost limits behave when a provider omits usage evidence. */
public enum UsageBudgetPolicy {
    /** Enforce every reported value and expose incomplete evidence to callers. */
    BEST_EFFORT,
    /** Require both input and output token counts; cost may remain unreported. */
    REQUIRE_TOKEN_COUNTS,
    /** Fail the run when any token or cost value is not reported. */
    REQUIRE_COMPLETE
}
