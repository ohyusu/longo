package io.github.ohyusu.longo.durable.admission;

import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import java.time.Instant;

/**
 * Admission and settlement are separate facts. NO_SESSION never means subscriber delivery.
 *
 * @param scope authority scope containing the accepted request
 * @param requestId exact request identity whose intent was admitted
 * @param runId Process Run bound to that admission
 * @param sessionId target Session, or null for stateless admission
 * @param inputPosition position of the admitted input in the Session, or null without a Session
 * @param acceptedAt original database admission instant
 * @param projectedSequence last contiguous Run emission sequence adopted by the projection
 * @param settledFinalSequence final Run emission sequence once fully projected, otherwise null
 * @param terminalKind recorded Process terminal status, or null before settlement
 * @param settledAt instant when final-prefix projection was recorded, or null while incomplete
 */
public record DurableAgentReceipt(String scope, String requestId, ProcessRunId runId, String sessionId,
        Long inputPosition, Instant acceptedAt, long projectedSequence, Long settledFinalSequence, String terminalKind,
        Instant settledAt) {
    /**
     * Reports final-prefix projection, without asserting business success, Session gate release,
     * or subscriber delivery.
     *
     * @return whether the receipt records a settlement instant
     */
    public boolean settled() {
        return settledAt != null;
    }

    /**
     * Classifies the admission's projection destination, even before it has settled.
     *
     * @return {@code SESSION} when bound to a Session, otherwise {@code NO_SESSION}
     */
    public String settlementKind() {
        return sessionId == null ? "NO_SESSION" : "SESSION";
    }
}
