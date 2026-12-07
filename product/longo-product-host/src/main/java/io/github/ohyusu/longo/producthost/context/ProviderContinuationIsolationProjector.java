package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.message.ProviderContinuation;
import io.github.ohyusu.longo.harness.context.ContextProjector;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Keeps an exact Session journal while preventing provider-private continuation
 * state from crossing an incompatible model-profile boundary.
 *
 * <p>Completed tool calls remain structurally intact for the target Provider.
 * When their opaque continuation belongs to another provider, protocol or
 * model, the effective request uses an explicit neutral continuation for tool
 * calls and omits it for plain replies. The Session keeps the original entry.</p>
 */
public final class ProviderContinuationIsolationProjector implements ContextProjector {
    private static final String WITHHELD_REASONING =
            "[Longo model-profile transition: provider-private "
            + "reasoning from the prior profile was intentionally "
            + "withheld. Continue from the visible tool call and its " + "result.]";
    private final String providerId;
    private final String modelId;
    private final String protocol;

    public ProviderContinuationIsolationProjector(String providerId, String modelId, String protocol) {
        this.providerId = Objects.requireNonNull(providerId, "providerId");
        this.modelId = Objects.requireNonNull(modelId, "modelId");
        this.protocol = Objects.requireNonNull(protocol, "protocol");
    }

    @Override
    public ContributionIdentity identity() {
        return ContributionIdentity.of("provider-continuation-isolation", "2");
    }

    @Override
    public CompletionStage<List<AgentMessage>> project(List<AgentMessage> messages, HarnessStepContext context) {
        Objects.requireNonNull(messages, "messages");
        Objects.requireNonNull(context, "context");
        List<AgentMessage> effective = null;
        for (int index = 0; index < messages.size(); index++) {
            AgentMessage message = messages.get(index);
            if (!requiresProjection(message)) {
                continue;
            }
            if (effective == null) {
                effective = new ArrayList<>(messages);
            }
            AgentMessage.Builder projected = AgentMessage
                .builder(message.id(), message.role())
                .content(message.content())
                .toolCalls(message.toolCalls())
                .metadata(message.metadata());
            if (!message.toolCalls().isEmpty()) {
                projected.providerContinuation(
                        new ProviderContinuation(providerId, Optional.of(modelId), protocol, WITHHELD_REASONING));
            }
            message.inResponseTo().ifPresent(projected::inResponseTo);
            message.toolResultPayload().ifPresent(projected::toolResultPayload);
            message.toolResult().ifPresent(projected::toolResult);
            effective.set(index, projected.build());
        }
        return CompletableFuture.completedFuture(effective == null ? messages : List.copyOf(effective));
    }

    private boolean requiresProjection(AgentMessage message) {
        if (message.role() != MessageRole.ASSISTANT
                || (message.toolCalls().isEmpty() && message.providerContinuation().isEmpty())) {
            return false;
        }
        return message
            .providerContinuation()
            .filter(continuation -> providerId.equals(continuation.providerId())
                    && protocol.equals(continuation.protocol())
                    && continuation.modelId().map(modelId::equals).orElse(true))
            .isEmpty();
    }
}
