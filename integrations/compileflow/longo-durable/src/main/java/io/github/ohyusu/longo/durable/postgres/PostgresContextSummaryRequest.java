package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.profile.EffectiveProfile.ContextLimits;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.runtime.CancellationToken;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority.Origin;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.protocol.runtime.AgentRunLimitsCodec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

/** Immutable Summary request; never decoded as the original Retrieval request/1. @hidden */
public record PostgresContextSummaryRequest(int schemaVersion, String schema, Origin origin,
        String commandScope, String sessionId, String turnId, String commandId, String ownerBindingRef,
        IntentActor actor, String policyId, String policyGeneration, String instructions,
        String logicalCallId, PostgresContextSourceCut sourceCut, int maxSummaryCharacters,
        long expectedContextRevision,long expectedHistoryHead,Instant requestedDeadline,
        Instant deadline,Instant candidateExpiresAt,ContextLimits limits) implements PostgresContextWorkRequest {
    public static final String SCHEMA="cfa.context-summary-request/1";
    public PostgresContextSummaryRequest {
        if(schemaVersion!=1||!SCHEMA.equals(schema))throw new IllegalArgumentException("Unknown Summary request schema");
        Objects.requireNonNull(origin);commandScope=WireScalars.opaqueRef(commandScope,"commandScope");
        sessionId=WireScalars.opaqueRef(sessionId,"sessionId");turnId=WireScalars.opaqueRef(turnId,"turnId");
        commandId=WireScalars.opaqueRef(commandId,"commandId");ownerBindingRef=EvidenceDigests.require(ownerBindingRef);
        Objects.requireNonNull(actor);policyId=WireScalars.opaqueRef(policyId,"policyId");
        policyGeneration=WireScalars.opaqueRef(policyGeneration,"policyGeneration");
        Objects.requireNonNull(instructions);Objects.requireNonNull(sourceCut);Objects.requireNonNull(limits);
        if(instructions.isBlank()||instructions.length()>65536||!logicalCallId.equals("context_"+commandId)
                ||!sourceCut.runId().equals(origin.runId()))throw new IllegalArgumentException("Summary original identity");
        TurnId.of(logicalCallId);Objects.requireNonNull(deadline);Objects.requireNonNull(candidateExpiresAt);
        Instant effective=requestedDeadline!=null&&requestedDeadline.isBefore(origin.deadline())?requestedDeadline:origin.deadline();
        if(!deadline.equals(effective)||deadline.isAfter(sourceCut.runDeadline())||candidateExpiresAt.isBefore(deadline))
            throw new IllegalArgumentException("Summary original deadline association");
        new ContextPreparationRequest.Summary(TurnRef.of(SessionRef.of(commandScope,sessionId),turnId),
                expectedContextRevision,expectedHistoryHead,policyId,Optional.ofNullable(requestedDeadline),maxSummaryCharacters);
        if(maxSummaryCharacters>limits.maxSummaryCharacters()||sourceCut.canonicalPrefix().size()>limits.maxSourceItems())
            throw new IllegalArgumentException("Summary exceeds original Context limits");
    }
    public SessionRef session(){return SessionRef.of(commandScope,sessionId);}
    public TurnRef turn(){return TurnRef.of(session(),turnId);}
    public CommandRef command(){return CommandRef.of(commandScope,commandId);}
    public ContextPreparationRequest.Summary request(){return new ContextPreparationRequest.Summary(turn(),expectedContextRevision,
            expectedHistoryHead,policyId,Optional.ofNullable(requestedDeadline),maxSummaryCharacters);}
    public ModelRequest modelRequest(){
        var source=InternalMaterialCodec.encode(Map.of("messages",sourceCut.canonicalPrefix()),16_777_216);
        return new ModelRequest(List.of(AgentMessage.system(MessageId.of("context_instructions_"+commandId),instructions),
                AgentMessage.user(MessageId.of("context_source_"+commandId),new String(source.bytes(),StandardCharsets.UTF_8))),
                List.of(),sourceCut.step().modelOptions());
    }
    public ModelCallContext modelContext(CancellationToken cancellation){return new ModelCallContext(RunId.of(origin.runId()),
            TurnId.of(logicalCallId),deadline,cancellation,Optional.empty(),AgentRunLimitsCodec.decode(sourceCut.runLimits()));}
    @Override public String toString(){return "PostgresContextSummaryRequest[redacted]";}
}
