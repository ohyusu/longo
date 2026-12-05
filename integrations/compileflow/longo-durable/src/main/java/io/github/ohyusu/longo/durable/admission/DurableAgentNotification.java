package io.github.ohyusu.longo.durable.admission;

import java.time.Instant;

/**
 * Durable result notification; acknowledgement is separate from delivery and user visibility.
 */
public record DurableAgentNotification(long sequence, DurableAgentBackgroundJob job, String resultIdentity,
        String terminalKind, String agentTermination, Instant deliveredAt, Instant acknowledgedAt) {}
