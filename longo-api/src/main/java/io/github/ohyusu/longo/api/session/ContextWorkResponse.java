package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.api.wire.ContextWorkCodec;
import java.time.Instant;
import java.util.*;

/** Original preparation observation. Execution, candidate availability and Step adoption are distinct facts. */
public record ContextWorkResponse(ReadCut readCut, CommandReceipt preparation, ContextPreparationRequest request,
        long workRevision, Instant deadline, Execution execution, Optional<String> sourceManifestRef,
        Optional<Candidate> candidate, List<ModelAttempt> modelAttempts, Optional<AttemptObservation> attemptObservation, List<Adoption> adoptions,
        Optional<String> failureCode) {
    /** Preparation execution knowledge, separate from candidate availability and adoption. */
    public enum Execution {
        /** The original preparation is waiting to execute. */
        QUEUED,
        /** The original preparation is executing. */
        RUNNING,
        /** Preparation produced its candidate; later adoption remains a separate decision. */
        SUCCEEDED,
        /** Preparation failed with a retained failure classification. */
        FAILED,
        /** Preparation was cancelled; this is not proof that an external operation stopped. */
        CANCELLED
    }
    /** Availability classification of the exact retained preparation candidate. */
    public enum CandidateState {
        /** Candidate is available at this observation, subject to the separate adoption checks. */
        AVAILABLE,
        /** A later context state superseded this candidate. */
        SUPERSEDED,
        /** The candidate validity deadline has elapsed. */
        EXPIRED,
        /** The authority invalidated this candidate. */
        INVALIDATED
    }
    /**
     * Validates one original preparation observation against its accepted request, profile and read cut.
     * Execution success requires an associated candidate; summary attempts retain their original accounting.
     * Candidate availability and recorded Step adoptions remain distinct facts.
     *
     * @param readCut non-null authority observation covering the work revision
     * @param preparation original accepted PREPARE_CONTEXT receipt
     * @param request exact original preparation intent
     * @param workRevision positive revision of this preparation work
     * @param deadline original effective microsecond-aligned deadline within the admitted request bound
     * @param execution non-null preparation execution classification
     * @param sourceManifestRef optional digest of the exact source manifest
     * @param candidate optional immutable candidate associated with the source and base context
     * @param modelAttempts bounded distinct original model-attempt observations; empty for retrieval
     * @param attemptObservation attempt-state fingerprint for summary, absent for retrieval
     * @param adoptions bounded distinct Step adoptions in the original Session
     * @param failureCode opaque failure classification present exactly for FAILED or CANCELLED execution
     * @throws NullPointerException if a required value or collection member is null
     * @throws IllegalArgumentException if identities, original profile limits, revisions, deadlines or result associations disagree
     */
    public ContextWorkResponse {
        Objects.requireNonNull(readCut); Objects.requireNonNull(preparation); Objects.requireNonNull(request);
        WireScalars.positiveCount(workRevision, "workRevision"); WireScalars.microInstant(deadline); Objects.requireNonNull(execution);
        sourceManifestRef = Objects.requireNonNull(sourceManifestRef).map(v -> WireScalars.digest(v, "sourceManifestRef"));
        candidate = Objects.requireNonNull(candidate); modelAttempts = List.copyOf(modelAttempts);
        attemptObservation = Objects.requireNonNull(attemptObservation); adoptions = List.copyOf(adoptions);
        failureCode = Objects.requireNonNull(failureCode).map(v -> WireScalars.opaqueRef(v, "failureCode"));
        if (!(preparation.result() instanceof CommandReceipt.ContextWorkAccepted accepted)
                || preparation.kind() != CommandReceipt.Kind.PREPARE_CONTEXT) throw new IllegalArgumentException("Not an original Context preparation");
        if (!accepted.originTurn().equals(request.originTurn()) || accepted.kind() != request.kind()
                || accepted.expectedContextRevision() != request.expectedContextRevision()
                || accepted.expectedHistoryHead() != request.expectedHistoryHead()
                || !readCut.scope().equals(preparation.commandRef().scope()) || workRevision > readCut.revision()
                || preparation.admittedRevision() > workRevision || deadline.isBefore(preparation.acceptedAt())
                || request.deadline().filter(v -> deadline.isAfter(v)).isPresent()) throw new IllegalArgumentException("Context work association mismatch");
        preparation.effectiveProfile().value().contextCapabilities().ifPresent(capabilities -> {
            if (!capabilities.supports(request.kind(), request.policyId()))
                throw new IllegalArgumentException("Context policy is not declared by the original profile");
        });
        var limits = preparation.effectiveProfile().value().limits().context().orElseThrow();
        if (request instanceof ContextPreparationRequest.Summary summary && summary.maxSummaryCharacters() > limits.maxSummaryCharacters()
                || request instanceof ContextPreparationRequest.Retrieval retrieval && (retrieval.query().length() > limits.maxQueryCharacters() || retrieval.maxItems() > limits.maxRetrievalItems())) throw new IllegalArgumentException("Context request exceeds original profile");
        if (modelAttempts.size() > limits.maxModelAttemptsPerPreparation() || adoptions.size() > limits.maxAdoptionsPerPreparation()
                || modelAttempts.stream().map(ModelAttempt::attemptId).distinct().count() != modelAttempts.size()) throw new IllegalArgumentException("Context observation bound");
        if (request.kind() == ContextPreparationRequest.Kind.RETRIEVAL) {
            if (!modelAttempts.isEmpty() || attemptObservation.isPresent()) throw new IllegalArgumentException("Retrieval has no model call");
        } else if (attemptObservation.isEmpty()
                || !attemptObservation.orElseThrow().stateRef().equals(ContextWorkCodec.attemptStateRef(accepted, modelAttempts))) {
            throw new IllegalArgumentException("Model attempt observation association mismatch");
        }
        if (candidate.isPresent()) {
            Candidate c = candidate.orElseThrow();
            if (execution != Execution.SUCCEEDED || sourceManifestRef.isEmpty()
                    || !c.sourceManifestRef().equals(sourceManifestRef.orElseThrow())
                    || c.baseContextRevision() != request.expectedContextRevision()
                    || c.expiresAt().isBefore(preparation.acceptedAt())) throw new IllegalArgumentException("Candidate source mismatch");
        }
        if (execution == Execution.SUCCEEDED && request.kind() == ContextPreparationRequest.Kind.SUMMARY && modelAttempts.stream().noneMatch(a -> a.responseRef().isPresent())) throw new IllegalArgumentException("Successful summary has no model response evidence");
        if (execution == Execution.SUCCEEDED && candidate.isEmpty()) throw new IllegalArgumentException("Successful preparation has no candidate");
        if ((execution == Execution.FAILED || execution == Execution.CANCELLED) != failureCode.isPresent()) throw new IllegalArgumentException("Context failure classification mismatch");
        var steps = new HashSet<String>();
        for (Adoption a : adoptions) {
            if (candidate.isEmpty() || !a.turn().sessionRef().equals(request.originTurn().sessionRef())
                    || a.contextRevision() <= request.expectedContextRevision()
                    || !steps.add(a.stepRef())) throw new IllegalArgumentException("Context adoption association mismatch");
        }
    }
    /**
     * Retains a prepared candidate and its immutable source binding; it is not an adoption permit.
     *
     * @param materialRef digest of the exact candidate bytes
     * @param sourceManifestRef digest of the exact source manifest
     * @param baseContextRevision nonnegative context revision from which the candidate was prepared
     * @param expiresAt microsecond-aligned candidate expiry
     * @param state non-null current availability classification
     */
    public record Candidate(String materialRef, String sourceManifestRef, long baseContextRevision,
            Instant expiresAt, CandidateState state) {
        /**
         * Validates candidate/source digests, unsigned base revision and expiry shape.
         *
         * @param materialRef digest of the exact candidate bytes
         * @param sourceManifestRef digest of the exact source manifest
         * @param baseContextRevision nonnegative context revision from which the candidate was prepared
         * @param expiresAt microsecond-aligned candidate expiry
         * @param state non-null current availability classification
         * @throws NullPointerException if a required value is null
         * @throws IllegalArgumentException if a digest, coordinate or timestamp is invalid
         */
        public Candidate { materialRef = WireScalars.digest(materialRef, "candidateMaterialRef"); sourceManifestRef = WireScalars.digest(sourceManifestRef, "sourceManifestRef"); WireScalars.wideUInt(baseContextRevision, "baseContextRevision"); WireScalars.microInstant(expiresAt); Objects.requireNonNull(state); }
        @Override public String toString() { return "ContextCandidate[redacted]"; }
    }
    /** Actual model-attempt facts. Missing response or incomplete usage must not be read as zero cost. */
    public record ModelAttempt(String attemptId, String requestRef, Optional<String> responseRef, ModelUsage usage) {
        /**
         * Validates original request/response identities while preserving the supplied usage knowledge.
         *
         * @param attemptId opaque original physical-attempt identifier
         * @param requestRef digest of the original model request material
         * @param responseRef optional digest of its recorded model response
         * @param usage non-null usage observation, including any incompleteness
         * @throws NullPointerException if a required value is null
         * @throws IllegalArgumentException if an identifier or digest is invalid
         */
        public ModelAttempt { attemptId = WireScalars.opaqueRef(attemptId, "attemptId"); requestRef = WireScalars.digest(requestRef, "requestRef"); responseRef = Objects.requireNonNull(responseRef).map(v -> WireScalars.digest(v, "responseRef")); Objects.requireNonNull(usage); }
        @Override public String toString() { return "ContextModelAttempt[redacted]"; }
    }
    /**
     * Fingerprint of the observed original-call attempt facts, independent of the Session journal cut.
     * This is neither a readable material reference nor a monotonic revision. Observation time may
     * move backwards with the Host clock and is not an ordering authority.
     */
    public record AttemptObservation(String stateRef, Instant observedAt) {
        /**
         * Retains a fingerprint of original attempt facts and the Host observation time.
         * The fingerprint is not a monotonic revision or separately readable material reference.
         *
         * @param stateRef digest-shaped original-attempt-state fingerprint
         * @param observedAt microsecond-aligned Host observation instant, not an ordering authority
         * @throws IllegalArgumentException if the fingerprint or instant is invalid
         */
        public AttemptObservation {
            stateRef = WireScalars.digest(stateRef, "attemptStateRef");
            WireScalars.microInstant(observedAt);
        }
        @Override public String toString() { return "ContextAttemptObservation[redacted]"; }
    }
    /** Future legal driver may adopt after normal origin completion; origin cost identity does not move. */
    public record Adoption(TurnRef turn, RunId runId, TurnId providerTurnId, String stepRef, long contextRevision, Instant at) {
        /**
         * Validates the original consuming Step identities and positive adopted context revision.
         *
         * @param turn non-null consuming Turn in the original Session
         * @param runId non-null consuming Run identity
         * @param providerTurnId non-null provider logical-call identity
         * @param stepRef digest of the original consuming Step
         * @param contextRevision positive context revision recorded for this adoption
         * @param at original microsecond-aligned adoption instant
         * @throws NullPointerException if a required identity is null
         * @throws IllegalArgumentException if a digest, revision or instant is invalid
         */
        public Adoption { Objects.requireNonNull(turn); Objects.requireNonNull(runId); Objects.requireNonNull(providerTurnId); stepRef = WireScalars.digest(stepRef, "stepRef"); WireScalars.positiveCount(contextRevision, "contextRevision"); WireScalars.microInstant(at); }
        @Override public String toString() { return "ContextAdoption[redacted]"; }
    }
    @Override public String toString() { return "ContextWorkResponse[redacted]"; }
}
