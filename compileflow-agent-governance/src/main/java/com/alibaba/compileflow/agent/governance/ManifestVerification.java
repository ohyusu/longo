package com.alibaba.compileflow.agent.governance;

import java.util.List;

/** Complete verification report; callers do not need to parse exception text. */
public record ManifestVerification(List<ManifestProblem> problems) {

    public ManifestVerification {
        problems = List.copyOf(problems);
    }

    public boolean valid() {
        return problems.isEmpty();
    }
}
