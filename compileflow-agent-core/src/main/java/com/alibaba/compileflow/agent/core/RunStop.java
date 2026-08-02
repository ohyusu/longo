package com.alibaba.compileflow.agent.core;

import com.alibaba.compileflow.agent.api.runtime.RunTermination;

import java.util.Objects;

/** Expected, classified terminal path inside the local loop. */
final class RunStop extends RuntimeException {

    private final RunTermination termination;
    private final String reasonCode;

    RunStop(
            RunTermination termination,
            String reasonCode,
            String message) {
        super(message);
        this.termination = Objects.requireNonNull(termination, "termination");
        this.reasonCode = Objects.requireNonNull(reasonCode, "reasonCode");
    }

    RunTermination termination() {
        return termination;
    }

    String reasonCode() {
        return reasonCode;
    }
}
