package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.protocol.DurableStepEvidence;
import io.github.ohyusu.longo.core.causal.AgentTranscript;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.protocol.runtime.AgentRunLimitsCodec;
import java.time.Instant;
import java.util.*;

/** Exact original selected materialization and its unprojected canonical input. @hidden */
public record PostgresContextSourceCut(int schemaVersion, String runId, String bindingDigest,
        String inputFrameRef, String sourceFrameRef, String selectedProofRef,
        List<Map<String,Object>> canonicalPrefix, Map<String,Object> selectedStep,
        Map<String,Object> runLimits, Instant runDeadline) {
    public PostgresContextSourceCut {
        if(schemaVersion!=1)throw new IllegalArgumentException("Unknown Context source cut");
        UUID.fromString(runId); bindingDigest=EvidenceDigests.require(bindingDigest);
        inputFrameRef=EvidenceDigests.require(inputFrameRef);sourceFrameRef=EvidenceDigests.require(sourceFrameRef);
        selectedProofRef=EvidenceDigests.require(selectedProofRef);
        var prefix=AgentObservationCodec.decodeMessages(canonicalPrefix);
        AgentTranscript.effectiveModelContext(prefix);
        if(prefix.size()<2)throw new IllegalArgumentException("Summary requires an original selected source prefix");
        canonicalPrefix=AgentObservationCodec.encodeMessages(prefix);
        selectedStep=DurableStepEvidence.decode(selectedStep).encode();
        runLimits=AgentRunLimitsCodec.encode(AgentRunLimitsCodec.decode(runLimits));
        Objects.requireNonNull(runDeadline);
    }
    public List<AgentMessage> prefix(){return AgentObservationCodec.decodeMessages(canonicalPrefix);}
    public DurableStepEvidence step(){return DurableStepEvidence.decode(selectedStep);}
    @Override public String toString(){return "PostgresContextSourceCut[redacted]";}
}
