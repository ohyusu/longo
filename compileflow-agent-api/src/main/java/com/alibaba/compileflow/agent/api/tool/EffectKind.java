package com.alibaba.compileflow.agent.api.tool;

/** Relationship between a tool and external state. */
public enum EffectKind {
    /** Deterministic local computation without external state. */
    PURE,
    /** External observation without intentional mutation. */
    OBSERVE,
    /** Operation that may mutate external state. */
    WRITE
}
