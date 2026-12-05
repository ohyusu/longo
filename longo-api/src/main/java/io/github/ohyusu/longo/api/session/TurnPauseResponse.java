package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Ordinary-admission observation for one Turn.
 *
 * <p>The read cut covers the Session control prefix only; compare the source's
 * state reference as well when comparing gate states. A source lease can settle
 * without changing either the Session revision or cause revision. Releasing a
 * USER cause never clears a stopping or terminal state.</p>
 *
 * @param readCut Session authority control prefix and disclosure view
 * @param turnRef complete Turn identity within the cut's scope
 * @param gate observed ordinary-admission gate
 * @param activeCauses immutable copy of up to 1024 unique USER cause references for this Turn
 * @param systemBlocked whether a system cause independently blocks ordinary admission
 * @param source source identity and state fingerprint for the gate observation
 */
public record TurnPauseResponse(ReadCut readCut, TurnRef turnRef, Gate gate,
        List<PauseCauseRef> activeCauses, boolean systemBlocked, Source source) {
    /**
     * Copies the cause list and validates Turn, scope and gate consistency.
     *
     * <p>This value declares an observation; constructing it does not pause or resume work.</p>
     *
     * @param readCut Session authority control prefix and disclosure view
     * @param turnRef complete Turn identity within the cut's scope
     * @param gate observed ordinary-admission gate
     * @param activeCauses immutable copy of up to 1024 unique USER cause references for this Turn
     * @param systemBlocked whether a system cause independently blocks ordinary admission
     * @param source source identity and state fingerprint for the gate observation
     */
    public TurnPauseResponse {
        Objects.requireNonNull(readCut, "readCut"); Objects.requireNonNull(turnRef, "turnRef");
        Objects.requireNonNull(gate, "gate"); Objects.requireNonNull(source, "source");
        ObservationValues.scope(turnRef.sessionRef().scope(), readCut);
        activeCauses = ObservationValues.list(activeCauses, 0, 1024);
        ObservationValues.unique(activeCauses);
        for (PauseCauseRef cause : activeCauses) ObservationValues.require(cause.turnRef().equals(turnRef));
        ObservationValues.require(gate != Gate.OPEN || activeCauses.isEmpty() && !systemBlocked);
        ObservationValues.require((gate != Gate.PAUSED && gate != Gate.PAUSE_REQUESTED) || !activeCauses.isEmpty() || systemBlocked);
    }
    /**
     * Observed ordinary-admission state, separate from command acceptance.
     */
    public enum Gate { /** Ordinary admission is open with no active USER cause or system block. */ OPEN, /** Admission is held while source settlement is still pending. */ PAUSE_REQUESTED, /** The pause is observed as settled at the declared source state. */ PAUSED, /** Termination is in progress and releasing a USER cause cannot reopen admission. */ STOPPING, /** The Turn has terminated; this gate cannot be reopened by resume. */ TERMINAL }
    /**
     * Identifies the source state behind an ordinary-admission observation.
     *
     * <p>The state fingerprint excludes {@code observedAt}. It is not a public-material
     * disclosure capability and does not by itself establish authorization.</p>
     *
     * @param kind authority or execution source that supplied the gate state
     * @param causeRevision nonnegative revision of the source's pause-cause state
     * @param observedAt source observation time at microsecond precision
     * @param stateRef digest fingerprint of gate state, excluding the observation time
     * @param executionRef absent for Session authority, otherwise the matching local or CF execution identity
     */
    public record Source(Kind kind, long causeRevision, Instant observedAt, String stateRef,
                         Optional<TurnView.ExecutionRef> executionRef) {
        /**
         * Validates source kind, revision, timestamp, fingerprint and execution-kind association.
         *
         * @param kind authority or execution source that supplied the gate state
         * @param causeRevision nonnegative revision of the source's pause-cause state
         * @param observedAt source observation time at microsecond precision
         * @param stateRef digest fingerprint of gate state, excluding the observation time
         * @param executionRef absent for Session authority, otherwise the matching local or CF execution identity
         */
        public Source {
            Objects.requireNonNull(kind, "kind"); WireScalars.wideUInt(causeRevision, "causeRevision");
            WireScalars.microInstant(Objects.requireNonNull(observedAt, "observedAt"));
            stateRef = WireScalars.digest(stateRef, "stateRef");
            Objects.requireNonNull(executionRef, "executionRef");
            ObservationValues.require((kind == Kind.SESSION_AUTHORITY) == executionRef.isEmpty());
            executionRef.ifPresent(ref -> ObservationValues.require(ref.kind() ==
                (kind == Kind.LOCAL_RUN ? TurnView.ExecutionRef.Kind.LOCAL : TurnView.ExecutionRef.Kind.CF_DURABLE)));
        }
        /**
         * Source domains that can supply an ordinary-admission gate observation.
         */
        public enum Kind { /** Session authority observation without a bound execution identity. */ SESSION_AUTHORITY, /** Observation from the bound local execution. */ LOCAL_RUN, /** Observation from the bound Compileflow durable execution. */ CF_RUN }
    }
    @Override public String toString() { return "TurnPauseResponse[redacted]"; }
}
