package io.github.ohyusu.longo.harness.model;

import io.github.ohyusu.longo.harness.context.ResolvedContextItem;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.api.message.AgentMessage;
import java.util.List;
import java.util.Objects;

/**
 * Immutable Host-approved Model universe and materialized Step facts.
 *
 * @param candidates complete Host-approved candidate bindings
 * @param contextItems materialized context facts
 * @param tools exact Tool bindings retained after monotonic exposure
 * @param effectiveConversation conversation including contributed context
 * @param step causal step identity, limits and cancellation facts
 */
public record ModelSelectionContext(List<ResolvedModel> candidates, List<ResolvedContextItem> contextItems,
        List<ResolvedTool> tools, List<AgentMessage> effectiveConversation, HarnessStepContext step) {
    /**
     * Copies the supplied candidate universe and materialized Step facts, requiring at
     * least one candidate. The constructor does not select or dispatch a Model.
     *
     * @param candidates complete Host-approved candidate bindings
     * @param contextItems materialized context facts
     * @param tools exact Tool bindings retained after monotonic exposure
     * @param effectiveConversation conversation including contributed context
     * @param step causal step identity, limits and cancellation facts
     */
    public ModelSelectionContext {
        candidates = List.copyOf(candidates);
        if (candidates.isEmpty()) {
            throw new IllegalArgumentException("candidates must contain the Agent default Model");
        }
        contextItems = List.copyOf(contextItems);
        tools = List.copyOf(tools);
        effectiveConversation = List.copyOf(effectiveConversation);
        step = Objects.requireNonNull(step, "step");
    }
}
