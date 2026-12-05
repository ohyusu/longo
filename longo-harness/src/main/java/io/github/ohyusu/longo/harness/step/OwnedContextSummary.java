package io.github.ohyusu.longo.harness.step;

import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.harness.context.ContextSummaryCandidate;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Narrow first-party bridge for an already selected summary and its exact original evidence.
 * This is not a plugin SPI or a permission, generation, receipt, or CAS validator.
 * @hidden
 */
public record OwnedContextSummary(ContextSummaryCandidate candidate, ContextOperationEvidence operation) {
    /**
     * Validates the exact selected summary against its original typed operation evidence.
     * Permission, generation, receipt, and owner-CAS checks remain with the original owner.
     *
     * @param candidate original selected summary and exact source-message digests
     * @param operation SUMMARY evidence binding the source prefix and projected message
     * @throws IllegalArgumentException if the kind, source prefix, or projected-message digest disagrees
     */
    public OwnedContextSummary {
        Objects.requireNonNull(candidate, "candidate");
        Objects.requireNonNull(operation, "operation");
        if (operation.kind() != ContextOperationEvidence.Kind.SUMMARY) {
            throw new IllegalArgumentException("Owned summary requires a SUMMARY operation");
        }
        AgentMessage summary = AgentMessage.context(operation.projectedMessageId(), candidate.summary(), Map.of());
        if (!candidate.sourceMessageDigests().equals(operation.sourceMessageDigests())
                || !SourceMessageDigests.messageDigest(summary).equals(operation.projectedMessageDigest())) {
            throw new IllegalArgumentException("Owned summary does not match its typed operation evidence");
        }
    }

    List<AgentMessage> project(List<AgentMessage> canonical, StepSourceEvidence evidence) {
        if (!evidence.operations().contains(operation)) {
            throw new IllegalArgumentException("Owned summary operation is absent from Step source evidence");
        }
        return candidate.project(canonical, operation.projectedMessageId(), Map.of());
    }
}
