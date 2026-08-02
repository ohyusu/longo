package com.alibaba.compileflow.agent.governance;

/** Publicly stated reliability level of an agent runtime path. */
public enum ReliabilityLevel {
    LOCAL,
    PERSISTENT_SESSION,
    GOVERNED,
    DURABLE_PROCESS,
    DISTRIBUTED_CAPABILITY
}
