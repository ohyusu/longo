package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.*;

/**
 * Observation of one operation occurrence and its recorded effect and dispatch knowledge. Structural validation grants no authority or execution guarantee.
 */
public final class EffectObservation {
    private final OperationRef operationRef;
    private final long revision;
    private final EffectKind effectKind;
    private final EffectKnowledge effectKnowledge;
    private final DispatchKnowledge dispatchKnowledge;
    private final List<String> evidenceRefs;

    private EffectObservation(OperationRef operationRef, long revision, EffectKind effectKind,
            EffectKnowledge effectKnowledge, DispatchKnowledge dispatchKnowledge, List<String> evidenceRefs) {
        this.operationRef = Objects.requireNonNull(operationRef, "operationRef");
        this.revision = WireScalars.positiveCount(revision, "revision");
        this.effectKind = Objects.requireNonNull(effectKind, "effectKind");
        this.effectKnowledge = Objects.requireNonNull(effectKnowledge, "effectKnowledge");
        this.dispatchKnowledge = Objects.requireNonNull(dispatchKnowledge, "dispatchKnowledge");
        this.evidenceRefs = ObservationValues
            .list(evidenceRefs, 0, 64)
            .stream()
            .map(v -> WireScalars.digest(v, "evidenceRef"))
            .toList();
        ObservationValues.require(effectKnowledge == EffectKnowledge.UNKNOWN || !this.evidenceRefs.isEmpty());
        ObservationValues.unique(this.evidenceRefs);
    }

    /**
     * Creates an effect observation with unique evidence digests and evidence required for definite effect knowledge.
     *
     * @param operationRef original operation identity and authority scope
     * @param revision positive authority revision of this observation
     * @param effectKind read, write or external-work classification
     * @param effectKnowledge applied, not-applied or unknown effect outcome
     * @param dispatchKnowledge dispatch progress independently reported from effect outcome
     * @param evidenceRefs up to 64 unique evidence digests; nonempty for a definite effect outcome
     * @return immutable effect observation
     */
    public static EffectObservation of(OperationRef operationRef, long revision, EffectKind effectKind,
            EffectKnowledge effectKnowledge, DispatchKnowledge dispatchKnowledge, List<String> evidenceRefs) {
        return new EffectObservation(operationRef, revision, effectKind, effectKnowledge, dispatchKnowledge,
                evidenceRefs);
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
     * Returns the positive authority revision of this observation.
     *
     * @return the positive authority revision of this observation
     */
    public long revision() {
        return revision;
    }

    /**
     * Returns the operation's read, write or external-work classification.
     *
     * @return the operation's read, write or external-work classification
     */
    public EffectKind effectKind() {
        return effectKind;
    }

    /**
     * Returns the declared effect outcome, separate from dispatch progress.
     *
     * @return the declared effect outcome, separate from dispatch progress
     */
    public EffectKnowledge effectKnowledge() {
        return effectKnowledge;
    }

    /**
     * Returns the declared dispatch progress, separate from the effect outcome.
     *
     * @return the declared dispatch progress, separate from the effect outcome
     */
    public DispatchKnowledge dispatchKnowledge() {
        return dispatchKnowledge;
    }

    /**
     * Returns the immutable distinct evidence digests supporting the declared effect knowledge.
     *
     * @return the immutable distinct evidence digests supporting the declared effect knowledge
     */
    public List<String> evidenceRefs() {
        return evidenceRefs;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof EffectObservation that && operationRef.equals(that.operationRef)
                && revision == that.revision && effectKind.equals(that.effectKind)
                && effectKnowledge.equals(that.effectKnowledge) && dispatchKnowledge.equals(that.dispatchKnowledge)
                && evidenceRefs.equals(that.evidenceRefs);
    }

    @Override
    public int hashCode() {
        return Objects.hash(operationRef, revision, effectKind, effectKnowledge, dispatchKnowledge, evidenceRefs);
    }

    @Override
    public String toString() {
        return "EffectObservation[redacted]";
    }

    /**
     * Kind of operation whose effects are observed.
     */
    public enum EffectKind {
        /**
         * An operation that reads from its target.
         */
        READ,
        /**
         * An operation that writes to its target.
         */
        WRITE,
        /**
         * Work performed outside the local execution boundary.
         */
        EXTERNAL_WORK
    }

    /**
     * Declared knowledge of the effect, separate from transport or dispatch progress.
     */
    public enum EffectKnowledge {
        /**
         * Supporting evidence declares that the effect was applied.
         */
        APPLIED,
        /**
         * Supporting evidence declares that the effect was not applied.
         */
        NOT_APPLIED,
        /**
         * Available evidence does not establish the effect outcome.
         */
        UNKNOWN
    }

    /**
     * Declared progress of dispatch, without implying an effect outcome.
     */
    public enum DispatchKnowledge {
        /**
         * The operation is declared not to have been dispatched.
         */
        NOT_DISPATCHED,
        /**
         * The dispatched operation remains in flight.
         */
        IN_FLIGHT,
        /**
         * Dispatch may have occurred and its outcome is unresolved.
         */
        MAY_HAVE_DISPATCHED,
        /**
         * Dispatch was acknowledged; this alone does not establish an applied effect.
         */
        ACKNOWLEDGED
    }
}
