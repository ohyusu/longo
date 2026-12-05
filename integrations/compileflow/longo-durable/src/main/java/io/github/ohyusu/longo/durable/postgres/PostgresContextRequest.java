package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.profile.EffectiveProfile.ContextLimits;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.*;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority.Origin;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import java.time.Instant;
import java.util.*;

/** Immutable original query/source binding, stored through the existing evidence document codec. */
public record PostgresContextRequest(int schemaVersion, Origin origin, String commandScope, String sessionId,
        String turnId, String commandId, String ownerBindingRef, IntentActor actor, String policyId,
        String policyGeneration, List<Source> sources, String query, int maxItems, long expectedContextRevision,
        long expectedHistoryHead, Instant requestedDeadline, Instant deadline, Instant candidateExpiresAt, ContextLimits limits) implements PostgresContextWorkRequest {
    public PostgresContextRequest {
        if (schemaVersion != 1) throw new IllegalArgumentException("Unknown Context request schema");
        Objects.requireNonNull(origin); commandScope = WireScalars.opaqueRef(commandScope,"commandScope");
        sessionId=WireScalars.opaqueRef(sessionId,"sessionId");turnId=WireScalars.opaqueRef(turnId,"turnId");
        commandId=WireScalars.opaqueRef(commandId,"commandId");ownerBindingRef=EvidenceDigests.require(ownerBindingRef);
        Objects.requireNonNull(actor);policyId=WireScalars.opaqueRef(policyId,"policyId");
        policyGeneration=WireScalars.opaqueRef(policyGeneration,"policyGeneration");sources=List.copyOf(sources);
        // This first PG slice owns one source read in one native Context slot.
        if(sources.size()!=1)throw new IllegalArgumentException("The initial Managed Retrieval contract requires one source");
        Objects.requireNonNull(deadline);Objects.requireNonNull(candidateExpiresAt);Objects.requireNonNull(limits);
        Instant effective=requestedDeadline!=null&&requestedDeadline.isBefore(origin.deadline())?requestedDeadline:origin.deadline();
        if(!deadline.equals(effective)||candidateExpiresAt.isBefore(deadline))
            throw new IllegalArgumentException("Context deadline association");
        new ContextPreparationRequest.Retrieval(TurnRef.of(SessionRef.of(commandScope,sessionId),turnId),
                expectedContextRevision,expectedHistoryHead,policyId,Optional.ofNullable(requestedDeadline),query,maxItems);
        if(query.length()>limits.maxQueryCharacters()||maxItems>limits.maxRetrievalItems())
            throw new IllegalArgumentException("Context request exceeds admitted limits");
    }
    public SessionRef session(){return SessionRef.of(commandScope,sessionId);}
    public TurnRef turn(){return TurnRef.of(session(),turnId);}
    public CommandRef command(){return CommandRef.of(commandScope,commandId);}
    public ContextPreparationRequest.Retrieval request(){return new ContextPreparationRequest.Retrieval(turn(),
            expectedContextRevision,expectedHistoryHead,policyId,Optional.ofNullable(requestedDeadline),query,maxItems);}
    public record Source(String id,String generation) {
        public Source {id=WireScalars.opaqueRef(id,"sourceId");generation=WireScalars.opaqueRef(generation,"sourceGeneration");}
    }
    @Override public String toString(){return "PostgresContextRequest[redacted]";}
}
