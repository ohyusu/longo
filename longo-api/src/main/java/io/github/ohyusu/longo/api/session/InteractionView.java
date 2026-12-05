package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.time.Instant;
import java.util.*;

/**
 * Current observation of one interaction, its request and disposition. Structural validation grants no authority or execution guarantee.
 */
public final class InteractionView {
    private final InteractionRef interactionRef;
    private final long revision;
    private final String preparedCallRef;
    private final String preparedCallViewRef;
    private final Instant deadline;
    private final State state;
    private final Optional<CommandRef> responseCommandRef;

    private InteractionView(InteractionRef interactionRef, long revision, String preparedCallRef,
            String preparedCallViewRef, Instant deadline, State state, Optional<CommandRef> responseCommandRef) {
        this.interactionRef = Objects.requireNonNull(interactionRef, "interactionRef");
        this.revision = WireScalars.positiveCount(revision, "revision");
        this.preparedCallRef = WireScalars.digest(preparedCallRef, "preparedCallRef");
        this.preparedCallViewRef = WireScalars.digest(preparedCallViewRef, "preparedCallViewRef");
        this.deadline = ObservationValues.instant(deadline);
        this.state = Objects.requireNonNull(state, "state");
        this.responseCommandRef = Objects.requireNonNull(responseCommandRef, "responseCommandRef");
        responseCommandRef.ifPresent(r -> ObservationValues.require(r
            .scope()
            .equals(interactionRef.turnRef().sessionRef().scope())));
    }

    /**
     * Creates an Interaction observation while retaining the original prepared-call and response identities.
     *
     * @param interactionRef complete Interaction identity including Session and Turn
     * @param revision positive authority revision of the observation
     * @param preparedCallRef digest of the original prepared call targeted by approval
     * @param preparedCallViewRef digest of the separately disclosed prepared-call view
     * @param deadline exact microsecond deadline declared for the Interaction
     * @param state current Interaction state at this observation
     * @param responseCommandRef optional responding command in the same authority scope
     * @return immutable Interaction declaration without granting approval authority
     */
    public static InteractionView of(InteractionRef interactionRef, long revision, String preparedCallRef,
            String preparedCallViewRef, Instant deadline, State state, Optional<CommandRef> responseCommandRef) {
        return new InteractionView(interactionRef, revision, preparedCallRef, preparedCallViewRef, deadline, state,
                responseCommandRef);
    }

    /**
     * Returns the complete Interaction identity including its Turn and Session.
     *
     * @return the complete Interaction identity including its Turn and Session
     */
    public InteractionRef interactionRef() {
        return interactionRef;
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
     * Returns the original prepared-call digest targeted by approval.
     *
     * @return the original prepared-call digest targeted by approval
     */
    public String preparedCallRef() {
        return preparedCallRef;
    }

    /**
     * Returns the digest of the separately disclosed prepared-call view.
     *
     * @return the digest of the separately disclosed prepared-call view
     */
    public String preparedCallViewRef() {
        return preparedCallViewRef;
    }

    /**
     * Returns the exact microsecond deadline declared for the Interaction.
     *
     * @return the exact microsecond deadline declared for the Interaction
     */
    public Instant deadline() {
        return deadline;
    }

    /**
     * Returns the Interaction state declared at this observation.
     *
     * @return the Interaction state declared at this observation
     */
    public State state() {
        return state;
    }

    /**
     * Returns the optional original responding command in the same authority scope.
     *
     * @return the optional original responding command in the same authority scope
     */
    public Optional<CommandRef> responseCommandRef() {
        return responseCommandRef;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof InteractionView that && interactionRef.equals(that.interactionRef)
                && revision == that.revision && preparedCallRef.equals(that.preparedCallRef)
                && preparedCallViewRef.equals(that.preparedCallViewRef) && deadline.equals(that.deadline)
                && state.equals(that.state) && responseCommandRef.equals(that.responseCommandRef);
    }

    @Override
    public int hashCode() {
        return Objects.hash(interactionRef, revision, preparedCallRef, preparedCallViewRef, deadline, state,
                responseCommandRef);
    }

    @Override
    public String toString() {
        return "InteractionView[redacted]";
    }

    /**
     * Observed state of the original Interaction.
     */
    public enum State {
        /**
         * The Interaction remains open for a response.
         */
        PENDING,
        /**
         * The Interaction is recorded as approved.
         */
        APPROVED,
        /**
         * The Interaction is recorded as rejected.
         */
        REJECTED,
        /**
         * The Interaction's response window has expired.
         */
        EXPIRED,
        /**
         * The Interaction has been superseded by a later decision or state.
         */
        SUPERSEDED
    }
}
