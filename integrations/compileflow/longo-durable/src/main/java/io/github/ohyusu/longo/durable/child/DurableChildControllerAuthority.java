package io.github.ohyusu.longo.durable.child;

import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.effect.DurableWaitObservation;
import java.time.Instant;
import java.util.*;

/** Borrowed original Session authority. No controller method owns a Run, scheduler or command ledger. @hidden */
public interface DurableChildControllerAuthority {
    /** Freezes WORK/WAIT/CLOSED under the original (Run, Effect, frame) receipt, including the exact work action. */
    Selection load(Origin origin, String controllerFrameRef, DurableEffectContext effect);
    /**
     * Executes one original work action. DISPATCH uses original CREATE/UPDATE/SUBMIT in one source transaction;
     * OBSERVE retains a complete original terminal cut; CANCEL targets only the original child Turn. Current
     * permission, pause, cancellation and deadline checks belong to this original authority. No callback polls.
     */
    Observation dispatch(Origin origin, Work work, DurableEffectContext workEffect);
    /** Imports a committed original observation only. Empty is UNKNOWN, never proof of non-execution. */
    default Optional<Observation> recover(Origin origin, Work work, DurableEffectContext workEffect) { return Optional.empty(); }
    /** Links the original work observation receipt; it does not adopt a delivery or mutate foreground history. */
    void record(Origin origin, Work work, String workEffectId, String observationRef, DurableEffectContext recordEffect);
    /** Verifies the original committed inbox/prepared request identity; expiry has no payload and grants no fresh deadline. */
    void wakeAccepted(Origin origin, DurableWaitObservation observation, Wake wake, DurableEffectContext effect);

    /** Freezes the exact trusted-binding choice, including non-collect, under the original preparation Effect. */
    default CollectChoice prepareCollect(io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation input,
            io.github.ohyusu.longo.durable.protocol.DurableAgentFrame frame, DurableEffectContext originalToolEffect) {
        return new CollectChoice(null);
    }
    /**
     * Verifies the original terminal cut and inbox/prepared request. Collection eligibility uses the
     * original committed parent delivery observation time, strictly before the prepared deadline; a later scheduling timeout
     * does not invalidate an already accepted result. The first collect decision is retained across retries.
     * Returned content does not itself adopt delivery or grant a new execution deadline.
     */
    default Collected acceptCollect(PreparedCollect prepared, DurableWaitObservation observation, CollectWake wake,
            DurableEffectContext acceptEffect) { throw new UnsupportedOperationException("Child collection is unavailable"); }
    record CollectChoice(PreparedCollect prepared) {}
    record PreparedCollect(int schemaVersion,String runId,String inputFrameRef,String toolEffectId,String requestRef,Instant deadline) {
        public PreparedCollect {
            if(schemaVersion!=1)throw new IllegalArgumentException("Unknown Child collection schema");
            UUID.fromString(Objects.requireNonNull(runId));UUID.fromString(Objects.requireNonNull(toolEffectId));
            inputFrameRef=EvidenceDigests.require(inputFrameRef);requestRef=EvidenceDigests.require(requestRef);Objects.requireNonNull(deadline);
            if(deadline.getNano()%1_000_000!=0)throw new IllegalArgumentException("Child collection deadline requires whole milliseconds");
        }
    }
    record CollectWake(int schemaVersion,String runId,String inputFrameRef,String toolEffectId,String requestRef,String causeRef) {
        public CollectWake {
            if(schemaVersion!=1)throw new IllegalArgumentException("Unknown Child collection wake schema");
            UUID.fromString(Objects.requireNonNull(runId));UUID.fromString(Objects.requireNonNull(toolEffectId));
            inputFrameRef=EvidenceDigests.require(inputFrameRef);requestRef=EvidenceDigests.require(requestRef);causeRef=EvidenceDigests.require(causeRef);
        }
        public Map<String,Object> processVariables(){return Map.of("childCollectWake",this);}
    }
    record Collected(io.github.ohyusu.longo.api.tool.ToolResult result,String deliveryCutRef,Instant observedAt) {
        public Collected {Objects.requireNonNull(result);deliveryCutRef=EvidenceDigests.require(deliveryCutRef);Objects.requireNonNull(observedAt);}
    }

    record Origin(int schemaVersion, String runId, String foregroundFrameRef, Instant deadline) {
        public Origin {
            if (schemaVersion != 1) throw new IllegalArgumentException("Unknown Child origin schema");
            UUID.fromString(Objects.requireNonNull(runId, "runId")); foregroundFrameRef=EvidenceDigests.require(foregroundFrameRef);
            Objects.requireNonNull(deadline,"deadline");
            if (deadline.getNano()%1_000_000!=0) throw new IllegalArgumentException("Child deadline requires whole milliseconds");
        }
    }
    enum WorkAction { DISPATCH, OBSERVE, CANCEL }
    record Work(CommandRef workCommand, CommandRef linkCommand, long goalRevision, String requestRef,
            Instant deadline, WorkAction action) {
        public Work {
            Objects.requireNonNull(workCommand,"workCommand");Objects.requireNonNull(linkCommand,"linkCommand");
            if (!workCommand.scope().equals(linkCommand.scope()) || goalRevision<=0)
                throw new IllegalArgumentException("Child work requires its original link and positive goal revision");
            requestRef=EvidenceDigests.require(requestRef);Objects.requireNonNull(deadline,"deadline");Objects.requireNonNull(action,"action");
        }
        /** Stable evidence representation; public CommandRef deliberately has no reflective wire constructor. */
        @com.fasterxml.jackson.annotation.JsonValue
        public StoredWork stored(){return new StoredWork(workCommand.scope(),workCommand.commandId(),linkCommand.commandId(),goalRevision,requestRef,deadline,action);}
        @com.fasterxml.jackson.annotation.JsonCreator(mode=com.fasterxml.jackson.annotation.JsonCreator.Mode.DELEGATING)
        public static Work fromStored(StoredWork stored){
            Objects.requireNonNull(stored,"stored");return new Work(CommandRef.of(stored.scope(),stored.workCommandId()),
                    CommandRef.of(stored.scope(),stored.linkCommandId()),stored.goalRevision(),stored.requestRef(),stored.deadline(),stored.action());
        }
    }
    record StoredWork(String scope,String workCommandId,String linkCommandId,long goalRevision,String requestRef,Instant deadline,WorkAction action) {}
    enum SelectionKind { WORK, WAIT, CLOSED }
    record Selection(SelectionKind kind, Work work, String closureRef) {
        public Selection {
            Objects.requireNonNull(kind,"kind");
            if ((kind==SelectionKind.WORK)!=(work!=null) || (kind==SelectionKind.CLOSED)!=(closureRef!=null))
                throw new IllegalArgumentException("Child selection facts disagree");
            if (closureRef!=null) closureRef=EvidenceDigests.require(closureRef);
        }
    }
    enum Disposition { DISPATCHED, DELIVERED, CANCELLED, EXPIRED, FAILED, UNKNOWN }
    /** A complete delivery is an observation, never foreground adoption or proof that UNKNOWN work did not execute. */
    record Observation(Disposition disposition, String evidenceRef, String deliveryRef, Instant observedAt) {
        public Observation {
            Objects.requireNonNull(disposition,"disposition");evidenceRef=EvidenceDigests.require(evidenceRef);
            Objects.requireNonNull(observedAt,"observedAt");
            if ((disposition==Disposition.DELIVERED)!=(deliveryRef!=null)) throw new IllegalArgumentException("Only complete delivery carries its exact material");
            if (deliveryRef!=null) deliveryRef=EvidenceDigests.require(deliveryRef);
        }
    }
    record Wake(int schemaVersion, String runId, String controllerFrameRef, String causeRef, String waitRequestId) {
        public Wake {
            if (schemaVersion!=1) throw new IllegalArgumentException("Unknown Child wake schema");
            UUID.fromString(Objects.requireNonNull(runId,"runId"));controllerFrameRef=EvidenceDigests.require(controllerFrameRef);causeRef=EvidenceDigests.require(causeRef);
            UUID.fromString(Objects.requireNonNull(waitRequestId, "waitRequestId"));
        }
        public Map<String,Object> processVariables(){return Map.of("childWake",this);}
    }
}
