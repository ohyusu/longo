package com.alibaba.compileflow.agent.api.extension;

/** Execution boundary required by an extension binding. */
public enum ExtensionTrust {
    /** Code intentionally loaded into the host JVM. */
    TRUSTED_CODE,
    /** Declarative content that receives no executable host authority. */
    DECLARATIVE_CONTENT,
    /** Capability invoked across a process or network boundary. */
    REMOTE_CAPABILITY
}
