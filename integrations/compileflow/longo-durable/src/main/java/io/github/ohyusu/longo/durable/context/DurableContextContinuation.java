package io.github.ohyusu.longo.durable.context;

import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import java.util.Objects;
import java.util.UUID;

/** Compact, serializer-safe state of the native Context branch. @hidden */
public record DurableContextContinuation(String runId, String frameRef, String route, String waitRequestId) {
    public DurableContextContinuation {
        UUID.fromString(Objects.requireNonNull(runId, "runId"));
        frameRef = EvidenceDigests.require(frameRef);
        DurableContextFrame.Route.valueOf(Objects.requireNonNull(route, "route"));
        if ("WAIT".equals(route) != (waitRequestId != null))
            throw new IllegalArgumentException("Only WAIT retains its prepared request identity");
        if (waitRequestId != null) UUID.fromString(waitRequestId);
    }
}
