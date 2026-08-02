package com.alibaba.compileflow.agent.api.model;

/** Known outcome classification communicated by a model adapter. */
public enum ModelFailureKind {
    /** The provider proved that no response was committed. */
    RETRYABLE,
    /** The request was rejected or otherwise cannot succeed unchanged. */
    TERMINAL,
    /** Provider acceptance, response, or billing cannot be proven. */
    UNKNOWN
}
