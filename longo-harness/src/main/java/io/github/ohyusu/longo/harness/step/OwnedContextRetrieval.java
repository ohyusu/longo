package io.github.ohyusu.longo.harness.step;

import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Exact owner-selected retrieval projection, without authority inferred from its text. @hidden */
public record OwnedContextRetrieval(String text, ContextOperationEvidence operation) {
    /**
     * Validates that the exact retrieval text matches its original projected-message evidence.
     * This structural check grants no source or execution authority.
     *
     * @param text nonblank original retrieved-context text
     * @param operation RETRIEVAL evidence binding the projected message identity and digest
     * @throws IllegalArgumentException if the kind, text, or projected-message digest disagrees
     */
    public OwnedContextRetrieval {
        Objects.requireNonNull(text); Objects.requireNonNull(operation);
        if (operation.kind() != ContextOperationEvidence.Kind.RETRIEVAL || text.isBlank()
                || !SourceMessageDigests.messageDigest(AgentMessage.context(operation.projectedMessageId(), text, Map.of()))
                    .equals(operation.projectedMessageDigest())) throw new IllegalArgumentException("Retrieval projection mismatch");
    }
    List<AgentMessage> project(List<AgentMessage> canonical, StepSourceEvidence evidence) {
        if (!evidence.operations().contains(operation) || canonical.isEmpty() || canonical.get(0).role() != MessageRole.SYSTEM
                || canonical.stream().anyMatch(message -> message.id().equals(operation.projectedMessageId())))
            throw new IllegalArgumentException("Retrieval source binding mismatch");
        var result = new ArrayList<>(canonical);
        result.add(1, AgentMessage.context(operation.projectedMessageId(), text, Map.of()));
        return List.copyOf(result);
    }
}
