package io.github.ohyusu.longo.durable.child;

import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import java.util.Objects;
import java.util.UUID;

/** Compact, serializer-safe state of the native Child branch. @hidden */
public record DurableChildContinuation(String runId, String frameRef, String route, String waitRequestId) {
    public DurableChildContinuation {
        UUID.fromString(Objects.requireNonNull(runId, "runId"));
        frameRef = EvidenceDigests.require(frameRef);
        DurableChildFrame.Route.valueOf(Objects.requireNonNull(route, "route"));
        if ("WAIT".equals(route) != (waitRequestId != null))
            throw new IllegalArgumentException("Only WAIT retains its prepared request identity");
        if (waitRequestId != null) UUID.fromString(waitRequestId);
    }
}
