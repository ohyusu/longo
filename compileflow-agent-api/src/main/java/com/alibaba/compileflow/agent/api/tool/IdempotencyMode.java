package com.alibaba.compileflow.agent.api.tool;

/** External de-duplication mechanism available to a tool. */
public enum IdempotencyMode {
    NONE,
    NATURAL,
    KEYED
}
