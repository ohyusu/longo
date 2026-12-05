package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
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
 * Keeps automatic recovery controls durable without replaying every superseded
 * copy of the task brief to the Provider.
 *
 * <p>The latest recovery input remains exact. Older controls that produced no
 * work disappear from only the Provider-visible projection; controls that did
 * lead to assistant or Tool activity become a short turn-boundary marker. The
 * canonical Session journal is never rewritten.</p>
 */
public final class RecoveryControlProjection implements ContextProjector {
    static final String COMPACTED_METADATA = "compileflow.product.recovery.compacted-control";
    private static final String SUPERSEDED_CONTROL =
            "[Earlier automatic recovery attempt; its control text is superseded by the latest user input.]";

    @Override
    public ContributionIdentity identity() {
        return ContributionIdentity.of("recovery-control-projection", "1");
    }

    @Override
    public CompletionStage<List<AgentMessage>> project(List<AgentMessage> messages, HarnessStepContext context) {
        Objects.requireNonNull(messages, "messages");
        Objects.requireNonNull(context, "context");
        int latestUser = latestUser(messages);
        boolean changed = false;
        List<AgentMessage> projected = new ArrayList<>(messages.size());
        for (int index = 0; index < messages.size(); index++) {
            AgentMessage message = messages.get(index);
            if (!automaticRecoveryControl(message) || index == latestUser) {
                projected.add(message);
                continue;
            }
            changed = true;
            if (hasAttemptActivity(messages, index)) {
                projected.add(AgentMessage
                    .builder(message.id(), MessageRole.USER)
                    .text(SUPERSEDED_CONTROL)
                    .metadata(Map.of(COMPACTED_METADATA, "true"))
                    .build());
            }
        }
        return CompletableFuture.completedFuture(changed ? List.copyOf(projected) : messages);
    }

    private static int latestUser(List<AgentMessage> messages) {
        for (int index = messages.size() - 1; index >= 0; index--) {
            if (messages.get(index).role() == MessageRole.USER) {
                return index;
            }
        }
        return -1;
    }

    private static boolean automaticRecoveryControl(AgentMessage message) {
        return message.role() == MessageRole.USER
                && "true".equals(message.metadata().get(AppProtocol.AUTOMATIC_RECOVERY_CONTROL_METADATA));
    }

    private static boolean hasAttemptActivity(List<AgentMessage> messages, int controlIndex) {
        for (int index = controlIndex + 1; index < messages.size(); index++) {
            MessageRole role = messages.get(index).role();
            if (role == MessageRole.USER) {
                return false;
            }
            if (role == MessageRole.ASSISTANT || role == MessageRole.TOOL) {
                return true;
            }
        }
        return false;
    }
}
