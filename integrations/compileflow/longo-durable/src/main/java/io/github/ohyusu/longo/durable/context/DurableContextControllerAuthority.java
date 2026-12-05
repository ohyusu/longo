package io.github.ohyusu.longo.durable.context;

import java.util.Optional;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.effect.DurableWaitObservation;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Internal borrowed Session authority for the fixed native Context branch. No method creates a
 * Run, scheduler, detached task, or execution grant. All callbacks are bounded. @hidden
 */
public interface DurableContextControllerAuthority {
    /**
     * Selects at most one original work item under the original Session transaction. The original
     * selection is permanently bound to (run, native effect, controllerFrameRef); repeated calls
     * return that choice, including WAIT/CLOSED. CLOSED requires a closed preparation window and
     * every accepted work item settled. This operation performs no source I/O.
     */
    Selection load(Origin origin, String controllerFrameRef, DurableEffectContext effect);

    /**
     * Checks the current original work/source/query/version authority, cancellation and deadline,
     * then performs source I/O outside Session locks. Repeated physical dispatch is allowed only
     * by the original safeRereadBasisRef. The returned immutable observation may retain a late
     * fact; it grants no right to adopt or contribute that fact.
     */
    Observation dispatch(Origin origin, Work work, DurableEffectContext readEffect);

    /** Recovers only a committed original result; empty never grants another physical dispatch. */
    default Optional<Observation> recover(Origin origin,Work work,DurableEffectContext readEffect){
        return Optional.empty();
    }

    /**
     * Idempotently links an original read receipt to its work. readEffectId is the original source
     * invocation; recordEffect is the separate native record occurrence. This does not advance
     * Session canonical history or context_revision. Retries must return the original outcome.
     */
    void record(Origin origin, Work work, String readEffectId, String observationRef,
            DurableEffectContext recordEffect);

    /**
     * Verifies a committed original inbox wake, including its exact prepared request identity. Expiry
     * has no Wake payload. The implementation neither sends a wake nor owns a polling thread.
     */
    void wakeAccepted(Origin origin, DurableWaitObservation observation, Wake wake, DurableEffectContext effect);

    /** The whole-millisecond deadline is frozen at admission; wake and recovery never extend it. */
    record Origin(int schemaVersion, String runId, String foregroundFrameRef, Instant deadline) {
        public Origin {
            if (schemaVersion != 1) throw new IllegalArgumentException("Unknown Context origin schema");
            UUID.fromString(Objects.requireNonNull(runId, "runId"));
            foregroundFrameRef = EvidenceDigests.require(foregroundFrameRef);
            Objects.requireNonNull(deadline, "deadline");
            if (deadline.getNano() % 1_000_000 != 0)
                throw new IllegalArgumentException("Context origin deadline must use whole milliseconds");
        }
    }

    /** References the retained exact query/source/version/policy; a safe-reread proof is optional. */
    record Work(String workId, String requestRef, Instant deadline, String safeRereadBasisRef) {
        public Work {
            if (Objects.requireNonNull(workId, "workId").isBlank() || workId.length() > 512)
                throw new IllegalArgumentException("Invalid Context work identity");
            requestRef = EvidenceDigests.require(requestRef);
            Objects.requireNonNull(deadline, "deadline");
            if (safeRereadBasisRef != null) safeRereadBasisRef = EvidenceDigests.require(safeRereadBasisRef);
        }
    }

    enum SelectionKind { WORK, WAIT, CLOSED }

    /** One frozen load choice. WAIT uses the original Origin deadline, not a refreshed TTL. */
    record Selection(SelectionKind kind, Work work, String closureRef) {
        public Selection {
            Objects.requireNonNull(kind, "kind");
            if ((kind == SelectionKind.WORK) != (work != null)
                    || (kind == SelectionKind.CLOSED) != (closureRef != null))
                throw new IllegalArgumentException("Context load choice has incompatible fields");
            if (closureRef != null) closureRef = EvidenceDigests.require(closureRef);
        }
    }

    enum Disposition { CANDIDATE, REJECTED, FAILED, CANCELLED, EXPIRED }

    /** Original source facts only; canonical material refs remain in the existing evidence store. */
    record Observation(Disposition disposition, String evidenceRef, String candidateRef, Instant observedAt) {
        public Observation {
            Objects.requireNonNull(disposition, "disposition");
            evidenceRef = EvidenceDigests.require(evidenceRef);
            Objects.requireNonNull(observedAt, "observedAt");
            if ((disposition == Disposition.CANDIDATE) != (candidateRef != null))
                throw new IllegalArgumentException("Only a candidate observation has a candidate reference");
            if (candidateRef != null) candidateRef = EvidenceDigests.require(candidateRef);
        }
    }

    /** Frozen original inbox cause. The payload digest is stored outside this value, never self-referenced. */
    record Wake(int schemaVersion, String runId, String controllerFrameRef, String causeRef, String waitRequestId) {
        public Wake {
            if (schemaVersion != 1) throw new IllegalArgumentException("Unknown Context wake schema");
            UUID.fromString(Objects.requireNonNull(runId, "runId"));
            controllerFrameRef = EvidenceDigests.require(controllerFrameRef);
            causeRef = EvidenceDigests.require(causeRef);
            UUID.fromString(Objects.requireNonNull(waitRequestId, "waitRequestId"));
        }

        /** Exact payload for completeWait(expectedRunId, originalToken, payload). */
        public Map<String, Object> processVariables() { return Map.of("contextWake", this); }
    }
}
