package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import java.util.Optional;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.time.Instant;
import java.util.Objects;

/**
 * Immutable declaration of an original command admission and its assigned target.
 *
 * <p>This unstable first-party value checks internal consistency only. A receipt
 * is authoritative only when obtained from the authenticated authority for its
 * scope. Construction does not establish existence, admission, execution,
 * qualification, current authorization or a control application outcome.</p>
 *
 * <p>The admitted profile and result never follow current configuration or later
 * observations. The caller's command key and mutable disposition are absent.</p>
 */
public final class CommandReceipt {
    private final CommandRef commandRef;
    private final Kind kind;
    private final IntentFingerprint intentFingerprint;
    private final long admittedRevision;
    private final Instant acceptedAt;
    private final EffectiveProfile effectiveProfile;
    private final Result result;

    private CommandReceipt(CommandRef commandRef, Kind kind, IntentFingerprint intentFingerprint, long admittedRevision,
            Instant acceptedAt, EffectiveProfile effectiveProfile, Result result) {
        this.commandRef = Objects.requireNonNull(commandRef, "commandRef");
        this.kind = Objects.requireNonNull(kind, "kind");
        this.intentFingerprint = Objects.requireNonNull(intentFingerprint, "intentFingerprint");
        this.admittedRevision = WireScalars.positiveCount(admittedRevision, "admittedRevision");
        this.acceptedAt = Objects.requireNonNull(acceptedAt, "acceptedAt");
        WireScalars.microInstant(acceptedAt);
        this.effectiveProfile = Objects.requireNonNull(effectiveProfile, "effectiveProfile");
        this.result = Objects.requireNonNull(result, "result");
        validateResult();
    }

    /**
     * Creates a complete receipt declaration without consulting current defaults.
     *
     * @param commandRef command identity in its admitting authority scope
     * @param kind exact command kind
     * @param intentFingerprint exact original canonical intent fingerprint
     * @param admittedRevision positive authority revision at original admission
     * @param acceptedAt original admission time with exact microsecond precision
     * @param effectiveProfile complete immutable profile at original admission
     * @param result assigned result corresponding exactly to the command kind
     * @return immutable internally consistent receipt declaration
     */
    public static CommandReceipt of(CommandRef commandRef, Kind kind, IntentFingerprint intentFingerprint,
            long admittedRevision, Instant acceptedAt, EffectiveProfile effectiveProfile, Result result) {
        return new CommandReceipt(commandRef, kind, intentFingerprint, admittedRevision, acceptedAt, effectiveProfile,
                result);
    }

    /**
     * Returns the exact admitting command identity.
     *
     * @return the exact admitting command identity
     */
    public CommandRef commandRef() {
        return commandRef;
    }

    /**
     * Returns the exact admitted command kind.
     *
     * @return the exact admitted command kind
     */
    public Kind kind() {
        return kind;
    }

    /**
     * Returns the original canonical intent fingerprint.
     *
     * @return the original canonical intent fingerprint
     */
    public IntentFingerprint intentFingerprint() {
        return intentFingerprint;
    }

    /**
     * Returns the original positive authority revision.
     *
     * @return the original positive authority revision
     */
    public long admittedRevision() {
        return admittedRevision;
    }

    /**
     * Returns the original admission instant.
     *
     * @return the original admission instant
     */
    public Instant acceptedAt() {
        return acceptedAt;
    }

    /**
     * Returns the complete profile frozen at original admission.
     *
     * @return the complete profile frozen at original admission
     */
    public EffectiveProfile effectiveProfile() {
        return effectiveProfile;
    }

    /**
     * Returns the immutable assigned target, without mutable application knowledge.
     *
     * @return the immutable assigned target, without mutable application knowledge
     */
    public Result result() {
        return result;
    }

    private void validateResult() {
        boolean matches = switch (kind) {
            case CREATE_SESSION -> result instanceof SessionCreated;
            case FORK_SESSION -> result instanceof SessionForked;
            case SUBMIT -> result instanceof TurnAccepted;
            case PREPARE_CONTEXT -> result instanceof ContextWorkAccepted;
            case CANCEL_CONTEXT_WORK -> result instanceof ContextWorkTargeted;
            case CONTRIBUTE_MEMORY -> result instanceof MemoryClaimCommitted;
            case REVOKE_MEMORY_SOURCE -> result instanceof MemorySourceRevoked;
            case SUBMIT_CHILD -> result instanceof ChildWorkAccepted;
            case SETTLE_CHILD_WORK -> result instanceof ChildWorkTargeted;
            case UPDATE_SESSION -> result instanceof SessionUpdated;
            case PAUSE_TURN, RESUME_TURN -> result instanceof PauseCauseTargeted;
            case CANCEL_TURN -> result instanceof TurnTargeted;
            case RESPOND -> result instanceof InteractionTargeted;
            case CLOSE_NEW_WORK -> result instanceof SessionBoundaryTargeted boundary
                    && boundary.boundary() == Boundary.NEW_WORK_CLOSED;
            case SEAL_COMMANDS -> result instanceof SessionBoundaryTargeted boundary
                    && boundary.boundary() == Boundary.SEALED;
        };
        if (!matches) {
            throw new IllegalArgumentException("Command kind and receipt result do not match");
        }
        if (result instanceof SessionUpdated updated && (!updated.configuration().commandRef().orElseThrow().equals(commandRef)
                || updated.configuration().effectiveAfterCommandRevision() != admittedRevision
                || updated.configuration().revision() > effectiveProfile.value().limits().session().maxSessionUpdates()))
            throw new IllegalArgumentException("Configuration receipt does not match its original command cut");
        if (result instanceof PauseCauseTargeted pause) {
            boolean originalPause = pause.causeRef().pauseCommandRef().equals(commandRef);
            if ((kind == Kind.PAUSE_TURN) != originalPause)
                throw new IllegalArgumentException("Pause command and original cause identity do not match");
        }
        if(result instanceof MemoryClaimCommitted memory){
            if(!memory.claim().contribution().equals(commandRef)||!memory.claim().recordedAt().equals(acceptedAt))throw new IllegalArgumentException("Memory original command/time mismatch");
        }
        if (result instanceof ContextWorkAccepted accepted && effectiveProfile.value().contextCapabilities().isPresent()
                && effectiveProfile.value().contextCapabilities().orElseThrow().policies().stream()
                        .noneMatch(policy -> policy.kind() == accepted.kind())) {
            throw new IllegalArgumentException("Context receipt kind is not declared by the admitted profile");
        }
        if (kind == Kind.FORK_SESSION && (!effectiveProfile.value().execution().actions().contains(EffectiveProfile.Action.FORK_SESSION)
                || effectiveProfile.value().limits().forks().isEmpty()))
            throw new IllegalArgumentException("Fork receipt capability is not declared");
        String targetScope = targetSession(result).scope();
        if (kind == Kind.CREATE_SESSION || kind == Kind.FORK_SESSION) {
            if (commandRef.scope().equals(targetScope)) {
                throw new IllegalArgumentException("Parent and Session scopes must be distinct");
            }
        } else {
            if (!commandRef.scope().equals(targetScope)) {
                throw new IllegalArgumentException("Command and target Session scopes do not match");
            }
            EffectiveProfile.Action action = EffectiveProfile.Action.valueOf(kind.name());
            if (!effectiveProfile.value().execution().actions().contains(action)) {
                throw new IllegalArgumentException("Command action is not declared by the admitted profile");
            }
        }
    }

    /**
     * Returns the Session identity assigned by the admitted result.
     *
     * @return the original admitted target Session
     */
    public SessionRef targetSession() {
        return targetSession(result);
    }

    /**
     * Returns the Turn targeted by this admission, if the command has one.
     *
     * @return the original target Turn, or empty for commands without a target Turn
     */
    public Optional<TurnRef> targetTurn() {
        if (result instanceof TurnAccepted value) return Optional.of(value.turnRef());
        if (result instanceof TurnTargeted value) return Optional.of(value.turnRef());
        if (result instanceof PauseCauseTargeted value) return Optional.of(value.turnRef());
        if (result instanceof ContextWorkAccepted value) return Optional.of(value.originTurn());
        if (result instanceof ChildWorkAccepted value) return Optional.of(value.parentTurn());
        if (result instanceof ChildWorkTargeted value) return Optional.of(value.parentTurn());
        if (result instanceof InteractionTargeted value) return Optional.of(value.interactionRef().turnRef());
        return Optional.empty();
    }

    static SessionRef targetSession(Result result) {
        if (result instanceof ContextWorkAccepted v) return v.originTurn().sessionRef();
        if (result instanceof ContextWorkTargeted v) return v.sessionRef();
        if(result instanceof MemoryClaimCommitted m)return m.sessionRef();
        if(result instanceof MemorySourceRevoked m)return m.sessionRef();
        if (result instanceof ChildWorkAccepted child) return child.parentTurn().sessionRef();
        if (result instanceof ChildWorkTargeted child) return child.parentTurn().sessionRef();
        if (result instanceof SessionForked forked) return forked.sessionRef();
        if (result instanceof SessionCreated created) {
            return created.sessionRef();
        }
        if (result instanceof TurnAccepted accepted) {
            return accepted.turnRef().sessionRef();
        }
        if (result instanceof PauseCauseTargeted pause) return pause.turnRef().sessionRef();
        if (result instanceof TurnTargeted targeted) {
            return targeted.turnRef().sessionRef();
        }
        if (result instanceof InteractionTargeted targeted) {
            return targeted.interactionRef().turnRef().sessionRef();
        }
        if (result instanceof SessionUpdated updated) return updated.configuration().sessionRef();
        return ((SessionBoundaryTargeted) result).sessionRef();
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof CommandReceipt that && commandRef.equals(that.commandRef) && kind == that.kind
                && intentFingerprint.equals(that.intentFingerprint) && admittedRevision == that.admittedRevision
                && acceptedAt.equals(that.acceptedAt) && effectiveProfile.equals(that.effectiveProfile)
                && result.equals(that.result);
    }

    @Override
    public int hashCode() {
        return Objects.hash(commandRef, kind, intentFingerprint, admittedRevision, acceptedAt, effectiveProfile, result);
    }

    @Override
    public String toString() {
        return "CommandReceipt[redacted]";
    }

    /**
     * Closed command kinds in the first receipt contract.
     */
    public enum Kind {
        /**
         * Creates a Session in a distinct child scope.
         */
        CREATE_SESSION,
        /** Create a Session with an exact inherited history source. */
        FORK_SESSION,
        /**
         * Admits one Turn.
         */
        SUBMIT,
        /** Commits a claim against the exact bound Memory source. */
        CONTRIBUTE_MEMORY,
        /** Revokes one original Memory source. */
        REVOKE_MEMORY_SOURCE,
        /** Admits one Context preparation request. */
        PREPARE_CONTEXT,
        /** Targets an exact Context work command for cancellation. */
        CANCEL_CONTEXT_WORK,
        /** Admits one required child goal, not its child execution. */ SUBMIT_CHILD,
        /** Targets explicit failure disposition of an exact child-work cut. */ SETTLE_CHILD_WORK,
        /** Atomically updates defaults for later admissions. */
        UPDATE_SESSION,
        /**
         * Targets one exact Turn for cancellation.
         */
        CANCEL_TURN,
        /**
         * Targets adding one identified USER pause cause without claiming that the admission gate is already held.
         */
        PAUSE_TURN,
        /**
         * Targets release of one original USER pause cause without clearing other causes or stopping state.
         */
        RESUME_TURN,
        /**
         * Targets one exact Interaction with a response.
         */
        RESPOND,
        /**
         * Targets the boundary closing new work.
         */
        CLOSE_NEW_WORK,
        /**
         * Targets the boundary sealing new commands.
         */
        SEAL_COMMANDS
    }

    /**
     * Closed result tags in the first receipt contract.
     */
    public enum ResultType {
        /**
         * Creation assigned a complete Session identity.
         */
        SESSION_CREATED,
        /** A history-derived Session and its immutable public source view. */
        SESSION_FORKED,
        /** Original immutable configuration and its effective admission cut. */
        SESSION_UPDATED,
        /**
         * Submission assigned a complete Turn identity.
         */
        TURN_ACCEPTED,
        /** A retained Memory claim was committed. */
        MEMORY_CLAIM_COMMITTED,
        /** The specified Memory source was revoked. */
        MEMORY_SOURCE_REVOKED,
        /** Context preparation was admitted, not necessarily completed. */
        CONTEXT_WORK_ACCEPTED,
        /** A control command selected the original Context work. */
        CONTEXT_WORK_TARGETED,
        /** Required child work was admitted, not necessarily executed. */
        CHILD_WORK_ACCEPTED,
        /** A settlement command selected the original child work. */
        CHILD_WORK_TARGETED,
        /**
         * Cancellation selected a complete Turn identity.
         */
        TURN_TARGETED,
        /**
         * A pause or resume command selected one exact original USER pause cause.
         */
        PAUSE_CAUSE_TARGETED,
        /**
         * Response selected a complete Interaction identity.
         */
        INTERACTION_TARGETED,
        /**
         * A command selected one Session boundary.
         */
        SESSION_BOUNDARY_TARGETED
    }

    /**
     * Closed Session boundary targets, without claiming application.
     */
    public enum Boundary {
        /**
         * Stop admitting new business work.
         */
        NEW_WORK_CLOSED,
        /**
         * Stop admitting new commands after the required barrier.
         */
        SEALED
    }

    /**
     * Closed immutable assigned results, separate from application observations.
     */
    public sealed interface Result
            permits ContextWorkAccepted, ContextWorkTargeted, MemoryClaimCommitted, MemorySourceRevoked, ChildWorkAccepted, ChildWorkTargeted, SessionForked, SessionCreated, SessionUpdated, TurnAccepted, TurnTargeted, PauseCauseTargeted, InteractionTargeted, SessionBoundaryTargeted {
        /**
         * Returns the fixed wire result tag.
         *
         * @return the fixed wire result tag
         */
        ResultType type();
    }

    /** Original fork result; initial target head is in that target profile's actual history coordinate domain. */
    public record SessionForked(SessionRef sessionRef, ForkSource source, long targetInitialHistoryHead) implements Result {
        /**
         * Records the forked target and the original source selected for it.
         * The target head uses the target profile's history coordinates.
         *
         * @param sessionRef new target Session, distinct from the source Session
         * @param source original fork source and its selection boundary
         * @param targetInitialHistoryHead unsigned initial history head in the target domain
         * @throws IllegalArgumentException if the head is invalid or source and target are the same
         */
        public SessionForked {
            Objects.requireNonNull(sessionRef, "sessionRef"); Objects.requireNonNull(source, "source");
            WireScalars.wideUInt(targetInitialHistoryHead, "targetInitialHistoryHead");
            if (sessionRef.equals(source.source())) throw new IllegalArgumentException("Fork source and target must differ");
        }
        @Override public ResultType type() { return ResultType.SESSION_FORKED; }
        @Override public String toString() { return "SessionForked[redacted]"; }
    }

    /** Original cost owner and optional model logical call; retrieval never invents one. */
    public record ContextWorkAccepted(ContextPreparationRequest.Kind kind, TurnRef originTurn,
            RunId originRunId,
            Optional<TurnId> modelCallId,
            long expectedContextRevision, long expectedHistoryHead) implements Result {
        /**
         * Records the original Turn and Run that own the admitted preparation.
         * Only SUMMARY has a model logical-call identity; retrieval has none.
         *
         * @param kind preparation kind
         * @param originTurn Turn under which preparation was admitted
         * @param originRunId original execution identity that owns the preparation cost
         * @param modelCallId model logical-call identity, present exactly for SUMMARY
         * @param expectedContextRevision unsigned Context revision supplied on the original request
         * @param expectedHistoryHead unsigned history head supplied on the original request
         * @throws IllegalArgumentException if model-call presence disagrees with the kind or a coordinate is invalid
         */
        public ContextWorkAccepted {
            Objects.requireNonNull(kind); Objects.requireNonNull(originTurn); Objects.requireNonNull(originRunId); Objects.requireNonNull(modelCallId);
            if ((kind == ContextPreparationRequest.Kind.SUMMARY) != modelCallId.isPresent()) throw new IllegalArgumentException("Context model-call identity mismatch");
            WireScalars.wideUInt(expectedContextRevision,"expectedContextRevision"); WireScalars.wideUInt(expectedHistoryHead,"expectedHistoryHead");
        }
        @Override public ResultType type() { return ResultType.CONTEXT_WORK_ACCEPTED; }
        @Override public String toString() { return "ContextWorkAccepted[redacted]"; }
    }
    /** Targets the original preparation; acceptance is not proof of physical stopping. */
    public record ContextWorkTargeted(SessionRef sessionRef, CommandRef preparation) implements Result {
        /**
         * Records which original preparation a cancellation command targeted.
         * Acceptance does not assert that native work has physically stopped.
         *
         * @param sessionRef Session owning the cancellation command
         * @param preparation original preparation command in the same scope
         * @throws IllegalArgumentException if the command and Session scopes differ
         */
        public ContextWorkTargeted { Objects.requireNonNull(sessionRef); Objects.requireNonNull(preparation); if (!sessionRef.scope().equals(preparation.scope())) throw new IllegalArgumentException("Context cancellation scope mismatch"); }
        @Override public ResultType type() { return ResultType.CONTEXT_WORK_TARGETED; }
        @Override public String toString() { return "ContextWorkTargeted[redacted]"; }
    }

    /** Exact explicit assertion result under the original Session command. */
    public record MemoryClaimCommitted(SessionRef sessionRef,MemoryClaim claim,long memoryRevision) implements Result {
        /**
         * Records the original committed assertion and resulting Memory revision.
         *
         * @param sessionRef Session that owns the contribution command
         * @param claim original assertion whose contribution belongs to the same scope
         * @param memoryRevision positive Memory revision recorded by the commit
         * @throws IllegalArgumentException if the revision is invalid or contribution authority differs
         */
        public MemoryClaimCommitted {Objects.requireNonNull(sessionRef);Objects.requireNonNull(claim);WireScalars.positiveCount(memoryRevision,"memoryRevision");if(!sessionRef.scope().equals(claim.contribution().scope()))throw new IllegalArgumentException("Memory contribution authority mismatch");}
        @Override public ResultType type(){return ResultType.MEMORY_CLAIM_COMMITTED;}
        @Override public String toString(){return "MemoryClaimCommitted[redacted]";}
    }
    /** Source Memory-use revocation, not erasure of the original source. */
    public record MemorySourceRevoked(SessionRef sessionRef,MemoryScopeRef memoryScope,MemorySourceRef source,String sourceMaterial,long sourceRevision,long memoryRevision) implements Result {
        /**
         * Records revocation of a specific source for Memory use, without erasing its original material.
         *
         * @param sessionRef Session owning the revocation command
         * @param memoryScope original Memory scope
         * @param source source whose Memory use was revoked
         * @param sourceMaterial digest identifying the original source material
         * @param sourceRevision positive source revision resulting from revocation
         * @param memoryRevision positive Memory revision resulting from revocation
         * @throws IllegalArgumentException if a digest or revision is invalid
         */
        public MemorySourceRevoked {Objects.requireNonNull(sessionRef);Objects.requireNonNull(memoryScope);Objects.requireNonNull(source);sourceMaterial=WireScalars.digest(sourceMaterial,"sourceMaterial");WireScalars.positiveCount(sourceRevision,"sourceRevision");WireScalars.positiveCount(memoryRevision,"memoryRevision");}
        @Override public ResultType type(){return ResultType.MEMORY_SOURCE_REVOKED;}
        @Override public String toString(){return "MemorySourceRevoked[redacted]";}
    }

    /** Parent admission identity; remote creation and submission remain separate observations. */
    public record ChildWorkAccepted(TurnRef parentTurn,CommandRef linkCommand,long goalRevision) implements Result {
        /**
         * Records parent-side admission; child creation and submission have their own observations.
         *
         * @param parentTurn original parent Turn
         * @param linkCommand original link command in the parent scope
         * @param goalRevision positive goal revision selected for this child work
         * @throws IllegalArgumentException if the goal revision is invalid or link scope differs
         */
        public ChildWorkAccepted {Objects.requireNonNull(parentTurn);Objects.requireNonNull(linkCommand);WireScalars.positiveCount(goalRevision,"goalRevision");if(!parentTurn.sessionRef().scope().equals(linkCommand.scope()))throw new IllegalArgumentException("Child link scope");}
        @Override public ResultType type(){return ResultType.CHILD_WORK_ACCEPTED;}
        @Override public String toString(){return "ChildWorkAccepted[redacted]";}
    }
    /** Original failure-settlement target; not an adoption or cancellation acknowledgment. */
    public record ChildWorkTargeted(TurnRef parentTurn,long expectedWorkRevision) implements Result {
        /**
         * Records the original parent work revision targeted for failure settlement.
         * This receipt does not report adoption or cancellation of external work.
         *
         * @param parentTurn original parent Turn
         * @param expectedWorkRevision positive original work revision targeted by settlement
         * @throws IllegalArgumentException if the work revision is not positive
         */
        public ChildWorkTargeted {Objects.requireNonNull(parentTurn);WireScalars.positiveCount(expectedWorkRevision,"expectedWorkRevision");}
        @Override public ResultType type(){return ResultType.CHILD_WORK_TARGETED;}
        @Override public String toString(){return "ChildWorkTargeted[redacted]";}
    }

    /**
     * Original cause target, separate from current admission-gate knowledge.
     *
     * @param turnRef complete Turn identity targeted by the command
     * @param causeRef original USER cause belonging to that exact Turn
     */
    public record PauseCauseTargeted(TurnRef turnRef, PauseCauseRef causeRef) implements Result {
        /**
         * Requires the recorded cause to belong to the exact targeted Turn.
         *
         * @param turnRef complete targeted Turn identity
         * @param causeRef original USER pause cause identity
         */
        public PauseCauseTargeted {
            Objects.requireNonNull(turnRef, "turnRef"); Objects.requireNonNull(causeRef, "causeRef");
            if (!causeRef.turnRef().equals(turnRef)) throw new IllegalArgumentException("Pause cause targets another Turn");
        }
        /**
         * Creates the immutable original cause target without applying pause or resume.
         *
         * @param turn complete targeted Turn identity
         * @param cause original USER pause cause belonging to that Turn
         * @return immutable cause-target declaration
         */
        public static PauseCauseTargeted of(TurnRef turn, PauseCauseRef cause) { return new PauseCauseTargeted(turn, cause); }
        @Override public ResultType type() { return ResultType.PAUSE_CAUSE_TARGETED; }
        @Override public String toString() { return "PauseCauseTargeted[redacted]"; }
    }

    /**
     * Atomic immutable update fact, not a mutable control-delivery acknowledgement.
     *
     * @param configuration original immutable Session configuration with a positive update revision
     */
    public record SessionUpdated(SessionConfiguration configuration) implements Result {
        /**
         * Requires an actual update configuration rather than the initial revision zero.
         *
         * @param configuration original immutable configuration assigned by the update
         */
        public SessionUpdated {
            Objects.requireNonNull(configuration, "configuration");
            if (configuration.revision() == 0) throw new IllegalArgumentException("An update requires a positive configuration revision");
        }
        /**
         * Retains the exact original configuration produced by an accepted update.
         *
         * @param configuration immutable configuration with a positive update revision
         * @return original update result; later defaults do not replace it
         */
        public static SessionUpdated of(SessionConfiguration configuration) { return new SessionUpdated(configuration); }
        @Override public ResultType type() { return ResultType.SESSION_UPDATED; }
        @Override public String toString() { return "SessionUpdated[redacted]"; }
    }

    /**
     * A complete Session identity assigned by creation.
     */
    public static final class SessionCreated implements Result {
        private final SessionRef sessionRef;

        private SessionCreated(SessionRef sessionRef) {
            this.sessionRef = Objects.requireNonNull(sessionRef, "sessionRef");
        }

        /**
         * Creates the exact result without resolving its target.
         * @param sessionRef complete target identity
         * @return immutable assigned result
         */
        public static SessionCreated of(SessionRef sessionRef) {
            return new SessionCreated(sessionRef);
        }

        /**
         * Returns the complete target identity.
         *
         * @return the complete target identity
         */
        public SessionRef sessionRef() {
            return sessionRef;
        }

        @Override
        public ResultType type() {
            return ResultType.SESSION_CREATED;
        }

        @Override
        public boolean equals(Object other) {
            return this == other || other instanceof SessionCreated that && sessionRef.equals(that.sessionRef);
        }

        @Override
        public int hashCode() {
            return sessionRef.hashCode();
        }

        @Override
        public String toString() {
            return "SessionCreated[redacted]";
        }
    }

    /**
     * A complete Turn identity assigned by submission.
     */
    public static final class TurnAccepted implements Result {
        private final TurnRef turnRef;

        private TurnAccepted(TurnRef turnRef) {
            this.turnRef = Objects.requireNonNull(turnRef, "turnRef");
        }

        /**
         * Creates the exact result without resolving its target.
         * @param turnRef complete target identity
         * @return immutable assigned result
         */
        public static TurnAccepted of(TurnRef turnRef) {
            return new TurnAccepted(turnRef);
        }

        /**
         * Returns the complete target identity.
         *
         * @return the complete target identity
         */
        public TurnRef turnRef() {
            return turnRef;
        }

        @Override
        public ResultType type() {
            return ResultType.TURN_ACCEPTED;
        }

        @Override
        public boolean equals(Object other) {
            return this == other || other instanceof TurnAccepted that && turnRef.equals(that.turnRef);
        }

        @Override
        public int hashCode() {
            return turnRef.hashCode();
        }

        @Override
        public String toString() {
            return "TurnAccepted[redacted]";
        }
    }

    /**
     * The exact Turn selected by a cancellation command.
     */
    public static final class TurnTargeted implements Result {
        private final TurnRef turnRef;

        private TurnTargeted(TurnRef turnRef) {
            this.turnRef = Objects.requireNonNull(turnRef, "turnRef");
        }

        /**
         * Creates the exact result without resolving its target.
         * @param turnRef complete target identity
         * @return immutable assigned result
         */
        public static TurnTargeted of(TurnRef turnRef) {
            return new TurnTargeted(turnRef);
        }

        /**
         * Returns the complete target identity.
         *
         * @return the complete target identity
         */
        public TurnRef turnRef() {
            return turnRef;
        }

        @Override
        public ResultType type() {
            return ResultType.TURN_TARGETED;
        }

        @Override
        public boolean equals(Object other) {
            return this == other || other instanceof TurnTargeted that && turnRef.equals(that.turnRef);
        }

        @Override
        public int hashCode() {
            return turnRef.hashCode();
        }

        @Override
        public String toString() {
            return "TurnTargeted[redacted]";
        }
    }

    /**
     * The exact Interaction selected by a response command.
     */
    public static final class InteractionTargeted implements Result {
        private final InteractionRef interactionRef;

        private InteractionTargeted(InteractionRef interactionRef) {
            this.interactionRef = Objects.requireNonNull(interactionRef, "interactionRef");
        }

        /**
         * Creates the exact result without resolving its target.
         * @param interactionRef complete target identity
         * @return immutable assigned result
         */
        public static InteractionTargeted of(InteractionRef interactionRef) {
            return new InteractionTargeted(interactionRef);
        }

        /**
         * Returns the complete target identity.
         *
         * @return the complete target identity
         */
        public InteractionRef interactionRef() {
            return interactionRef;
        }

        @Override
        public ResultType type() {
            return ResultType.INTERACTION_TARGETED;
        }

        @Override
        public boolean equals(Object other) {
            return this == other || other instanceof InteractionTargeted that
                    && interactionRef.equals(that.interactionRef);
        }

        @Override
        public int hashCode() {
            return interactionRef.hashCode();
        }

        @Override
        public String toString() {
            return "InteractionTargeted[redacted]";
        }
    }

    /**
     * One exact Session boundary target, without an application acknowledgement.
     */
    public static final class SessionBoundaryTargeted implements Result {
        private final SessionRef sessionRef;
        private final Boundary boundary;

        private SessionBoundaryTargeted(SessionRef sessionRef, Boundary boundary) {
            this.sessionRef = Objects.requireNonNull(sessionRef, "sessionRef");
            this.boundary = Objects.requireNonNull(boundary, "boundary");
        }

        /**
         * Creates the exact target without changing Session lifecycle.
         * @param sessionRef complete Session identity
         * @param boundary exact boundary targeted by the command
         * @return immutable assigned result
         */
        public static SessionBoundaryTargeted of(SessionRef sessionRef, Boundary boundary) {
            return new SessionBoundaryTargeted(sessionRef, boundary);
        }

        /**
         * Returns the complete Session identity.
         *
         * @return the complete Session identity
         */
        public SessionRef sessionRef() {
            return sessionRef;
        }

        /**
         * Returns the exact targeted boundary.
         *
         * @return the exact targeted boundary
         */
        public Boundary boundary() {
            return boundary;
        }

        @Override
        public ResultType type() {
            return ResultType.SESSION_BOUNDARY_TARGETED;
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof SessionBoundaryTargeted that && sessionRef.equals(that.sessionRef)
                    && boundary == that.boundary;
        }

        @Override
        public int hashCode() {
            return Objects.hash(sessionRef, boundary);
        }

        @Override
        public String toString() {
            return "SessionBoundaryTargeted[redacted]";
        }
    }
}
