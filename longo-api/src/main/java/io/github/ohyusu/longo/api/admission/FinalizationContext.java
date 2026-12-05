package io.github.ohyusu.longo.api.admission;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.validation.ApiValues;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.CancellationToken;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Exact immutable facts visible at the Kernel finalization boundary.
 *
 * @param runId exact run identity
 * @param turnId exact provider-turn identity
 * @param agent immutable Agent definition
 * @param candidate final assistant candidate under review
 * @param transcript causally closed transcript including the candidate
 * @param usage accumulated provider usage
 * @param requestMetadata immutable request metadata
 * @param deadline absolute run deadline
 * @param cancellationToken cooperative cancellation signal
 */
public record FinalizationContext(RunId runId, TurnId turnId, Agent agent, AgentMessage candidate,
        List<AgentMessage> transcript, ModelUsage usage, Map<String, String> requestMetadata, Instant deadline,
        CancellationToken cancellationToken) {
    /**
     * Validates the non-rewriting final-candidate context.
     *
     * @param runId exact run identity
     * @param turnId exact provider-turn identity
     * @param agent immutable Agent definition
     * @param candidate final assistant candidate under review
     * @param transcript causally closed transcript including the candidate
     * @param usage accumulated provider usage
     * @param requestMetadata immutable request metadata
     * @param deadline absolute run deadline
     * @param cancellationToken cooperative cancellation signal
     */
    public FinalizationContext {
        runId = Objects.requireNonNull(runId, "runId");
        turnId = Objects.requireNonNull(turnId, "turnId");
        agent = Objects.requireNonNull(agent, "agent");
        candidate = Objects.requireNonNull(candidate, "candidate");
        if (candidate.role() != MessageRole.ASSISTANT || !candidate.toolCalls().isEmpty()) {
            throw new IllegalArgumentException("candidate must be a final ASSISTANT message");
        }
        transcript = ApiValues.immutableList(transcript, "transcript");
        usage = Objects.requireNonNull(usage, "usage");
        requestMetadata = ApiValues.immutableStringMap(requestMetadata, "requestMetadata");
        deadline = Objects.requireNonNull(deadline, "deadline");
        cancellationToken = Objects.requireNonNull(cancellationToken, "cancellationToken");
    }

    @Override
    public String toString() {
        return "FinalizationContext[runId=" + runId + ", turnId=" + turnId + ", agentId=" + agent.id()
                + ", candidateId=" + candidate.id() + ", transcript=" + transcript.size() + ", requestMetadataEntries="
                + requestMetadata.size() + ", deadline=" + deadline + ']';
    }
}
