package com.alibaba.compileflow.agent.governance;

/** Stable kind of runtime component bound into a governed release. */
public enum ManifestComponentKind {
    CONTEXT_SOURCE,
    CONTEXT_TRANSFORMER,
    INPUT_GUARDRAIL,
    OUTPUT_GUARDRAIL,
    SKILL,
    OBSERVER,
    OTHER
}
