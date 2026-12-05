package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.provider.ProductModelCapabilityProfile;
import io.github.ohyusu.longo.producthost.provider.ProductProviderTelemetry;
import io.github.ohyusu.longo.producthost.session.ProductConversationCompactionState;
import io.github.ohyusu.longo.producthost.session.ProductSessionStore;
import java.util.Optional;

/**
 * Product composition of per-task compaction and its revisioned Session checkpoint.
 */
public final class ProductConversationCompactionFactory {
    private ProductConversationCompactionFactory() {
    }

    public static Optional<ConversationCompactionProjector> create(ProductModelCapabilityProfile profile,
            int maximumOutputTokens, AgentModel model, ProductSessionStore sessions, Optional<SessionId> sessionId,
            ProductProviderTelemetry telemetry) {
        if (!profile.hasKnownContextWindow()) {
            return Optional.empty();
        }
        RevisionedProjectionStateStore<ProductConversationCompactionState> state = sessionId
            .<RevisionedProjectionStateStore<ProductConversationCompactionState>>map(id -> RevisionedProjectionStateStore.persistent(() -> sessions.conversationCompaction(
                    id), (revision, next) -> sessions.compareAndSetConversationCompaction(id, revision, next)))
            .orElseGet(() -> RevisionedProjectionStateStore.inMemory(ProductConversationCompactionState::revision));
        return Optional.of(
                new ConversationCompactionProjector(profile.contextWindowTokens(), maximumOutputTokens, model, state,
                        telemetry::recordContextProjection, telemetry::estimateTaskInputTokens));
    }
}
