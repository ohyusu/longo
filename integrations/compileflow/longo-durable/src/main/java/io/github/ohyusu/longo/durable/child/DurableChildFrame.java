package io.github.ohyusu.longo.durable.child;

import java.util.UUID;
import io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority.Origin;
import io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority.Work;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import java.util.Objects;

/** Versioned Child-only checkpoint; it never contains or mutates an Agent frame. @hidden */
public record DurableChildFrame(int schemaVersion, Origin origin, Route route, Work work,
        String workEffectId, String observationRef, String closureRef, String waitRequestId) {
    public enum Route { LOAD, EXECUTE, RECORD, WAIT, CLOSED }

    public DurableChildFrame {
        if (schemaVersion != 1) throw new IllegalArgumentException("Unknown Child frame schema");
        Objects.requireNonNull(origin, "origin");
        Objects.requireNonNull(route, "route");
        if ((route == Route.WAIT) != (waitRequestId != null))
            throw new IllegalArgumentException("Only WAIT retains its prepared request identity");
        if (waitRequestId != null) UUID.fromString(waitRequestId);
        if ((route == Route.EXECUTE || route == Route.RECORD) != (work != null)
                || (route == Route.RECORD) != (workEffectId != null && observationRef != null)
                || (route != Route.RECORD && (workEffectId != null || observationRef != null))
                || (route == Route.CLOSED) != (closureRef != null))
            throw new IllegalArgumentException("Child route and retained facts disagree");
        if (workEffectId != null) UUID.fromString(workEffectId);
        if (observationRef != null) observationRef = EvidenceDigests.require(observationRef);
        if (closureRef != null) closureRef = EvidenceDigests.require(closureRef);
    }

    public static DurableChildFrame loading(Origin origin) {
        return new DurableChildFrame(1, origin, Route.LOAD, null, null, null, null, null);
    }
}
