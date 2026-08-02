package com.alibaba.compileflow.agent.governance;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

/** Stable manifest verification problem. */
public record ManifestProblem(String code, String message) {

    public ManifestProblem {
        code = AgentApiValues.requireText(code, "code", 128);
        message = AgentApiValues.requireText(message, "message", 2_048);
    }
}
