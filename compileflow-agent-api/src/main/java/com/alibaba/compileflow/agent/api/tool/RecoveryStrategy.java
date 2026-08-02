package com.alibaba.compileflow.agent.api.tool;

/**
 * Declared recovery eligibility for a durable host after a known failure or
 * uncertain external outcome.
 *
 * <p>The local runner does not automatically retry, reconcile, or compensate
 * tool calls. It stops on terminal/unknown outcomes and exposes this contract
 * to governance and future durable orchestration adapters.</p>
 */
public enum RecoveryStrategy {
    RETRY,
    RECONCILE,
    MANUAL
}
