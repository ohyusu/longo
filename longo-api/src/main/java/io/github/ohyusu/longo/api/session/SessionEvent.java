package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.*;

/**
 * An immutable event observation with a sequence, authority revision and typed subject.
 *
 * <p>The sequence orders the event stream; the revision identifies the authority
 * prefix to which the observation belongs. Neither the event kind nor constructing
 * this value establishes business success, effect application or current permission.</p>
 */
public final class SessionEvent {
    private final long sequence;
    private final long revision;
    private final Kind kind;
    private final Subject subject;
    private final String observationRef;

    private SessionEvent(long sequence, long revision, Kind kind, Subject subject, String observationRef) {
        this.sequence = WireScalars.positiveCount(sequence, "sequence");
        this.revision = WireScalars.positiveCount(revision, "revision");
        this.kind = Objects.requireNonNull(kind, "kind");
        this.subject = Objects.requireNonNull(subject, "subject");
        ObservationValues.require(
                switch (kind) {
                    case COMMAND_ADMITTED, CONTROL_OBSERVED -> subject.type() == Subject.Type.COMMAND;
                    case TURN_OBSERVED -> subject.type() == Subject.Type.TURN;
                    case INTERACTION_OBSERVED -> subject.type() == Subject.Type.INTERACTION;
                    case SESSION_BOUNDARY -> subject.type() == Subject.Type.SESSION;
                    case EFFECT_OBSERVED, DELIVERY_OBSERVED -> true;
                });
        this.observationRef = WireScalars.opaqueRef(observationRef, "observationRef");
    }

    /**
     * Creates an event and checks that its kind accepts the supplied subject type.
     *
     * @param sequence positive sequence in the enclosing Session event stream
     * @param revision positive authority revision observed by this event
     * @param kind event category
     * @param subject exact typed subject of the observation
     * @param observationRef opaque reference to the associated observation
     * @return immutable event declaration
     */
    public static SessionEvent of(long sequence, long revision, Kind kind, Subject subject, String observationRef) {
        return new SessionEvent(sequence, revision, kind, subject, observationRef);
    }

    /**
     * Returns the event's position within its Session event stream.
     *
     * @return positive event sequence
     */
    public long sequence() {
        return sequence;
    }

    /**
     * Returns the authority revision associated with this event.
     *
     * @return positive observed revision
     */
    public long revision() {
        return revision;
    }

    /**
     * Returns the category of observation carried by the event.
     *
     * @return event kind
     */
    public Kind kind() {
        return kind;
    }

    /**
     * Returns the exact typed subject identified by this event.
     *
     * @return immutable subject identity
     */
    public Subject subject() {
        return subject;
    }

    /**
     * Returns the opaque reference to the observation associated with this event.
     *
     * @return observation reference
     */
    public String observationRef() {
        return observationRef;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof SessionEvent that && sequence == that.sequence && revision == that.revision
                && kind.equals(that.kind) && subject.equals(that.subject) && observationRef.equals(that.observationRef);
    }

    @Override
    public int hashCode() {
        return Objects.hash(sequence, revision, kind, subject, observationRef);
    }

    @Override
    public String toString() {
        return "SessionEvent[redacted]";
    }

    /**
     * Categories of admitted commands and subsequent observations.
     */
    public enum Kind {
        /** An original command admission was observed, without implying execution completion. */ COMMAND_ADMITTED,
        /** A control observation was associated with its original command. */ CONTROL_OBSERVED,
        /** A Turn observation changed at the declared authority revision. */ TURN_OBSERVED,
        /** An interaction observation changed at the declared authority revision. */ INTERACTION_OBSERVED,
        /** A Session lifecycle boundary was observed. */ SESSION_BOUNDARY,
        /** Effect knowledge was observed; the category alone does not mean applied. */ EFFECT_OBSERVED,
        /** Delivery knowledge was observed; the category alone does not mean delivered. */ DELIVERY_OBSERVED
    }

    /**
     * A closed union identifying exactly one command, Turn, interaction or Session.
     *
     * <p>Only the reference selected by {@link Type} is present. Identity association
     * is structural and does not establish existence or authorization.</p>
     */
    public static final class Subject {
        private final Type type;
        private final Optional<CommandRef> commandRef;
        private final Optional<TurnRef> turnRef;
        private final Optional<InteractionRef> interactionRef;
        private final Optional<SessionRef> sessionRef;

        private Subject(Type type, Optional<CommandRef> commandRef, Optional<TurnRef> turnRef,
                Optional<InteractionRef> interactionRef, Optional<SessionRef> sessionRef) {
            this.type = Objects.requireNonNull(type, "type");
            this.commandRef = Objects.requireNonNull(commandRef, "commandRef");
            this.turnRef = Objects.requireNonNull(turnRef, "turnRef");
            this.interactionRef = Objects.requireNonNull(interactionRef, "interactionRef");
            this.sessionRef = Objects.requireNonNull(sessionRef, "sessionRef");
            ObservationValues.require(commandRef.isPresent() == (type == Type.COMMAND));
            ObservationValues.require(turnRef.isPresent() == (type == Type.TURN));
            ObservationValues.require(interactionRef.isPresent() == (type == Type.INTERACTION));
            ObservationValues.require(sessionRef.isPresent() == (type == Type.SESSION));
        }

        /**
         * Creates a subject with exactly the reference required by its discriminator.
         *
         * @param type selected identity kind
         * @param commandRef command identity, present exactly for COMMAND
         * @param turnRef Turn identity, present exactly for TURN
         * @param interactionRef interaction identity, present exactly for INTERACTION
         * @param sessionRef Session identity, present exactly for SESSION
         * @return validated subject identity
         */
        public static Subject of(Type type, Optional<CommandRef> commandRef, Optional<TurnRef> turnRef,
                Optional<InteractionRef> interactionRef, Optional<SessionRef> sessionRef) {
            return new Subject(type, commandRef, turnRef, interactionRef, sessionRef);
        }

        /**
         * Returns which reference is present in this subject.
         *
         * @return subject discriminator
         */
        public Type type() {
            return type;
        }

        /**
         * Returns this subject's command identity when selected.
         *
         * @return command reference for COMMAND, otherwise empty
         */
        public Optional<CommandRef> commandRef() {
            return commandRef;
        }

        /**
         * Returns this subject's Turn identity when selected.
         *
         * @return Turn reference for TURN, otherwise empty
         */
        public Optional<TurnRef> turnRef() {
            return turnRef;
        }

        /**
         * Returns this subject's interaction identity when selected.
         *
         * @return interaction reference for INTERACTION, otherwise empty
         */
        public Optional<InteractionRef> interactionRef() {
            return interactionRef;
        }

        /**
         * Returns this subject's Session identity when selected.
         *
         * @return Session reference for SESSION, otherwise empty
         */
        public Optional<SessionRef> sessionRef() {
            return sessionRef;
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof Subject that && type.equals(that.type) && commandRef.equals(that.commandRef)
                    && turnRef.equals(that.turnRef) && interactionRef.equals(that.interactionRef)
                    && sessionRef.equals(that.sessionRef);
        }

        @Override
        public int hashCode() {
            return Objects.hash(type, commandRef, turnRef, interactionRef, sessionRef);
        }

        @Override
        public String toString() {
            return "Subject[redacted]";
        }

        /**
         * Creates a subject containing only the supplied command identity.
         *
         * @param value complete command reference
         * @return subject selecting that identity kind
         */
        public static Subject command(CommandRef value) {
            return of(Type.COMMAND, Optional.of(value), Optional.empty(), Optional.empty(), Optional.empty());
        }

        /**
         * Creates a subject containing only the supplied Turn identity.
         *
         * @param value complete Turn reference
         * @return subject selecting that identity kind
         */
        public static Subject turn(TurnRef value) {
            return of(Type.TURN, Optional.empty(), Optional.of(value), Optional.empty(), Optional.empty());
        }

        /**
         * Creates a subject containing only the supplied interaction identity.
         *
         * @param value complete interaction reference
         * @return subject selecting that identity kind
         */
        public static Subject interaction(InteractionRef value) {
            return of(Type.INTERACTION, Optional.empty(), Optional.empty(), Optional.of(value), Optional.empty());
        }

        /**
         * Creates a subject containing only the supplied Session identity.
         *
         * @param value complete Session reference
         * @return subject selecting that identity kind
         */
        public static Subject session(SessionRef value) {
            return of(Type.SESSION, Optional.empty(), Optional.empty(), Optional.empty(), Optional.of(value));
        }

        /**
         * Identity kinds supported by an event subject.
         */
        public enum Type {
            /** An original command identity within an authority scope. */ COMMAND,
            /** A complete Turn identity including its Session. */ TURN,
            /** A complete interaction identity including its Turn and Session. */ INTERACTION,
            /** A complete Session identity within an authority scope. */ SESSION
        }

        /**
         * Returns the authority scope carried by the selected reference.
         *
         * @return exact enclosing scope
         */
        public String scope() {
            return switch (type) {
                case COMMAND -> commandRef.orElseThrow().scope();
                case TURN -> turnRef.orElseThrow().sessionRef().scope();
                case INTERACTION -> interactionRef.orElseThrow().turnRef().sessionRef().scope();
                case SESSION -> sessionRef.orElseThrow().scope();
            };
        }

        /**
         * Returns a Session directly identified by this subject.
         *
         * <p>A command reference carries only its authority scope; this method does not
         * look up that command to infer its target Session.</p>
         *
         * @return Session for Turn, interaction or Session subjects, otherwise empty
         */
        public Optional<SessionRef> targetSession() {
            return switch (type) {
                case COMMAND -> Optional.empty();
                case TURN -> Optional.of(turnRef.orElseThrow().sessionRef());
                case INTERACTION -> Optional.of(interactionRef.orElseThrow().turnRef().sessionRef());
                case SESSION -> sessionRef;
            };
        }
    }
}
