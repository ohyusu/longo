package io.github.ohyusu.longo.durable.context;

import java.util.UUID;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority.Origin;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority.Work;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import java.util.Objects;

/** Versioned Context-only checkpoint; it never contains or mutates an Agent frame. @hidden */
public record DurableContextFrame(int schemaVersion, Origin origin, Route route, Work work,
        String readEffectId, String observationRef, String closureRef, String waitRequestId) {
    public enum Route { LOAD, READ, RECORD, WAIT, CLOSED }

    public DurableContextFrame {
        if (schemaVersion != 1) throw new IllegalArgumentException("Unknown Context frame schema");
        Objects.requireNonNull(origin, "origin");
        Objects.requireNonNull(route, "route");
        if ((route == Route.WAIT) != (waitRequestId != null))
            throw new IllegalArgumentException("Only WAIT retains its prepared request identity");
        if (waitRequestId != null) UUID.fromString(waitRequestId);
        if ((route == Route.READ || route == Route.RECORD) != (work != null)
                || (route == Route.RECORD) != (readEffectId != null && observationRef != null)
                || (route != Route.RECORD && (readEffectId != null || observationRef != null))
                || (route == Route.CLOSED) != (closureRef != null))
            throw new IllegalArgumentException("Context route and retained facts disagree");
        if (work != null && work.deadline().isAfter(origin.deadline()))
            throw new IllegalArgumentException("Context work cannot extend the original deadline");
        if (readEffectId != null) UUID.fromString(readEffectId);
        if (observationRef != null) observationRef = EvidenceDigests.require(observationRef);
        if (closureRef != null) closureRef = EvidenceDigests.require(closureRef);
    }

    public static DurableContextFrame loading(Origin origin) {
        return new DurableContextFrame(1, origin, Route.LOAD, null, null, null, null, null);
    }
}
