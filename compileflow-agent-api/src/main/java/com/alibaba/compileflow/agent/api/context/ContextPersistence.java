package com.alibaba.compileflow.agent.api.context;

/** Whether a host is allowed to persist the raw context payload. */
public enum ContextPersistence {
    ALLOWED,
    EPHEMERAL,
    PROHIBITED
}
