package io.github.ohyusu.longo.harness.tool;

import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletionStage;

/**
 * Developer Preview monotonic presentation policy over the complete Tool
 * universe of one step.
 *
 * <p>Each policy receives the same immutable, provider-visible declarations
 * after all Tool providers have settled. It may only retain or hide declarations
 * by returning their exact names. The Harness intersects every policy result,
 * preserves the source order and exact executable binding of retained Tools,
 * and rejects any name outside the supplied universe. A hidden Tool is neither
 * advertised to the model nor executable through that step binding.</p>
 *
 * <p>This is a high-authority Host composition seam. It does not receive Tool
 * handlers, cannot rewrite schemas, and is not automatically available to
 * native or remote extensions.</p>
 */
public interface ToolExposurePolicy {
    /**
     * Returns the policy identity frozen when its Harness is constructed.
     *
     * @return stable policy identity and runtime revision
     */
    ContributionIdentity identity();

    /**
     * Selects the names that may remain visible for this step.
     *
     * @param tools complete immutable Tool declaration universe
     * @param context exact step facts
     * @return exact subset of supplied Tool names to retain
     */
    CompletionStage<Set<String>> exposedToolNames(List<ToolSpec> tools, HarnessStepContext context);
}
