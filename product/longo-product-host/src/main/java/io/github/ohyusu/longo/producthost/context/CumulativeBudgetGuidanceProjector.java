package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.harness.context.ContextProjector;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Adds bounded convergence guidance after exact cumulative-input or turn pressure.
 */
public final class CumulativeBudgetGuidanceProjector implements ContextProjector {
    @Override
    public ContributionIdentity identity() {
        return ContributionIdentity.of("cumulative-budget-guidance", "1");
    }

    @Override
    public CompletionStage<List<AgentMessage>> project(List<AgentMessage> messages, HarnessStepContext context) {
        Objects.requireNonNull(messages, "messages");
        Objects.requireNonNull(context, "context");
        if (!CumulativeContextBudget.elevated(context)) {
            return CompletableFuture.completedFuture(messages);
        }

        String instruction =
                "Host-observed cumulative run pressure is active. Reuse existing evidence, narrow to one "
                + "falsifiable root-cause hypothesis, make the smallest justified change, run the narrowest "
                + "decisive verification, then finish with explicit residual uncertainty. Do not repeat "
                + "successful reads or commands unless their inputs materially changed.";
        List<AgentMessage> effective = new ArrayList<>(messages.size() + 1);
        int insertion = stableInsertion(messages);
        effective.addAll(messages.subList(0, insertion));
        effective.add(AgentMessage.context(ContextMessageIdentity.derived("budget", context.runId().value()), instruction,
                Map.of("context.kind", "cumulative-budget-guidance", "context.pressure", "active")));
        effective.addAll(messages.subList(insertion, messages.size()));
        return CompletableFuture.completedFuture(List.copyOf(effective));
    }

    private static int stableInsertion(List<AgentMessage> messages) {
        for (int index = 0; index < messages.size(); index++) {
            if (messages.get(index).role() == MessageRole.ASSISTANT
                    || messages.get(index).role() == MessageRole.TOOL) {
                return index;
            }
        }
        return messages.size();
    }
}
