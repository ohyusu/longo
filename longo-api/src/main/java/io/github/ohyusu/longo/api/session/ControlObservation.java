package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.time.Instant;
import java.util.*;

/**
 * Observation of a control command and its separately recorded application. Structural validation grants no authority or execution guarantee.
 */
public final class ControlObservation {
    private final CommandRef commandRef;
    private final long revision;
    private final CommandReceipt.Result target;
    private final Application application;

    private ControlObservation(CommandRef commandRef, long revision, CommandReceipt.Result target,
            Application application) {
        this.commandRef = Objects.requireNonNull(commandRef, "commandRef");
        this.revision = WireScalars.positiveCount(revision, "revision");
        this.target = Objects.requireNonNull(target, "target");
        this.application = Objects.requireNonNull(application, "application");
        ObservationValues.require(
                target instanceof CommandReceipt.PauseCauseTargeted || target instanceof CommandReceipt.TurnTargeted || target instanceof CommandReceipt.InteractionTargeted
                || target instanceof CommandReceipt.SessionBoundaryTargeted);
        ObservationValues.require(commandRef.scope().equals(ObservationValues.targetScope(target)));
        application.basis().ifPresent(basis -> {
            if (basis == Application.Basis.PAUSE_AUTHORITY_ACK || basis == Application.Basis.PAUSE_AUTHORITY_PRECLUDED)
                ObservationValues.require(target instanceof CommandReceipt.PauseCauseTargeted);
            if (basis == Application.Basis.INTERACTION_ADOPTED || basis == Application.Basis.INTERACTION_PRECLUDED)
                ObservationValues.require(target instanceof CommandReceipt.InteractionTargeted);
        });
    }

    /**
     * Declares control-application knowledge for one original receipt target in the same authority scope.
     *
     * @param commandRef identity of the accepted control command
     * @param revision positive authority revision of this observation
     * @param target original pause cause, Turn, Interaction or Session boundary target
     * @param application application knowledge and its supporting basis
     * @return immutable control observation; receipt admission alone is not application
     */
    public static ControlObservation of(CommandRef commandRef, long revision, CommandReceipt.Result target,
            Application application) {
        return new ControlObservation(commandRef, revision, target, application);
    }

    /**
     * Returns the accepted command identity whose application is observed.
     *
     * @return the accepted command identity whose application is observed
     */
    public CommandRef commandRef() {
        return commandRef;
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
     * Returns the immutable original receipt target of the control command.
     *
     * @return the immutable original receipt target of the control command
     */
    public CommandReceipt.Result target() {
        return target;
    }

    /**
     * Returns the separately observed control-application knowledge.
     *
     * @return the separately observed control-application knowledge
     */
    public Application application() {
        return application;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof ControlObservation that && commandRef.equals(that.commandRef)
                && revision == that.revision && target.equals(that.target) && application.equals(that.application);
    }

    @Override
    public int hashCode() {
        return Objects.hash(commandRef, revision, target, application);
    }

    @Override
    public String toString() {
        return "ControlObservation[redacted]";
    }

    /**
     * Recorded application of an original control command; it is not a new admission decision.
     */
    public static final class Application {
        private final State state;
        private final Optional<String> reasonCode;
        private final Optional<String> diagnosticRef;
        private final Optional<Basis> basis;
        private final Optional<Instant> observedAt;
        private final Optional<String> evidenceRef;

        private Application(State state, Optional<String> reasonCode, Optional<String> diagnosticRef,
                Optional<Basis> basis, Optional<Instant> observedAt, Optional<String> evidenceRef) {
            this.state = Objects.requireNonNull(state, "state");
            this.reasonCode = ObservationValues.ref(reasonCode);
            this.diagnosticRef = ObservationValues.ref(diagnosticRef);
            this.basis = Objects.requireNonNull(basis, "basis");
            this.observedAt = ObservationValues.time(observedAt);
            this.evidenceRef = ObservationValues.digest(evidenceRef);
            boolean definite = state == State.APPLIED || state == State.NOT_APPLIED;
            ObservationValues.require(reasonCode.isPresent() == (state == State.UNKNOWN));
            ObservationValues.require(!diagnosticRef.isPresent() || state == State.UNKNOWN);
            ObservationValues.require(
                    basis.isPresent() == definite && observedAt.isPresent() == definite && evidenceRef.isPresent() == definite);
            basis.ifPresent(value -> ObservationValues.require(value.applied == (state == State.APPLIED)));
        }

        /**
         * Creates application knowledge with fields constrained by its declared state.
         *
         * @param state pending, unknown, applied or not-applied knowledge
         * @param reasonCode reason required exactly for UNKNOWN
         * @param diagnosticRef optional diagnostic locator, permitted only for UNKNOWN
         * @param basis application basis, required exactly for APPLIED or NOT_APPLIED
         * @param observedAt microsecond evidence time, required exactly for a definite state
         * @param evidenceRef supporting evidence digest, required exactly for a definite state
         * @return immutable application declaration
         */
        public static Application of(State state, Optional<String> reasonCode, Optional<String> diagnosticRef,
                Optional<Basis> basis, Optional<Instant> observedAt, Optional<String> evidenceRef) {
            return new Application(state, reasonCode, diagnosticRef, basis, observedAt, evidenceRef);
        }

        /**
         * Returns the declared application-knowledge state.
         *
         * @return the declared application-knowledge state
         */
        public State state() {
            return state;
        }

        /**
         * Returns the reason present exactly when application knowledge is unknown.
         *
         * @return the reason present exactly when application knowledge is unknown
         */
        public Optional<String> reasonCode() {
            return reasonCode;
        }

        /**
         * Returns the optional diagnostic reference for unknown application.
         *
         * @return the optional diagnostic reference for unknown application
         */
        public Optional<String> diagnosticRef() {
            return diagnosticRef;
        }

        /**
         * Returns the supporting basis present exactly for a definite application outcome.
         *
         * @return the supporting basis present exactly for a definite application outcome
         */
        public Optional<Basis> basis() {
            return basis;
        }

        /**
         * Returns the microsecond evidence time present exactly for a definite application outcome.
         *
         * @return the microsecond evidence time present exactly for a definite application outcome
         */
        public Optional<Instant> observedAt() {
            return observedAt;
        }

        /**
         * Returns the evidence digest present exactly for a definite application outcome.
         *
         * @return the evidence digest present exactly for a definite application outcome
         */
        public Optional<String> evidenceRef() {
            return evidenceRef;
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof Application that && state.equals(that.state)
                    && reasonCode.equals(that.reasonCode) && diagnosticRef.equals(that.diagnosticRef)
                    && basis.equals(that.basis) && observedAt.equals(that.observedAt)
                    && evidenceRef.equals(that.evidenceRef);
        }

        @Override
        public int hashCode() {
            return Objects.hash(state, reasonCode, diagnosticRef, basis, observedAt, evidenceRef);
        }

        @Override
        public String toString() {
            return "Application[redacted]";
        }

        /**
         * Declares that control application is still pending.
         *
         * @return pending application with no definite evidence fields
         */
        public static Application pending() {
            return of(State.PENDING, Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
                    Optional.empty());
        }

        /**
         * Declares that application cannot currently be established.
         *
         * @param reason opaque reason identifying the uncertainty
         * @param diagnostic optional diagnostic reference; it grants no disclosure authority
         * @return unknown application declaration
         */
        public static Application unknown(String reason, Optional<String> diagnostic) {
            return of(State.UNKNOWN, Optional.of(reason), diagnostic, Optional.empty(), Optional.empty(),
                    Optional.empty());
        }

        /**
         * Declares application on a basis whose outcome is applied.
         *
         * @param basis basis classified as applied
         * @param at microsecond time of the supporting observation
         * @param evidence digest of the supporting application evidence
         * @return applied declaration without changing the original receipt
         */
        public static Application applied(Basis basis, Instant at, String evidence) {
            return of(State.APPLIED, Optional.empty(), Optional.empty(), Optional.of(basis), Optional.of(at),
                    Optional.of(evidence));
        }

        /**
         * Declares non-application on a basis whose outcome is not applied.
         *
         * @param basis basis classified as not applied
         * @param at microsecond time of the supporting observation
         * @param evidence digest of the supporting non-application evidence
         * @return not-applied declaration without replacing the original command
         */
        public static Application notApplied(Basis basis, Instant at, String evidence) {
            return of(State.NOT_APPLIED, Optional.empty(), Optional.empty(), Optional.of(basis), Optional.of(at),
                    Optional.of(evidence));
        }

        /**
         * Knowledge of whether the accepted control command was applied.
         */
        public enum State {
            /**
             * Application is pending and no definite outcome is declared.
             */
            PENDING,
            /**
             * Application is unknown for the declared reason.
             */
            UNKNOWN,
            /**
             * The recorded basis declares that application occurred.
             */
            APPLIED,
            /**
             * The recorded basis declares that application did not occur.
             */
            NOT_APPLIED
        }

        /**
         * Closed evidence bases that determine the declared application outcome.
         */
        public enum Basis {
            /**
             * An atomic Session transition supplies the application basis.
             */
            SESSION_ATOMIC(true),
            /**
             * The control authority acknowledged application.
             */
            CONTROL_AUTHORITY_ACK(true),
            /**
             * The pause authority acknowledged the targeted cause operation.
             */
            PAUSE_AUTHORITY_ACK(true),
            /**
             * The pause authority established that the targeted cause operation was precluded.
             */
            PAUSE_AUTHORITY_PRECLUDED(false),
            /**
             * The Interaction authority adopted the response.
             */
            INTERACTION_ADOPTED(true),
            /**
             * The target closed without the control operation ever being claimed.
             */
            NEVER_CLAIMED_CLOSED(false),
            /**
             * The immutable target state precluded application.
             */
            IMMUTABLE_TARGET_PRECLUDED(false),
            /**
             * The Interaction state precluded adoption of the response.
             */
            INTERACTION_PRECLUDED(false);
            private final boolean applied;

            Basis(boolean applied) {
                this.applied = applied;
            }
        }
    }
}
