package com.alibaba.compileflow.agent.api.runtime;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

/** Acknowledgement of a steering, follow-up, or abort command. */
public record ControlResult(boolean accepted, String reason) {

    public ControlResult {
        reason = AgentApiValues.requireText(reason, "reason", 512);
    }

    public static ControlResult accepted(String reason) {
        return new ControlResult(true, reason);
    }

    public static ControlResult rejected(String reason) {
        return new ControlResult(false, reason);
    }
}
