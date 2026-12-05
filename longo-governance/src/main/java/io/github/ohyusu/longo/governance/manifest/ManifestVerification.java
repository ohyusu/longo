package io.github.ohyusu.longo.governance.manifest;

import java.util.List;

/**
 * Complete verification report; callers do not need to parse exception text.
 */
public record ManifestVerification(List<ManifestProblem> problems) {
    /**
     * @param problems immutable complete verification findings
     */
    public ManifestVerification {
        problems = List.copyOf(problems);
    }

    /**
     * @return whether no manifest problem was found
     */
    public boolean valid() {
        return problems.isEmpty();
    }
}
