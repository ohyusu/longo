package io.github.ohyusu.longo.harness.tool;

import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.api.Tool;
import java.util.Objects;

/**
 * Exact provider identity plus Tool object advertised and retained for a step.
 *
 * @param provider exact frozen provider identity
 * @param tool exact executable Tool
 */
public record ResolvedTool(ContributionIdentity provider, Tool tool) {
    /**
     * Validates one exact executable binding.
     *
     * @param provider exact frozen provider identity
     * @param tool exact executable Tool
     */
    public ResolvedTool {
        provider = Objects.requireNonNull(provider, "provider");
        tool = Objects.requireNonNull(tool, "tool");
    }
}
