package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Public effect evidence view. Source references grant no disclosure or execution authority.
 */
public final class EffectEvidence {
    /**
     * Wire schema identifying this public effect-evidence material.
     */
    public static final String SCHEMA = "compileflow-agent.effect-evidence/v1";

    /**
     * Evidence source that constrains the effect and dispatch knowledge being declared.
     */
    public enum Basis {
        /**
         * A read result supports an applied READ effect.
         */
        READ_RESULT,
        /**
         * A pre-dispatch decision supports a READ that was not dispatched and not applied.
         */
        PRE_DISPATCH_DECISION,
        /**
         * An original permanent target receipt states independent WRITE effect knowledge.
         * A retained handler result can coexist with NOT_APPLIED or UNKNOWN target knowledge.
         */
        TARGET_RECEIPT,
        /**
         * Native dispatch evidence leaves the effect outcome unknown.
         */
        NATIVE_DISPATCH
    }

    private final OperationRef operationRef;
    private final EffectObservation.EffectKind effectKind;
    private final EffectObservation.EffectKnowledge effectKnowledge;
    private final EffectObservation.DispatchKnowledge dispatchKnowledge;
    private final Basis basis;
    private final List<String> sourceRefs;
    private final Instant observedAt;

    private EffectEvidence(OperationRef operationRef, EffectObservation.EffectKind effectKind,
            EffectObservation.EffectKnowledge effectKnowledge, EffectObservation.DispatchKnowledge dispatchKnowledge,
            Basis basis, List<String> sourceRefs, Instant observedAt) {
        this.operationRef = Objects.requireNonNull(operationRef, "operationRef");
        this.effectKind = Objects.requireNonNull(effectKind, "effectKind");
        this.effectKnowledge = Objects.requireNonNull(effectKnowledge, "effectKnowledge");
        this.dispatchKnowledge = Objects.requireNonNull(dispatchKnowledge, "dispatchKnowledge");
        this.basis = Objects.requireNonNull(basis, "basis");
        this.sourceRefs = ObservationValues
            .list(sourceRefs, 1, 64)
            .stream()
            .map(value -> WireScalars.digest(value, "sourceRef"))
            .toList();
        ObservationValues.unique(this.sourceRefs);
        this.observedAt = Objects.requireNonNull(observedAt, "observedAt");
        WireScalars.microInstant(observedAt);
        boolean valid = switch (basis) {
            case TARGET_RECEIPT -> effectKind == EffectObservation.EffectKind.WRITE;
            case READ_RESULT -> effectKind == EffectObservation.EffectKind.READ
                    && effectKnowledge == EffectObservation.EffectKnowledge.APPLIED;
            case PRE_DISPATCH_DECISION -> effectKind == EffectObservation.EffectKind.READ
                    && effectKnowledge == EffectObservation.EffectKnowledge.NOT_APPLIED
                    && dispatchKnowledge == EffectObservation.DispatchKnowledge.NOT_DISPATCHED;
            case NATIVE_DISPATCH -> effectKnowledge == EffectObservation.EffectKnowledge.UNKNOWN;
        };
        if (!valid) {
            throw new IllegalArgumentException("Effect evidence basis contradicts declared knowledge");
        }
    }

    /**
     * Creates bounded effect evidence and rejects a basis that contradicts the declared knowledge.
     *
     * @param operationRef scoped identity of the original operation
     * @param effectKind read, write or external-work classification
     * @param effectKnowledge declared effect outcome, constrained by the basis
     * @param dispatchKnowledge declared dispatch progress, independent of effect completion
     * @param basis source category supporting the declared knowledge
     * @param sourceRefs one to 64 distinct supporting source digests
     * @param observedAt microsecond time at which the evidence was observed
     * @return immutable public evidence declaration; references grant no authority
     */
    public static EffectEvidence of(OperationRef operationRef, EffectObservation.EffectKind effectKind,
            EffectObservation.EffectKnowledge effectKnowledge, EffectObservation.DispatchKnowledge dispatchKnowledge,
            Basis basis, List<String> sourceRefs, Instant observedAt) {
        return new EffectEvidence(operationRef, effectKind, effectKnowledge, dispatchKnowledge, basis, sourceRefs,
                observedAt);
    }

    /**
     * Returns the wire schema identifying effect-evidence material.
     *
     * @return the wire schema identifying effect-evidence material
     */
    public String schema() {
        return SCHEMA;
    }

    /**
     * Returns the original scoped operation identity.
     *
     * @return the original scoped operation identity
     */
    public OperationRef operationRef() {
        return operationRef;
    }

    /**
     * Returns the operation's read, write or external-work classification.
     *
     * @return the operation's read, write or external-work classification
     */
    public EffectObservation.EffectKind effectKind() {
        return effectKind;
    }

    /**
     * Returns the effect outcome declared by this evidence.
     *
     * @return the effect outcome declared by this evidence
     */
    public EffectObservation.EffectKnowledge effectKnowledge() {
        return effectKnowledge;
    }

    /**
     * Returns the dispatch knowledge declared separately from the effect outcome.
     *
     * @return the dispatch knowledge declared separately from the effect outcome
     */
    public EffectObservation.DispatchKnowledge dispatchKnowledge() {
        return dispatchKnowledge;
    }

    /**
     * Returns the evidence source category supporting the declaration.
     *
     * @return the evidence source category supporting the declaration
     */
    public Basis basis() {
        return basis;
    }

    /**
     * Returns the immutable list of distinct supporting source digests.
     *
     * @return the immutable list of distinct supporting source digests
     */
    public List<String> sourceRefs() {
        return sourceRefs;
    }

    /**
     * Returns the microsecond observation time of the evidence.
     *
     * @return the microsecond observation time of the evidence
     */
    public Instant observedAt() {
        return observedAt;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof EffectEvidence that && operationRef.equals(that.operationRef)
                && effectKind == that.effectKind && effectKnowledge == that.effectKnowledge
                && dispatchKnowledge == that.dispatchKnowledge && basis == that.basis
                && sourceRefs.equals(that.sourceRefs) && observedAt.equals(that.observedAt);
    }

    @Override
    public int hashCode() {
        return Objects.hash(operationRef, effectKind, effectKnowledge, dispatchKnowledge, basis, sourceRefs, observedAt);
    }

    @Override
    public String toString() {
        return "EffectEvidence[redacted]";
    }
}
