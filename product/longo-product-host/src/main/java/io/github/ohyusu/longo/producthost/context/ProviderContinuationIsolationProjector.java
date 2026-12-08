package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.message.ProviderContinuation;
import io.github.ohyusu.longo.deepseek.DeepSeekChatCompletionsModel;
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
 * Projects DeepSeek-compatible history without mutating the exact Session journal.
 * Prevents provider-private continuation
 * state from crossing an incompatible model-profile boundary.
 *
 * <p>Completed tool calls remain structurally intact for the target Provider.
 * When their opaque continuation belongs to another provider, protocol or
 * model or route (including unscoped legacy records), the effective request uses
 * an explicit locally withheld marker for tool
 * calls and omits it for plain replies. The marker maps to empty reasoning,
 * never fabricated Provider reasoning. The Session keeps the original entry.</p>
 */
public final class ProviderContinuationIsolationProjector implements ContextProjector {
    private final String modelId;
    private final String routeFingerprint;

    /**
     * Projects session history for the target DeepSeek model and endpoint.
     *
     * @param modelId exact model selected for the next request
     * @param routeFingerprint fingerprint of that model's request endpoint
     */
    public ProviderContinuationIsolationProjector(String modelId, String routeFingerprint) {
        this.modelId = Objects.requireNonNull(modelId, "modelId");
        this.routeFingerprint = Objects.requireNonNull(routeFingerprint, "routeFingerprint");
    }

    @Override
    public ContributionIdentity identity() {
        return ContributionIdentity.of("provider-continuation-isolation", "3");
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
                        new ProviderContinuation(DeepSeekChatCompletionsModel.PROVIDER_ID, Optional.of(modelId),
                                DeepSeekChatCompletionsModel.WITHHELD_CONTINUATION_PROTOCOL, "",
                                Optional.of(routeFingerprint)));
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
            .filter(continuation -> DeepSeekChatCompletionsModel.PROVIDER_ID.equals(continuation.providerId())
                    && continuation.modelId().filter(modelId::equals).isPresent()
                    && continuation.routeFingerprint().filter(routeFingerprint::equals).isPresent()
                    && (DeepSeekChatCompletionsModel.CONTINUATION_PROTOCOL.equals(continuation.protocol())
                        || DeepSeekChatCompletionsModel.OMITTED_CONTINUATION_PROTOCOL.equals(continuation.protocol())
                        || DeepSeekChatCompletionsModel.WITHHELD_CONTINUATION_PROTOCOL.equals(continuation.protocol())))
            .isEmpty();
    }
}
