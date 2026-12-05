package io.github.ohyusu.longo.harness.context;

import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.api.message.AgentMessage;
import java.util.List;
import java.util.concurrent.CompletionStage;

/**
 * High-authority typed Transformer of one Provider-visible context projection.
 *
 * <p>A projector may rewrite or drop non-{@code SYSTEM} messages in the model-visible view. It is
 * therefore a trusted Host/native seam, not an ordinary Context contribution and not a capability
 * that a remote or untrusted adapter receives by default. The Harness preserves Kernel system
 * authority and causal transcript validity after every projection.</p>
 */
public interface ContextProjector {
    /**
     * Returns the projector identity frozen when its Harness is constructed.
     *
     * @return stable projector identity and runtime revision
     */
    ContributionIdentity identity();

    /**
     * Projects an already bounded effective conversation without mutating
     * canonical Session facts.
     *
     * @param messages current provider-visible projection
     * @param context exact step facts
     * @return projected provider-visible messages
     */
    CompletionStage<List<AgentMessage>> project(List<AgentMessage> messages, HarnessStepContext context);
}
