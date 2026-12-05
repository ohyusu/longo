package io.github.ohyusu.longo.api.profile;

import static io.github.ohyusu.longo.api.profile.EffectiveProfileContracts.copy;
import static io.github.ohyusu.longo.api.profile.EffectiveProfileContracts.require;

import io.github.ohyusu.longo.api.wire.ProfileCodec;
import io.github.ohyusu.longo.api.session.ContextPreparationRequest;
import java.util.Optional;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.List;
import java.util.Objects;

/** Complete retained profile value bound to its exact canonical content digest.
 *
 * <p>This unstable first-party type validates the explicitly selected structural
 * contracts. It does not resolve qualification evidence, reserve capacity,
 * authenticate a deployment or establish that any advertised guarantee is LIVE.</p>
 */
public final class EffectiveProfile {
    private final Value value;
    private final String digest;

    private EffectiveProfile(Value value, String expectedDigest) {
        this.value = Objects.requireNonNull(value, "value");
        this.digest = WireScalars.digest(expectedDigest, "expectedDigest");
        if (!digest.equals(ProfileCodec.encode(value).digest())) {
            throw new IllegalArgumentException("Effective profile digest does not match its value");
        }
    }

    /** Binds the original complete value to the supplied digest without authority lookup.
     * @param value exact validated value
     * @param expectedDigest SHA-256 of the canonical value, excluding the wrapper
     * @return immutable content-bound profile
     */
    public static EffectiveProfile of(Value value, String expectedDigest) {
        return new EffectiveProfile(value, expectedDigest);
    }

    /** Returns the original immutable profile value.
     * @return original immutable profile value
     */
    public Value value() {
        return value;
    }

    /** Returns the SHA-256 digest of the canonical profile value.
     * @return SHA-256 digest of the canonical profile value
     */
    public String digest() {
        return digest;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof EffectiveProfile that && value.equals(that.value) && digest.equals(that.digest);
    }

    @Override
    public int hashCode() {
        return Objects.hash(value, digest);
    }

    @Override
    public String toString() {
        return "EffectiveProfile[redacted]";
    }

    /** Closed action vocabulary.
     */
    public enum Action {
        /** Accept a submitted turn. */
        SUBMIT,
        /** Derive a Session through the original parent creation authority. */
        FORK_SESSION,
        /** Commit an authorized Memory claim. */
        CONTRIBUTE_MEMORY,
        /** Revoke an exact Memory source. */
        REVOKE_MEMORY_SOURCE,
        /** Use currently authorized Memory evidence. */
        USE_MEMORY,
        /** Admit a Context preparation request. */
        PREPARE_CONTEXT,
        /** Request cancellation of an original Context preparation. */
        CANCEL_CONTEXT_WORK,
        /** Use currently authorized prepared Context. */
        USE_CONTEXT,
        /** Admit one goal on an exact linked child Session. */
        SUBMIT_CHILD,
        /** Settle required child work using exact source evidence. */
        SETTLE_CHILD_WORK,
        /** Update defaults for subsequently admitted Turns. */
        UPDATE_SESSION,
        /** Add one retained pause cause to an exact Turn. */
        PAUSE_TURN,
        /** Release one exact retained pause cause without overriding other causes. */
        RESUME_TURN,
        /** Request cancellation of a turn. */
        CANCEL_TURN,
        /** Close admission of new work. */
        CLOSE_NEW_WORK,
        /** Seal command admission. */
        SEAL_COMMANDS,
        /** Respond to an exact prepared interaction. */
        RESPOND
    }

    /** Explicit optional capabilities of one immutable current profile declaration. */
    public enum Capability {
        /** Original child-Session work admission and explicit settlement. */
        CHILD_SESSIONS,
        /** Bounded Context preparation, observation and adoption. */
        CONTEXT,
        /** Memory contributions, source revocation and use under source authority. */
        MEMORY,
        /** Reviewed-Skill sources and same-source execution revocation. */
        REVIEWED_SKILLS,
        /** Bounded forks from original authorized Session history. */
        SESSION_FORKS,
        /** Default-limit updates for subsequently admitted Turns. */
        SESSION_UPDATES,
        /** Retained pause causes and their separate release controls. */
        TURN_PAUSE,
        /** Publication contracts independent of native execution settlement. */
        TURN_PUBLICATION,
        /** Exact prepared Workspace operations and reserved interaction responses. */
        WORKSPACE_OPERATIONS,
        /** Exact approved business operations with original permanent receipt observation. */
        BUSINESS_OPERATIONS
    }

    /** Closed execution value; references are not authenticated.
     */
    public sealed interface Execution permits LocalExecution, PgExecution {
        /** Returns the execution kind declared by this value.
         * @return execution kind declared by this value
         */
        String kind();

        /** Returns the original ordered action list.
         * @return original ordered action list
         */
        List<Action> actions();
    }

    /** Closed retention value.
     */
    public sealed interface Retention permits LocalRetention, PgRetention {
        /** Returns the retention kind declared by this value.
         * @return retention kind declared by this value
         */
        String kind();

        /** Returns the garbage-collection policy for keys in an open scope.
         * @return garbage-collection policy for keys in an open scope
         */
        String openScopeKeyGc();

        /** Returns the retention rule for the parent CREATE index independently of child payloads.
         * @return retention rule for the parent CREATE index independently of child payloads
         */
        String parentCreateIndex();

        /** Returns the garbage-collection policy for unresolved material roots.
         * @return garbage-collection policy for unresolved material roots
         */
        String unresolvedRootGc();

        /** Returns the declared erase support.
         * @return declared erase support
         */
        String erase();
    }

    /** Closed recovery value; no automatic retry authority is granted.
     */
    public sealed interface ControlRecovery permits LocalControlRecovery, PgControlRecovery {
        /** Returns the recovery kind declared by this value.
         * @return recovery kind declared by this value
         */
        String kind();

        /** Returns the maximum claim attempts allowed for one command.
         * @return maximum claim attempts allowed for one command
         */
        long maxClaimsPerCommand();

        /** Returns the required evidence basis for command application.
         * @return required evidence basis for command application
         */
        String applicationBasis();

        /** Returns the rule for refining or conflicting late control evidence.
         * @return rule for refining or conflicting late control evidence
         */
        String lateEvidence();
    }

    /** Complete effective profile value including capabilities, guarantees, execution, limits, retention and formats. Structural validity grants no authority.
     */
    public static final class Value {
        private final String id;
        private final List<Capability> capabilities;
        private final Execution execution;
        private final List<GuaranteeRef> guarantees;
        private final Limits limits;
        private final Retention retention;
        private final ControlRecovery controlRecovery;
        private final Formats formats;
        private final Optional<ContextCapabilities> contextCapabilities;

        private Value(String id, List<Capability> capabilities, Execution execution, List<GuaranteeRef> guarantees, Limits limits,
                Retention retention, ControlRecovery controlRecovery, Formats formats,
                Optional<ContextCapabilities> contextCapabilities) {
            this.id = Objects.requireNonNull(id, "id");
            this.capabilities = EffectiveProfileContracts.capabilities(capabilities);
            this.execution = Objects.requireNonNull(execution, "execution");
            this.guarantees = copy(guarantees, 1, 64, "guarantees");
            this.limits = Objects.requireNonNull(limits, "limits");
            this.retention = Objects.requireNonNull(retention, "retention");
            this.controlRecovery = Objects.requireNonNull(controlRecovery, "controlRecovery");
            this.formats = Objects.requireNonNull(formats, "formats");
            this.contextCapabilities = Objects.requireNonNull(contextCapabilities, "contextCapabilities");
            EffectiveProfileContracts.validateProfile(this);
        }

        /** Creates the exact value without filling defaults or authenticating references.
         * @param id exact id value
         * @param capabilities exact ordered capability declaration
         * @param execution exact execution value
         * @param guarantees exact guarantees value
         * @param limits exact limits value
         * @param retention exact retention value
         * @param controlRecovery exact controlRecovery value
         * @param formats exact formats value
         * @return immutable value
         */
        public static Value of(String id, List<Capability> capabilities, Execution execution, List<GuaranteeRef> guarantees,
                Limits limits, Retention retention, ControlRecovery controlRecovery, Formats formats) {
            return new Value(id, capabilities, execution, guarantees, limits, retention, controlRecovery, formats, Optional.empty());
        }

        /**
         * Creates a complete value with an explicit bounded Context declaration.
         * The declaration names supported policies; it grants no current source authority.
         *
         * @param id profile identifier validated with the selected execution contract
         * @param capabilities exact ordered optional capability declaration
         * @param execution execution authority model and ordered admitted actions
         * @param guarantees ordered guarantee references; these are not current qualification evidence
         * @param limits complete structural admission, observation and material bounds
         * @param retention retention rules for original keys, receipts and facts
         * @param controlRecovery declared claim and application-evidence contract
         * @param formats explicit writer and reader format declarations
         * @param contextCapabilities supported Context policies, or absence when none are declared
         * @return immutable value after validation of the complete profile contracts
         */
        public static Value of(String id, List<Capability> capabilities, Execution execution, List<GuaranteeRef> guarantees,
                Limits limits, Retention retention, ControlRecovery controlRecovery, Formats formats,
                Optional<ContextCapabilities> contextCapabilities) {
            return new Value(id, capabilities, execution, guarantees, limits, retention, controlRecovery, formats,
                    contextCapabilities);
        }

        /**
         * Returns explicit managed Context policies; limits alone do not grant a preparation kind.
         *
         * @return the retained policy declaration, or empty when no policies are declared
         */
        public Optional<ContextCapabilities> contextCapabilities() {
            return contextCapabilities;
        }

        /** Returns the profile identifier.
         * @return profile identifier
         */
        public String id() {
            return id;
        }

        /**
         * Returns the exact ordered optional capability declaration.
         *
         * @return immutable capabilities in their retained declaration order
         */
        public List<Capability> capabilities() {
            return capabilities;
        }

        /**
         * Tests a structurally validated declaration; no current runtime authority is granted.
         *
         * @param capability non-null capability whose declaration is being queried
         * @return whether this exact capability occurs in the retained declaration
         */
        public boolean supports(Capability capability) {
            return capabilities.contains(Objects.requireNonNull(capability, "capability"));
        }

        /** Returns the declared execution authority model and action set.
         * @return declared execution authority model and action set
         */
        public Execution execution() {
            return execution;
        }

        /** Returns the ordered guarantee references declared by this profile.
         * @return ordered guarantee references declared by this profile
         */
        public List<GuaranteeRef> guarantees() {
            return guarantees;
        }

        /** Returns the declared Session, observation and material bounds.
         * @return declared Session, observation and material bounds
         */
        public Limits limits() {
            return limits;
        }

        /** Returns the declared source retention rules.
         * @return declared source retention rules
         */
        public Retention retention() {
            return retention;
        }

        /** Returns the declared command-control recovery policy.
         * @return declared command-control recovery policy
         */
        public ControlRecovery controlRecovery() {
            return controlRecovery;
        }

        /** Returns the declared material and wire format versions.
         * @return declared material and wire format versions
         */
        public Formats formats() {
            return formats;
        }

        /** Returns the schema identifier of the canonical profile value.
         * @return schema identifier of the canonical profile value
         */
        public String schemaVersion() {
            return "cfa.effective-profile/1";
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof Value that && id.equals(that.id) && capabilities.equals(that.capabilities)
                    && execution.equals(that.execution) && guarantees.equals(that.guarantees)
                    && limits.equals(that.limits) && retention.equals(that.retention)
                    && controlRecovery.equals(that.controlRecovery) && formats.equals(that.formats)
                    && contextCapabilities.equals(that.contextCapabilities);
        }

        @Override
        public int hashCode() {
            return Objects.hash(id, capabilities, execution, guarantees, limits, retention, controlRecovery, formats,
                    contextCapabilities);
        }

        @Override
        public String toString() {
            return "Value[redacted]";
        }
    }

    /** Process-local execution identity and declared actions. Structural validity grants no authority.
     */
    public static final class LocalExecution implements Execution {
        private final String authorityIncarnation;
        private final List<Action> actions;

        private LocalExecution(String authorityIncarnation, List<Action> actions) {
            this.authorityIncarnation = WireScalars.opaqueRef(authorityIncarnation, "authorityIncarnation");
            this.actions = copy(actions, 4, 16, "actions");
            EffectiveProfileContracts.validateLocalActions(this.actions);
        }

        /** Creates the exact value without filling defaults or authenticating references.
         * @param authorityIncarnation exact authorityIncarnation value
         * @param actions exact actions value
         * @return immutable value
         */
        public static LocalExecution of(String authorityIncarnation, List<Action> actions) {
            return new LocalExecution(authorityIncarnation, actions);
        }

        /** Returns the exact process-local authority incarnation.
         * @return exact process-local authority incarnation
         */
        public String authorityIncarnation() {
            return authorityIncarnation;
        }

        /** Returns the ordered actions supported by the selected profile contract.
         * @return ordered actions supported by the selected profile contract
         */
        public List<Action> actions() {
            return actions;
        }

        /** Returns the execution, retention or recovery kind declared by this value.
         * @return execution, retention or recovery kind declared by this value
         */
        public String kind() {
            return "PROCESS_LOCAL";
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof LocalExecution that && authorityIncarnation.equals(that.authorityIncarnation)
                    && actions.equals(that.actions);
        }

        @Override
        public int hashCode() {
            return Objects.hash(authorityIncarnation, actions);
        }

        @Override
        public String toString() {
            return "LocalExecution[redacted]";
        }
    }

    /** PostgreSQL transaction domain, declared actions and runtime qualification reference. Structural validity grants no authority.
     */
    public static final class PgExecution implements Execution {
        private final String transactionDomainRef;
        private final List<Action> actions;
        private final String qualificationRef;

        private PgExecution(String transactionDomainRef, List<Action> actions, String qualificationRef) {
            this.transactionDomainRef = WireScalars.opaqueRef(transactionDomainRef, "transactionDomainRef");
            this.actions = copy(actions, 4, Action.values().length, "actions");
            this.qualificationRef = WireScalars.digest(qualificationRef, "qualificationRef");
            EffectiveProfileContracts.validatePgActions(this.actions);
        }

        /** Creates the exact value without filling defaults or authenticating references.
         * @param transactionDomainRef exact transactionDomainRef value
         * @param actions exact actions value
         * @param qualificationRef exact qualificationRef value
         * @return immutable value
         */
        public static PgExecution of(String transactionDomainRef, List<Action> actions, String qualificationRef) {
            return new PgExecution(transactionDomainRef, actions, qualificationRef);
        }

        /** Returns the declared PostgreSQL transaction-domain reference.
         * @return declared PostgreSQL transaction-domain reference
         */
        public String transactionDomainRef() {
            return transactionDomainRef;
        }

        /** Returns the ordered actions supported by the selected profile contract.
         * @return ordered actions supported by the selected profile contract
         */
        public List<Action> actions() {
            return actions;
        }

        /** Returns the retained qualification evidence reference, without resolving or authenticating it.
         * @return retained qualification evidence reference, without resolving or authenticating it
         */
        public String qualificationRef() {
            return qualificationRef;
        }

        /** Returns the execution, retention or recovery kind declared by this value.
         * @return execution, retention or recovery kind declared by this value
         */
        public String kind() {
            return "POSTGRES_SAME_TRANSACTION_DOMAIN";
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof PgExecution that && transactionDomainRef.equals(that.transactionDomainRef)
                    && actions.equals(that.actions) && qualificationRef.equals(that.qualificationRef);
        }

        @Override
        public int hashCode() {
            return Objects.hash(transactionDomainRef, actions, qualificationRef);
        }

        @Override
        public String toString() {
            return "PgExecution[redacted]";
        }
    }

    /** Admission and retention bounds for Session commands and Turns. Structural validity grants no authority.
     */
    public static final class SessionLimits {
        private final long maxAcceptedTurns;
        private final long maxQueuedTurns;
        private final long maxActiveTurns;
        private final long maxInputBytesPerCommand;
        private final long maxRetainedInputBytes;
        private final long maxAcceptedCommands;
        private final long maxExtraCancelCommands;
        private final long maxInteractionsPerTurn;
        private final long maxSessionUpdates;
        private final long maxSessionPauseCauses;
        private final long maxChildSessions;
        private final long maxChildGoals;

        private SessionLimits(long maxAcceptedTurns, long maxQueuedTurns, long maxActiveTurns,
                long maxInputBytesPerCommand, long maxRetainedInputBytes, long maxAcceptedCommands,
                long maxExtraCancelCommands, long maxInteractionsPerTurn, long maxSessionUpdates, long maxSessionPauseCauses,
                long maxChildSessions, long maxChildGoals) {
            this.maxAcceptedTurns = WireScalars.positiveCount(maxAcceptedTurns, "maxAcceptedTurns");
            this.maxQueuedTurns = WireScalars.positiveCount(maxQueuedTurns, "maxQueuedTurns");
            this.maxActiveTurns = WireScalars.positiveCount(maxActiveTurns, "maxActiveTurns");
            this.maxInputBytesPerCommand = WireScalars.positiveCount(maxInputBytesPerCommand, "maxInputBytesPerCommand");
            this.maxRetainedInputBytes = WireScalars.positiveCount(maxRetainedInputBytes, "maxRetainedInputBytes");
            this.maxAcceptedCommands = WireScalars.positiveCount(maxAcceptedCommands, "maxAcceptedCommands");
            this.maxExtraCancelCommands = WireScalars.wideUInt(maxExtraCancelCommands, "maxExtraCancelCommands");
            this.maxInteractionsPerTurn = WireScalars.wideUInt(maxInteractionsPerTurn, "maxInteractionsPerTurn");
            this.maxSessionUpdates = WireScalars.wideUInt(maxSessionUpdates, "maxSessionUpdates");
            this.maxSessionPauseCauses = WireScalars.wideUInt(maxSessionPauseCauses, "maxSessionPauseCauses");
            this.maxChildSessions = WireScalars.wideUInt(maxChildSessions, "maxChildSessions");
            this.maxChildGoals = WireScalars.wideUInt(maxChildGoals, "maxChildGoals");
            require(maxChildSessions <= 64, "Child Session limit exceeds its bound");
            require(maxChildGoals <= 1024, "Child goal limit exceeds its bound");
            require(maxSessionPauseCauses <= 1024, "Pause cause limit exceeds its bound");
            require(maxSessionUpdates <= 65_536, "Session update limit exceeds its bound");
            require(maxAcceptedTurns <= 65_536, "Accepted turn limit exceeds its engineering bound");
            require(maxQueuedTurns <= Math.min(maxAcceptedTurns, 1_024L), "Queued turn limit exceeds its bound");
            require(maxActiveTurns == 1, "Active turn limit must equal one");
            require(maxInputBytesPerCommand <= 262_144, "Command input limit exceeds its engineering bound");
            require(maxRetainedInputBytes >= maxInputBytesPerCommand && maxRetainedInputBytes <= 268_435_456L,
                    "Retained input limit is invalid");
            require(maxExtraCancelCommands <= Math.multiplyExact(8L, maxAcceptedTurns),
                    "Extra cancellation limit exceeds its bound");
        }

        /** Creates the exact value without filling defaults or authenticating references.
         * @param maxAcceptedTurns exact maxAcceptedTurns value
         * @param maxQueuedTurns exact maxQueuedTurns value
         * @param maxActiveTurns exact maxActiveTurns value
         * @param maxInputBytesPerCommand exact maxInputBytesPerCommand value
         * @param maxRetainedInputBytes exact maxRetainedInputBytes value
         * @param maxAcceptedCommands exact maxAcceptedCommands value
         * @param maxExtraCancelCommands exact maxExtraCancelCommands value
         * @param maxInteractionsPerTurn exact maxInteractionsPerTurn value
         * @return immutable value
         */
        public static SessionLimits of(long maxAcceptedTurns, long maxQueuedTurns, long maxActiveTurns,
                long maxInputBytesPerCommand, long maxRetainedInputBytes, long maxAcceptedCommands,
                long maxExtraCancelCommands, long maxInteractionsPerTurn) {
            return new SessionLimits(maxAcceptedTurns, maxQueuedTurns, maxActiveTurns, maxInputBytesPerCommand,
                    maxRetainedInputBytes, maxAcceptedCommands, maxExtraCancelCommands, maxInteractionsPerTurn, 0, 0, 0, 0);
        }

        /** Creates limits with an independent retained update allowance.
         * The pause-cause allowance remains zero.
         * @param maxAcceptedTurns maximum Turns accepted during one Session lifetime
         * @param maxQueuedTurns maximum simultaneously queued Turns
         * @param maxActiveTurns maximum active Turns, constrained to one
         * @param maxInputBytesPerCommand maximum encoded input bytes admitted by one command
         * @param maxRetainedInputBytes maximum retained command input bytes for one Session
         * @param maxAcceptedCommands total lifetime command capacity including reserved controls
         * @param maxExtraCancelCommands additional cancellation command allowance
         * @param maxInteractionsPerTurn maximum Interactions admitted for one Turn
         * @param maxSessionUpdates independent retained Session update allowance
         * @return immutable limits
         */
        public static SessionLimits of(long maxAcceptedTurns, long maxQueuedTurns, long maxActiveTurns,
                long maxInputBytesPerCommand, long maxRetainedInputBytes, long maxAcceptedCommands,
                long maxExtraCancelCommands, long maxInteractionsPerTurn, long maxSessionUpdates) {
            return new SessionLimits(maxAcceptedTurns, maxQueuedTurns, maxActiveTurns, maxInputBytesPerCommand,
                    maxRetainedInputBytes, maxAcceptedCommands, maxExtraCancelCommands, maxInteractionsPerTurn, maxSessionUpdates, 0, 0, 0);
        }

        /** Creates limits with lifetime pause causes and one reserved release slot per cause.
         * @param maxAcceptedTurns maximum Turns accepted during one Session lifetime
         * @param maxQueuedTurns maximum simultaneously queued Turns
         * @param maxActiveTurns maximum active Turns, constrained to one
         * @param maxInputBytesPerCommand maximum encoded input bytes admitted by one command
         * @param maxRetainedInputBytes maximum retained command input bytes for one Session
         * @param maxAcceptedCommands total lifetime command capacity including reserved controls
         * @param maxExtraCancelCommands additional cancellation command allowance
         * @param maxInteractionsPerTurn maximum Interactions admitted for one Turn
         * @param maxSessionUpdates independent retained Session update allowance
         * @param maxSessionPauseCauses lifetime pause-cause allowance, with a reserved release slot for each cause
         * @return immutable limits
         */
        public static SessionLimits of(long maxAcceptedTurns, long maxQueuedTurns, long maxActiveTurns,
                long maxInputBytesPerCommand, long maxRetainedInputBytes, long maxAcceptedCommands,
                long maxExtraCancelCommands, long maxInteractionsPerTurn, long maxSessionUpdates, long maxSessionPauseCauses) {
            return new SessionLimits(maxAcceptedTurns, maxQueuedTurns, maxActiveTurns, maxInputBytesPerCommand,
                    maxRetainedInputBytes, maxAcceptedCommands, maxExtraCancelCommands, maxInteractionsPerTurn,
                    maxSessionUpdates, maxSessionPauseCauses, 0, 0);
        }
        /** Creates limits with independent lifetime child Session and goal allowances.
         * Each child goal reserves its submission and first settlement command slots.
         * Child work requires both allowances to be positive; both are zero when it is not declared.
         * @param maxAcceptedTurns lifetime Turn limit
         * @param maxQueuedTurns simultaneous queued Turn limit
         * @param maxActiveTurns active Turn limit, constrained to one
         * @param maxInputBytesPerCommand encoded command input bound
         * @param maxRetainedInputBytes retained input bound
         * @param maxAcceptedCommands exact total command capacity including all reserved controls
         * @param maxExtraCancelCommands extra cancellation allowance
         * @param maxInteractionsPerTurn interaction allowance
         * @param maxSessionUpdates lifetime update allowance
         * @param maxSessionPauseCauses lifetime pause-cause allowance
         * @param maxChildSessions lifetime linked child Session allowance, at most 64
         * @param maxChildGoals lifetime child-goal allowance, at most 1,024
         * @return immutable limits without capacity reservation or admission
         */
        public static SessionLimits of(long maxAcceptedTurns, long maxQueuedTurns, long maxActiveTurns,
                long maxInputBytesPerCommand, long maxRetainedInputBytes, long maxAcceptedCommands,
                long maxExtraCancelCommands, long maxInteractionsPerTurn, long maxSessionUpdates,
                long maxSessionPauseCauses, long maxChildSessions, long maxChildGoals) {
            return new SessionLimits(maxAcceptedTurns, maxQueuedTurns, maxActiveTurns, maxInputBytesPerCommand,
                    maxRetainedInputBytes, maxAcceptedCommands, maxExtraCancelCommands, maxInteractionsPerTurn,
                    maxSessionUpdates, maxSessionPauseCauses, maxChildSessions, maxChildGoals);
        }

        /** Returns the lifetime linked child Session allowance.
         * @return allowance, or zero for profiles without child work
         */
        public long maxChildSessions() { return maxChildSessions; }

        /** Returns the lifetime child-goal allowance, each with one reserved initial settlement slot.
         * @return allowance, or zero for profiles without child work
         */
        public long maxChildGoals() { return maxChildGoals; }

        /** Returns the lifetime pause-cause allowance.
         * @return lifetime pause-cause allowance, with a reserved release slot for each cause
         */
        public long maxSessionPauseCauses() { return maxSessionPauseCauses; }

        /** Returns the maximum retained UPDATE_SESSION commands, independent of control reserves.
         * @return independent retained Session update allowance
         */
        public long maxSessionUpdates() { return maxSessionUpdates; }

        /** Returns the maximum Turns accepted during one Session lifetime.
         * @return maximum Turns accepted during one Session lifetime
         */
        public long maxAcceptedTurns() {
            return maxAcceptedTurns;
        }

        /** Returns the maximum simultaneously queued Turns.
         * @return maximum simultaneously queued Turns
         */
        public long maxQueuedTurns() {
            return maxQueuedTurns;
        }

        /** Returns the maximum active Turns, constrained to one.
         * @return maximum active Turns, constrained to one
         */
        public long maxActiveTurns() {
            return maxActiveTurns;
        }

        /** Returns the maximum encoded input bytes admitted by one command.
         * @return maximum encoded input bytes admitted by one command
         */
        public long maxInputBytesPerCommand() {
            return maxInputBytesPerCommand;
        }

        /** Returns the maximum retained command input bytes for one Session.
         * @return maximum retained command input bytes for one Session
         */
        public long maxRetainedInputBytes() {
            return maxRetainedInputBytes;
        }

        /** Returns the total lifetime command capacity including reserved controls.
         * @return total lifetime command capacity including reserved controls
         */
        public long maxAcceptedCommands() {
            return maxAcceptedCommands;
        }

        /** Returns the additional cancellation command allowance.
         * @return additional cancellation command allowance
         */
        public long maxExtraCancelCommands() {
            return maxExtraCancelCommands;
        }

        /** Returns the maximum Interactions admitted for one Turn.
         * @return maximum Interactions admitted for one Turn
         */
        public long maxInteractionsPerTurn() {
            return maxInteractionsPerTurn;
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof SessionLimits that && maxAcceptedTurns == that.maxAcceptedTurns
                    && maxQueuedTurns == that.maxQueuedTurns && maxActiveTurns == that.maxActiveTurns
                    && maxInputBytesPerCommand == that.maxInputBytesPerCommand
                    && maxRetainedInputBytes == that.maxRetainedInputBytes
                    && maxAcceptedCommands == that.maxAcceptedCommands
                    && maxExtraCancelCommands == that.maxExtraCancelCommands
                    && maxInteractionsPerTurn == that.maxInteractionsPerTurn
                    && maxSessionUpdates == that.maxSessionUpdates && maxSessionPauseCauses == that.maxSessionPauseCauses
                    && maxChildSessions == that.maxChildSessions && maxChildGoals == that.maxChildGoals;
        }

        @Override
        public int hashCode() {
            return Objects.hash(maxAcceptedTurns, maxQueuedTurns, maxActiveTurns, maxInputBytesPerCommand,
                    maxRetainedInputBytes, maxAcceptedCommands, maxExtraCancelCommands, maxInteractionsPerTurn, maxSessionUpdates, maxSessionPauseCauses, maxChildSessions, maxChildGoals);
        }

        @Override
        public String toString() {
            return "SessionLimits[redacted]";
        }
    }

    /** Page size, snapshot lifetime, cursor lifetime and concurrent observation limits. Structural validity grants no authority.
     */
    public static final class ObservationLimits {
        private final long maxPageItems;
        private final long maxPageBytes;
        private final long snapshotMaxAgeSeconds;
        private final long cursorMaxAgeSeconds;
        private final long maxConcurrentSnapshotsPerOwner;

        private ObservationLimits(long maxPageItems, long maxPageBytes, long snapshotMaxAgeSeconds,
                long cursorMaxAgeSeconds, long maxConcurrentSnapshotsPerOwner) {
            this.maxPageItems = WireScalars.positiveCount(maxPageItems, "maxPageItems");
            this.maxPageBytes = WireScalars.positiveCount(maxPageBytes, "maxPageBytes");
            this.snapshotMaxAgeSeconds = WireScalars.positiveCount(snapshotMaxAgeSeconds, "snapshotMaxAgeSeconds");
            this.cursorMaxAgeSeconds = WireScalars.positiveCount(cursorMaxAgeSeconds, "cursorMaxAgeSeconds");
            this.maxConcurrentSnapshotsPerOwner = WireScalars.positiveCount(maxConcurrentSnapshotsPerOwner,
                    "maxConcurrentSnapshotsPerOwner");
            require(maxPageItems <= 100 && maxPageBytes == 4_194_304, "Observation page limits are invalid");
            require(snapshotMaxAgeSeconds >= 30 && snapshotMaxAgeSeconds <= 300, "Snapshot age limit is invalid");
            require(cursorMaxAgeSeconds >= 30 && cursorMaxAgeSeconds <= 900, "Cursor age limit is invalid");
            require(maxConcurrentSnapshotsPerOwner <= 32, "Snapshot concurrency limit is invalid");
        }

        /** Creates the exact value without filling defaults or authenticating references.
         * @param maxPageItems exact maxPageItems value
         * @param maxPageBytes exact maxPageBytes value
         * @param snapshotMaxAgeSeconds exact snapshotMaxAgeSeconds value
         * @param cursorMaxAgeSeconds exact cursorMaxAgeSeconds value
         * @param maxConcurrentSnapshotsPerOwner exact maxConcurrentSnapshotsPerOwner value
         * @return immutable value
         */
        public static ObservationLimits of(long maxPageItems, long maxPageBytes, long snapshotMaxAgeSeconds,
                long cursorMaxAgeSeconds, long maxConcurrentSnapshotsPerOwner) {
            return new ObservationLimits(maxPageItems, maxPageBytes, snapshotMaxAgeSeconds, cursorMaxAgeSeconds,
                    maxConcurrentSnapshotsPerOwner);
        }

        /** Returns the maximum items in one observation page.
         * @return maximum items in one observation page
         */
        public long maxPageItems() {
            return maxPageItems;
        }

        /** Returns the maximum encoded bytes in one observation page.
         * @return maximum encoded bytes in one observation page
         */
        public long maxPageBytes() {
            return maxPageBytes;
        }

        /** Returns the maximum snapshot age in seconds.
         * @return maximum snapshot age in seconds
         */
        public long snapshotMaxAgeSeconds() {
            return snapshotMaxAgeSeconds;
        }

        /** Returns the maximum cursor age in seconds.
         * @return maximum cursor age in seconds
         */
        public long cursorMaxAgeSeconds() {
            return cursorMaxAgeSeconds;
        }

        /** Returns the maximum concurrent snapshots for one owner.
         * @return maximum concurrent snapshots for one owner
         */
        public long maxConcurrentSnapshotsPerOwner() {
            return maxConcurrentSnapshotsPerOwner;
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof ObservationLimits that && maxPageItems == that.maxPageItems
                    && maxPageBytes == that.maxPageBytes && snapshotMaxAgeSeconds == that.snapshotMaxAgeSeconds
                    && cursorMaxAgeSeconds == that.cursorMaxAgeSeconds
                    && maxConcurrentSnapshotsPerOwner == that.maxConcurrentSnapshotsPerOwner;
        }

        @Override
        public int hashCode() {
            return Objects.hash(maxPageItems, maxPageBytes, snapshotMaxAgeSeconds, cursorMaxAgeSeconds,
                    maxConcurrentSnapshotsPerOwner);
        }

        @Override
        public String toString() {
            return "ObservationLimits[redacted]";
        }
    }

    /** Maximum payload size of an individual retained material. Structural validity grants no authority.
     */
    public static final class MaterialLimits {
        private final long maxPayloadBytesPerMaterial;

        private MaterialLimits(long maxPayloadBytesPerMaterial) {
            this.maxPayloadBytesPerMaterial = WireScalars.positiveCount(maxPayloadBytesPerMaterial,
                    "maxPayloadBytesPerMaterial");
            require(maxPayloadBytesPerMaterial == 16_777_216, "Material payload limit is invalid");
        }

        /** Creates the exact value without filling defaults or authenticating references.
         * @param maxPayloadBytesPerMaterial exact maxPayloadBytesPerMaterial value
         * @return immutable value
         */
        public static MaterialLimits of(long maxPayloadBytesPerMaterial) {
            return new MaterialLimits(maxPayloadBytesPerMaterial);
        }

        /** Returns the maximum canonical payload bytes in one material.
         * @return maximum canonical payload bytes in one material
         */
        public long maxPayloadBytesPerMaterial() {
            return maxPayloadBytesPerMaterial;
        }

        /** Returns the canonical UTF-8 schema-byte measurement rule.
         * @return canonical UTF-8 schema-byte measurement rule
         */
        public String payloadByteMetric() {
            return "UTF8_CANONICAL_SCHEMA_BYTES";
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof MaterialLimits that
                    && maxPayloadBytesPerMaterial == that.maxPayloadBytesPerMaterial;
        }

        @Override
        public int hashCode() {
            return Objects.hash(maxPayloadBytesPerMaterial);
        }

        @Override
        public String toString() {
            return "MaterialLimits[redacted]";
        }
    }

    /** Independent shared-domain Memory bounds. Zero capability is represented by absence. */
    public record MemoryLimits(long maxClaims,long maxClaimRevisions,long maxSources,long maxSourcesPerClaim,
            long maxClaimTextBytes,long maxRetainedClaimTextBytes,long maxContributions,long maxSourceRevocations,long maxAdmittedObservationBytes,long maxRetainedDependencyReferences,long maxRetainedEvidenceBytesPerSession,long maxStepEvidenceBytes,long maxMessageLineageBytes) {
        /**
         * Constructs the one supported Memory bound set.
         * Every component must equal its value in {@link #standard()}; absence, rather than zero limits, disables this component.
         *
         * @param maxClaims maximum retained claims
         * @param maxClaimRevisions maximum retained claim revisions
         * @param maxSources maximum retained source identities
         * @param maxSourcesPerClaim maximum distinct sources for one claim
         * @param maxClaimTextBytes maximum UTF-8 text bytes for one claim
         * @param maxRetainedClaimTextBytes aggregate retained claim-text byte bound
         * @param maxContributions contribution-command allowance
         * @param maxSourceRevocations source-revocation command allowance
         * @param maxAdmittedObservationBytes admitted Memory observation byte bound
         * @param maxRetainedDependencyReferences retained source-dependency reference bound
         * @param maxRetainedEvidenceBytesPerSession retained Memory evidence byte bound per Session
         * @param maxStepEvidenceBytes evidence byte bound for one step
         * @param maxMessageLineageBytes lineage byte bound for one message
         * @throws IllegalArgumentException if any supplied value differs from the supported standard
         */
        public MemoryLimits { require(maxClaims==64 && maxClaimRevisions==128 && maxSources==256 && maxSourcesPerClaim==8
                && maxClaimTextBytes==4096 && maxRetainedClaimTextBytes==524288 && maxContributions==128 && maxSourceRevocations==256 && maxAdmittedObservationBytes==3145728 && maxRetainedDependencyReferences==8192 && maxRetainedEvidenceBytesPerSession==16777216 && maxStepEvidenceBytes==4194304 && maxMessageLineageBytes==4096,
                "Memory limits are unsupported"); }
        /**
         * Returns the supported Memory bounds without reserving storage or granting Memory authority.
         *
         * @return the fixed validated Memory bound set
         */
        public static MemoryLimits standard(){return new MemoryLimits(64,128,256,8,4096,524288,128,256,3145728,8192,16777216,4194304,4096);}
    }
    /** One explicitly supported preparation policy. Names select Host bindings, not permissions. */
    public record ContextPolicy(ContextPreparationRequest.Kind kind, String policyId) {
        /**
         * Validates one exact preparation-kind and Host-policy identity.
         *
         * @param kind non-null preparation kind
         * @param policyId opaque Host binding identifier, not a permission or model credential
         */
        public ContextPolicy {
            Objects.requireNonNull(kind, "kind");
            WireScalars.opaqueRef(policyId, "policyId");
        }
        @Override public String toString() { return "ContextPolicy[redacted]"; }
    }

    /** Exact Context policy declaration; bounds alone never imply a supported preparation kind. */
    public record ContextCapabilities(List<ContextPolicy> policies, long maxConcurrentExecutionsPerRun) {
        /**
         * Canonical schema identifier for the explicit Context capability declaration.
         */
        public static final String SCHEMA = "cfa.context-capabilities/1";
        /**
         * Retains a nonempty, strictly ordered set of unique Context policies.
         *
         * @param policies one to sixteen policies ordered by kind name and then policy identifier
         * @param maxConcurrentExecutionsPerRun supported execution concurrency, which must be one
         * @throws IllegalArgumentException if concurrency, policy count or strict ordering is unsupported
         */
        public ContextCapabilities {
            policies = copy(policies, 1, 16, "policies");
            require(maxConcurrentExecutionsPerRun == 1, "Context concurrency is unsupported");
            ContextPolicy previous = null;
            for (ContextPolicy policy : policies) {
                if (previous != null) {
                    int kindOrder = previous.kind().name().compareTo(policy.kind().name());
                    require(kindOrder < 0 || kindOrder == 0 && previous.policyId().compareTo(policy.policyId()) < 0,
                            "Context policies must be unique and ordered");
                }
                previous = policy;
            }
        }
        /**
         * Returns the schema of this Context policy declaration.
         *
         * @return the fixed {@link #SCHEMA} identifier
         */
        public String schemaVersion() { return SCHEMA; }
        /**
         * Checks whether this exact kind and policy pair is declared.
         *
         * @param kind non-null preparation kind
         * @param policyId opaque policy identity to match exactly
         * @return whether the pair occurs in the retained policies; this grants no source permission
         */
        public boolean supports(ContextPreparationRequest.Kind kind, String policyId) {
            Objects.requireNonNull(kind, "kind");
            WireScalars.opaqueRef(policyId, "policyId");
            return policies.contains(new ContextPolicy(kind, policyId));
        }
        @Override public String toString() { return "ContextCapabilities[redacted]"; }
    }

    /** Structural retained-work bounds; these do not declare a physical model token limit. */
    public record ContextLimits(long maxPreparations,long maxPendingPreparations,long maxRetainedCandidateBytes,
            long maxCandidateBytes,long maxSourceItems,long maxQueryCharacters,long maxSummaryCharacters,
            long maxRetrievalItems,long maxAdoptionsPerPreparation,long maxModelAttemptsPerPreparation) {
        /**
         * Validates bounded Context work and retained candidates.
         * These structural limits do not declare a model's physical token window.
         *
         * @param maxPreparations preparation allowance from one through 128
         * @param maxPendingPreparations pending allowance from one through sixteen, no greater than total preparations
         * @param maxRetainedCandidateBytes aggregate candidate byte bound, at most sixteen MiB
         * @param maxCandidateBytes per-candidate byte bound, at most one MiB and no greater than the aggregate bound
         * @param maxSourceItems source-item bound from one through 65,536
         * @param maxQueryCharacters query-character bound from one through 16,384
         * @param maxSummaryCharacters summary-character bound from one through 65,536
         * @param maxRetrievalItems retrieval-item bound from one through 256
         * @param maxAdoptionsPerPreparation adoption bound from one through 128 for one preparation
         * @param maxModelAttemptsPerPreparation model-attempt bound from one through sixteen for one preparation
         * @throws IllegalArgumentException if a bound or a cross-bound relation is unsupported
         */
        public ContextLimits {
            require(maxPreparations>=1&&maxPreparations<=128&&maxPendingPreparations>=1&&maxPendingPreparations<=16&&maxPendingPreparations<=maxPreparations,"Context preparation bound");
            require(maxRetainedCandidateBytes>=1&&maxRetainedCandidateBytes<=16777216&&maxCandidateBytes>=1&&maxCandidateBytes<=1048576&&maxCandidateBytes<=maxRetainedCandidateBytes,"Context material bound");
            require(maxSourceItems>=1&&maxSourceItems<=65536&&maxQueryCharacters>=1&&maxQueryCharacters<=16384&&maxSummaryCharacters>=1&&maxSummaryCharacters<=65536,"Context source bound");
            require(maxRetrievalItems>=1&&maxRetrievalItems<=256&&maxAdoptionsPerPreparation>=1&&maxAdoptionsPerPreparation<=128&&maxModelAttemptsPerPreparation>=1&&maxModelAttemptsPerPreparation<=16,"Context observation bound");
        }
        /**
         * Returns the standard Context work bounds without enabling a preparation policy.
         *
         * @return the validated standard Context bound set
         */
        public static ContextLimits standard(){return new ContextLimits(64,8,16777216,1048576,65536,16384,65536,64,64,4);}
    }
    /** Explicit bounded source reconstruction; these limits never grant a source capability. */
    public record ForkLimits(long maxDepth, long maxSourceFacts, long maxSourceMessages, long maxSourceBytes) {
        /**
         * Validates finite bounds for reconstructing original fork sources.
         *
         * @param maxDepth fork depth from one through sixteen
         * @param maxSourceFacts source-fact bound from one through 65,536
         * @param maxSourceMessages source-message bound from one through 65,536
         * @param maxSourceBytes source-byte bound from one through 64 MiB
         * @throws IllegalArgumentException if any bound is outside its supported range
         */
        public ForkLimits {
            require(maxDepth >= 1 && maxDepth <= 16, "Fork depth is outside its bound");
            require(maxSourceFacts >= 1 && maxSourceFacts <= 65_536, "Fork source facts are outside their bound");
            require(maxSourceMessages >= 1 && maxSourceMessages <= 65_536, "Fork source messages are outside their bound");
            require(maxSourceBytes >= 1 && maxSourceBytes <= 67_108_864, "Fork source bytes are outside their bound");
        }
        /**
         * Returns the maximum supported fork reconstruction bounds.
         *
         * @return a validated bound set; no source-disclosure authority is granted
         */
        public static ForkLimits standard() { return new ForkLimits(16, 65_536, 65_536, 67_108_864); }
    }

    /**
     * Immutable compound bounds; optional components do not themselves enable a capability.
     * Constructing this value does not reserve physical capacity or authenticate source references.
     */
    public static final class Limits {
        private final SessionLimits session;
        private final ObservationLimits observation;
        private final MaterialLimits materials;
        private final Optional<MemoryLimits> memory;
        private final Optional<ContextLimits> context;
        private final Optional<ForkLimits> forks;

        private Limits(SessionLimits session, ObservationLimits observation, MaterialLimits materials) {
            this(session,observation,materials,Optional.empty());
        }
        private Limits(SessionLimits session, ObservationLimits observation, MaterialLimits materials,Optional<MemoryLimits> memory) {
            this(session,observation,materials,memory,Optional.empty());
        }
        private Limits(SessionLimits session,ObservationLimits observation,MaterialLimits materials,Optional<MemoryLimits> memory,Optional<ContextLimits> context) {
            this(session,observation,materials,memory,context,Optional.empty());
        }
        private Limits(SessionLimits session,ObservationLimits observation,MaterialLimits materials,Optional<MemoryLimits> memory,Optional<ContextLimits> context,Optional<ForkLimits> forks) {
            this.forks=Objects.requireNonNull(forks,"forks");
            this.context=Objects.requireNonNull(context,"context");
            this.memory=Objects.requireNonNull(memory,"memory");
            this.session = Objects.requireNonNull(session, "session");
            this.observation = Objects.requireNonNull(observation, "observation");
            this.materials = Objects.requireNonNull(materials, "materials");
        }

        /** Creates the exact value without filling defaults or authenticating references.
         * @param session exact session value
         * @param observation exact observation value
         * @param materials exact materials value
         * @return immutable value
         */
        public static Limits of(SessionLimits session, ObservationLimits observation, MaterialLimits materials) {
            return new Limits(session, observation, materials);
        }
        /**
         * Creates exact limits with an explicit optional Memory component.
         *
         * @param session non-null Session admission and control bounds
         * @param observation non-null observation and cursor bounds
         * @param materials non-null retained-material bounds
         * @param memory Memory bounds, or empty; the optional container must be non-null
         * @return immutable limits with no Context or fork component
         */
        public static Limits of(SessionLimits session,ObservationLimits observation,MaterialLimits materials,Optional<MemoryLimits> memory){return new Limits(session,observation,materials,memory);}
        /**
         * Returns the declared optional Memory bounds.
         *
         * @return the original Memory component, or empty
         */
        public Optional<MemoryLimits> memory(){return memory;}
        /**
         * Returns the declared optional Context bounds.
         *
         * @return the original Context component, or empty; bounds alone do not enable policies
         */
        public Optional<ContextLimits> context(){return context;}
        /**
         * Returns the declared optional fork reconstruction bounds.
         *
         * @return the original fork component, or empty; no source permission is implied
         */
        public Optional<ForkLimits> forks(){return forks;}
        /**
         * Creates complete limits with explicitly present or absent optional components.
         *
         * @param session non-null Session admission and control bounds
         * @param observation non-null observation and cursor bounds
         * @param materials non-null retained-material bounds
         * @param memory non-null optional Memory bounds
         * @param context non-null optional Context bounds
         * @param forks non-null optional fork bounds
         * @return immutable limits; complete capability consistency is checked when constructing a profile
         */
        public static Limits of(SessionLimits session,ObservationLimits observation,MaterialLimits materials,Optional<MemoryLimits> memory,Optional<ContextLimits> context,Optional<ForkLimits> forks){return new Limits(session,observation,materials,memory,context,forks);}
        /**
         * Creates exact limits with optional Memory and Context components.
         *
         * @param session non-null Session admission and control bounds
         * @param observation non-null observation and cursor bounds
         * @param materials non-null retained-material bounds
         * @param memory non-null optional Memory bounds
         * @param context non-null optional Context bounds
         * @return immutable limits with no fork component
         */
        public static Limits of(SessionLimits session,ObservationLimits observation,MaterialLimits materials,Optional<MemoryLimits> memory,Optional<ContextLimits> context){return new Limits(session,observation,materials,memory,context);}

        /** Returns the Session admission and control capacity limits.
         * @return Session admission and control capacity limits
         */
        public SessionLimits session() {
            return session;
        }

        /** Returns the bounded observation and cursor limits.
         * @return bounded observation and cursor limits
         */
        public ObservationLimits observation() {
            return observation;
        }

        /** Returns the canonical material size limits.
         * @return canonical material size limits
         */
        public MaterialLimits materials() {
            return materials;
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof Limits that && session.equals(that.session)
                    && observation.equals(that.observation) && materials.equals(that.materials) && memory.equals(that.memory) && context.equals(that.context) && forks.equals(that.forks);
        }

        @Override
        public int hashCode() {
            return Objects.hash(session, observation, materials, memory, context, forks);
        }

        @Override
        public String toString() {
            return "Limits[redacted]";
        }
    }

    /** Retention variant for a process-local authority. Structural validity grants no authority.
     */
    public static final class LocalRetention implements Retention {
        private LocalRetention() {
        }

        /** Creates the exact value without filling defaults or authenticating references.
         * @return immutable value
         */
        public static LocalRetention of() {
            return new LocalRetention();
        }

        /** Returns the execution, retention or recovery kind declared by this value.
         * @return execution, retention or recovery kind declared by this value
         */
        public String kind() {
            return "OWNER_INCARNATION";
        }

        /** Returns the receipt retention rule for this authority lifetime.
         * @return receipt retention rule for this authority lifetime
         */
        public String receiptRetention() {
            return "UNTIL_OWNER_END";
        }

        /** Returns the event retention rule for this authority lifetime.
         * @return event retention rule for this authority lifetime
         */
        public String eventRetention() {
            return "UNTIL_OWNER_END";
        }

        /** Returns the garbage-collection policy for keys in an open scope.
         * @return garbage-collection policy for keys in an open scope
         */
        public String openScopeKeyGc() {
            return "DISALLOWED";
        }

        /** Returns the retention rule for the parent CREATE index independently of child payloads.
         * @return retention rule for the parent CREATE index independently of child payloads
         */
        public String parentCreateIndex() {
            return "INDEPENDENT_OF_CHILD_PAYLOAD";
        }

        /** Returns the garbage-collection policy for unresolved material roots.
         * @return garbage-collection policy for unresolved material roots
         */
        public String unresolvedRootGc() {
            return "BLOCKED";
        }

        /** Returns the declared erase support.
         * @return declared erase support
         */
        public String erase() {
            return "UNSUPPORTED";
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof LocalRetention;
        }

        @Override
        public int hashCode() {
            return Objects.hash("LocalRetention");
        }

        @Override
        public String toString() {
            return "LocalRetention[redacted]";
        }
    }

    /** Declared retention periods for sealed receipts and stable events. Structural validity grants no authority.
     */
    public static final class PgRetention implements Retention {
        private final long receiptAfterSealSeconds;
        private final long stableEventAfterSealOrCommitSeconds;

        private PgRetention(long receiptAfterSealSeconds, long stableEventAfterSealOrCommitSeconds) {
            this.receiptAfterSealSeconds = WireScalars.positiveCount(receiptAfterSealSeconds, "receiptAfterSealSeconds");
            this.stableEventAfterSealOrCommitSeconds = WireScalars.positiveCount(stableEventAfterSealOrCommitSeconds,
                    "stableEventAfterSealOrCommitSeconds");
            require(receiptAfterSealSeconds == 604_800 && stableEventAfterSealOrCommitSeconds == 86_400,
                    "PG retention periods are invalid");
        }

        /** Creates the exact value without filling defaults or authenticating references.
         * @param receiptAfterSealSeconds exact receiptAfterSealSeconds value
         * @param stableEventAfterSealOrCommitSeconds exact stableEventAfterSealOrCommitSeconds value
         * @return immutable value
         */
        public static PgRetention of(long receiptAfterSealSeconds, long stableEventAfterSealOrCommitSeconds) {
            return new PgRetention(receiptAfterSealSeconds, stableEventAfterSealOrCommitSeconds);
        }

        /** Returns the minimum receipt retention period after sealing, in seconds.
         * @return minimum receipt retention period after sealing, in seconds
         */
        public long receiptAfterSealSeconds() {
            return receiptAfterSealSeconds;
        }

        /** Returns the minimum stable-event retention period after sealing or commit, in seconds.
         * @return minimum stable-event retention period after sealing or commit, in seconds
         */
        public long stableEventAfterSealOrCommitSeconds() {
            return stableEventAfterSealOrCommitSeconds;
        }

        /** Returns the execution, retention or recovery kind declared by this value.
         * @return execution, retention or recovery kind declared by this value
         */
        public String kind() {
            return "SEALED_SCOPE_MINIMUM";
        }

        /** Returns the required deployment requalification rule before restored data may be served.
         * @return required deployment requalification rule before restored data may be served
         */
        public String restorePolicy() {
            return "NO_SERVING_UNTIL_DEPLOYMENT_REQUALIFIED";
        }

        /** Returns the garbage-collection policy for keys in an open scope.
         * @return garbage-collection policy for keys in an open scope
         */
        public String openScopeKeyGc() {
            return "DISALLOWED";
        }

        /** Returns the retention rule for the parent CREATE index independently of child payloads.
         * @return retention rule for the parent CREATE index independently of child payloads
         */
        public String parentCreateIndex() {
            return "INDEPENDENT_OF_CHILD_PAYLOAD";
        }

        /** Returns the garbage-collection policy for unresolved material roots.
         * @return garbage-collection policy for unresolved material roots
         */
        public String unresolvedRootGc() {
            return "BLOCKED";
        }

        /** Returns the declared erase support.
         * @return declared erase support
         */
        public String erase() {
            return "UNSUPPORTED";
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof PgRetention that && receiptAfterSealSeconds == that.receiptAfterSealSeconds
                    && stableEventAfterSealOrCommitSeconds == that.stableEventAfterSealOrCommitSeconds;
        }

        @Override
        public int hashCode() {
            return Objects.hash(receiptAfterSealSeconds, stableEventAfterSealOrCommitSeconds);
        }

        @Override
        public String toString() {
            return "PgRetention[redacted]";
        }
    }

    /** Control recovery variant for a process-local authority. Structural validity grants no authority.
     */
    public static final class LocalControlRecovery implements ControlRecovery {
        private LocalControlRecovery() {
        }

        /** Creates the exact value without filling defaults or authenticating references.
         * @return immutable value
         */
        public static LocalControlRecovery of() {
            return new LocalControlRecovery();
        }

        /** Returns the execution, retention or recovery kind declared by this value.
         * @return execution, retention or recovery kind declared by this value
         */
        public String kind() {
            return "SINGLE_DELIVERY";
        }

        /** Returns the maximum claim attempts allowed for one command.
         * @return maximum claim attempts allowed for one command
         */
        public long maxClaimsPerCommand() {
            return 1L;
        }

        /** Returns the required evidence basis for command application.
         * @return required evidence basis for command application
         */
        public String applicationBasis() {
            return "EXPLICIT_CONTROL_ACK";
        }

        /** Returns the rule for refining or conflicting late control evidence.
         * @return rule for refining or conflicting late control evidence
         */
        public String lateEvidence() {
            return "REFINE_OR_REPORT_CONFLICT";
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof LocalControlRecovery;
        }

        @Override
        public int hashCode() {
            return Objects.hash("LocalControlRecovery");
        }

        @Override
        public String toString() {
            return "LocalControlRecovery[redacted]";
        }
    }

    /** Declared recovery claim, lease and retry bounds for PostgreSQL control processing. Structural validity grants no authority.
     */
    public static final class PgControlRecovery implements ControlRecovery {
        private final long maxClaimsPerCommand;
        private final long claimLeaseSeconds;
        private final List<Long> retryBackoffSeconds;

        private PgControlRecovery(long maxClaimsPerCommand, long claimLeaseSeconds, List<Long> retryBackoffSeconds) {
            this.maxClaimsPerCommand = WireScalars.positiveCount(maxClaimsPerCommand, "maxClaimsPerCommand");
            this.claimLeaseSeconds = WireScalars.positiveCount(claimLeaseSeconds, "claimLeaseSeconds");
            this.retryBackoffSeconds = copy(retryBackoffSeconds, 7, 7, "retryBackoffSeconds");
            require(maxClaimsPerCommand == 8 && claimLeaseSeconds == 30
                    && this.retryBackoffSeconds.equals(List.of(1L, 2L, 4L, 8L, 16L, 30L, 30L)),
                    "PG claim recovery limits are invalid");
        }

        /** Creates the exact value without filling defaults or authenticating references.
         * @param maxClaimsPerCommand exact maxClaimsPerCommand value
         * @param claimLeaseSeconds exact claimLeaseSeconds value
         * @param retryBackoffSeconds exact retryBackoffSeconds value
         * @return immutable value
         */
        public static PgControlRecovery of(long maxClaimsPerCommand, long claimLeaseSeconds,
                List<Long> retryBackoffSeconds) {
            return new PgControlRecovery(maxClaimsPerCommand, claimLeaseSeconds, retryBackoffSeconds);
        }

        /** Returns the maximum claim attempts allowed for one command.
         * @return maximum claim attempts allowed for one command
         */
        public long maxClaimsPerCommand() {
            return maxClaimsPerCommand;
        }

        /** Returns the duration of one command claim lease in seconds.
         * @return duration of one command claim lease in seconds
         */
        public long claimLeaseSeconds() {
            return claimLeaseSeconds;
        }

        /** Returns the ordered delays in seconds before subsequent claims.
         * @return ordered delays in seconds before subsequent claims
         */
        public List<Long> retryBackoffSeconds() {
            return retryBackoffSeconds;
        }

        /** Returns the execution, retention or recovery kind declared by this value.
         * @return execution, retention or recovery kind declared by this value
         */
        public String kind() {
            return "IDEMPOTENT_SAME_TARGET";
        }

        /** Returns the rule that closes exhausted claims while retaining unknown application knowledge.
         * @return rule that closes exhausted claims while retaining unknown application knowledge
         */
        public String exhaustion() {
            return "KEEP_UNKNOWN_CLOSE_CLAIMS";
        }

        /** Returns the required evidence basis for command application.
         * @return required evidence basis for command application
         */
        public String applicationBasis() {
            return "EXPLICIT_CONTROL_ACK";
        }

        /** Returns the rule for refining or conflicting late control evidence.
         * @return rule for refining or conflicting late control evidence
         */
        public String lateEvidence() {
            return "REFINE_OR_REPORT_CONFLICT";
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof PgControlRecovery that && maxClaimsPerCommand == that.maxClaimsPerCommand
                    && claimLeaseSeconds == that.claimLeaseSeconds
                    && retryBackoffSeconds.equals(that.retryBackoffSeconds);
        }

        @Override
        public int hashCode() {
            return Objects.hash(maxClaimsPerCommand, claimLeaseSeconds, retryBackoffSeconds);
        }

        @Override
        public String toString() {
            return "PgControlRecovery[redacted]";
        }
    }

    /** Declared writer and supported reader identities for protocol and retained material formats. Structural validity grants no authority.
     */
    public static final class Formats {
        private final String wireWriter;
        private final List<String> wireReaders;
        private final String intentWriter;
        private final List<String> intentReaders;
        private final String profileWriter;
        private final List<String> profileReaders;
        private final List<String> materialWriters;
        private final List<String> materialReaders;

        private Formats(String wireWriter, List<String> wireReaders, String intentWriter, List<String> intentReaders,
                String profileWriter, List<String> profileReaders, List<String> materialWriters,
                List<String> materialReaders) {
            this.wireWriter = Objects.requireNonNull(wireWriter, "wireWriter");
            this.wireReaders = copy(wireReaders, 1, 1, "wireReaders");
            this.intentWriter = Objects.requireNonNull(intentWriter, "intentWriter");
            this.intentReaders = copy(intentReaders, 1, 1, "intentReaders");
            this.profileWriter = Objects.requireNonNull(profileWriter, "profileWriter");
            this.profileReaders = copy(profileReaders, 1, 1, "profileReaders");
            this.materialWriters = copy(materialWriters, 1, 64, "materialWriters");
            this.materialReaders = copy(materialReaders, 1, 64, "materialReaders");
            EffectiveProfileContracts.validateFormats(this);
        }

        /** Creates the exact value without filling defaults or authenticating references.
         * @param wireWriter exact wireWriter value
         * @param wireReaders exact wireReaders value
         * @param intentWriter exact intentWriter value
         * @param intentReaders exact intentReaders value
         * @param profileWriter exact profileWriter value
         * @param profileReaders exact profileReaders value
         * @param materialWriters exact materialWriters value
         * @param materialReaders exact materialReaders value
         * @return immutable value
         */
        public static Formats of(String wireWriter, List<String> wireReaders, String intentWriter,
                List<String> intentReaders, String profileWriter, List<String> profileReaders,
                List<String> materialWriters, List<String> materialReaders) {
            return new Formats(wireWriter, wireReaders, intentWriter, intentReaders, profileWriter, profileReaders,
                    materialWriters, materialReaders);
        }

        /** Returns the wire version emitted by this profile.
         * @return wire version emitted by this profile
         */
        public String wireWriter() {
            return wireWriter;
        }

        /** Returns the wire versions accepted by this profile.
         * @return wire versions accepted by this profile
         */
        public List<String> wireReaders() {
            return wireReaders;
        }

        /** Returns the command-intent format emitted by this profile.
         * @return command-intent format emitted by this profile
         */
        public String intentWriter() {
            return intentWriter;
        }

        /** Returns the command-intent formats accepted by this profile.
         * @return command-intent formats accepted by this profile
         */
        public List<String> intentReaders() {
            return intentReaders;
        }

        /** Returns the effective-profile format emitted by this profile.
         * @return effective-profile format emitted by this profile
         */
        public String profileWriter() {
            return profileWriter;
        }

        /** Returns the effective-profile formats accepted by this profile.
         * @return effective-profile formats accepted by this profile
         */
        public List<String> profileReaders() {
            return profileReaders;
        }

        /** Returns the ordered material formats emitted by this profile.
         * @return ordered material formats emitted by this profile
         */
        public List<String> materialWriters() {
            return materialWriters;
        }

        /** Returns the ordered material formats accepted by this profile.
         * @return ordered material formats accepted by this profile
         */
        public List<String> materialReaders() {
            return materialReaders;
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof Formats that && wireWriter.equals(that.wireWriter)
                    && wireReaders.equals(that.wireReaders) && intentWriter.equals(that.intentWriter)
                    && intentReaders.equals(that.intentReaders) && profileWriter.equals(that.profileWriter)
                    && profileReaders.equals(that.profileReaders) && materialWriters.equals(that.materialWriters)
                    && materialReaders.equals(that.materialReaders);
        }

        @Override
        public int hashCode() {
            return Objects.hash(wireWriter, wireReaders, intentWriter, intentReaders, profileWriter, profileReaders,
                    materialWriters, materialReaders);
        }

        @Override
        public String toString() {
            return "Formats[redacted]";
        }
    }

    /**
     * Creates a current Local declaration with no optional capabilities.
     * The exact reserve formula is computed from the supplied bounds. No runtime is enabled or capacity reserved.
     *
     * @param authorityIncarnation original authority incarnation identity retained by the declaration
     * @param limits non-null complete bounds used to compute exact command reserves
     * @return a validated Local profile bound to its canonical content digest
     */
    public static EffectiveProfile local(String authorityIncarnation, Limits limits) {
        return EffectiveProfileContracts.local(authorityIncarnation, Objects.requireNonNull(limits, "limits"));
    }

    /**
     * Creates a bounded declaration for a new Session from the original advertised profile.
     * Retains all capabilities, reduces only the requested Session bounds, and recomputes reserves from the complete result.
     *
     * @param base original advertised profile whose immutable authority facts are retained
     * @param turns requested Session Turn bound, no larger than the original allowance
     * @param queued requested queued-Turn bound, no larger than the requested Turn or original queue allowance
     * @param inputBytes requested per-command input byte bound, no larger than the original allowance
     * @return a content-bound profile with validated reduced bounds and recomputed reserves
     */
    public static EffectiveProfile restrictSessionLimits(EffectiveProfile base, long turns, long queued, long inputBytes) {
        return EffectiveProfileContracts.restrictSessionLimits(base, turns, queued, inputBytes);
    }

    /**
     * Adds bounded Session updates to a declaration for newly created Sessions.
     *
     * @param base original profile to extend without changing its authority identity
     * @param maxSessionUpdates Session update-command allowance used in the exact reserve formula
     * @return a validated profile with the Session-update capability and its reserves
     */
    public static EffectiveProfile withSessionUpdates(EffectiveProfile base, long maxSessionUpdates) {
        return EffectiveProfileContracts.withSessionUpdates(base, maxSessionUpdates);
    }

    /**
     * Adds lifetime pause causes and one reserved release command per cause, independently of Session updates.
     *
     * @param base original profile whose other capabilities remain independent
     * @param maxSessionPauseCauses lifetime pause-cause allowance for one Session
     * @return a validated profile with pause and release actions and their reserves
     */
    public static EffectiveProfile withTurnPauseControls(EffectiveProfile base, long maxSessionPauseCauses) {
        return EffectiveProfileContracts.withTurnPauseControls(base, maxSessionPauseCauses);
    }

    /**
     * Adds bounded Local child work independently of the parent Session's update and pause allowances.
     *
     * @param base original Local profile to extend
     * @param maxChildSessions child-Session link allowance
     * @param maxChildGoals child-goal allowance used for submission and settlement reserves
     * @return a validated Local profile declaring bounded child work
     */
    public static EffectiveProfile withChildSessions(EffectiveProfile base, long maxChildSessions, long maxChildGoals) {
        return EffectiveProfileContracts.withChildSessions(base, maxChildSessions, maxChildGoals);
    }

    /**
     * Adds bounded same-domain child work independently of parent publication, update and pause capabilities.
     * Every goal reserves submission and first-settlement commands.
     *
     * @param base original PostgreSQL profile to extend
     * @param maxChildSessions same-domain child-Session link allowance
     * @param maxChildGoals child-goal allowance used for submission and first-settlement reserves
     * @return a validated profile declaring child work without granting deployment qualification
     */
    public static EffectiveProfile withManagedChildSessions(EffectiveProfile base,
            long maxChildSessions, long maxChildGoals) {
        return EffectiveProfileContracts.withManagedChildSessions(base, maxChildSessions, maxChildGoals);
    }

    /**
     * Adds reviewed-Skill and same-source execution-revocation contracts to a PostgreSQL declaration.
     * The Host must still validate the exact Release, runtime, review and deployment topology.
     *
     * @param base original PostgreSQL profile whose authority and qualification references are retained
     * @return a validated declaration of reviewed-Skill support
     */
    public static EffectiveProfile withReviewedSkills(EffectiveProfile base) {
        return EffectiveProfileContracts.withReviewedSkills(base);
    }

    /**
     * Adds PostgreSQL publication independently of native settlement and optional Session controls.
     *
     * @param base original PostgreSQL profile to extend
     * @return a validated publication declaration; no Turn publication is performed
     */
    public static EffectiveProfile withTurnPublication(EffectiveProfile base) {
        return EffectiveProfileContracts.withTurnPublication(base);
    }

    /**
     * Adds explicit persisted Memory to a PostgreSQL declaration, preserving all original authority facts.
     *
     * @param base original PostgreSQL profile to extend
     * @return a validated profile with standard Memory bounds and declared Memory actions
     */
    public static EffectiveProfile withManagedMemory(EffectiveProfile base) {
        return EffectiveProfileContracts.withManagedMemory(base);
    }

    /**
     * Adds bounded Memory independently of other optional Local capabilities.
     *
     * @param base original Local profile to extend
     * @return a validated profile with standard Memory bounds, without admitting a Memory write
     */
    public static EffectiveProfile withMemory(EffectiveProfile base) {
        return EffectiveProfileContracts.withMemory(base);
    }

    /**
     * Adds bounded Local Context operations without enabling a runtime or authenticating sources.
     *
     * @param base original Local profile to extend
     * @param bounds non-null Context work and retained-candidate limits
     * @return a validated Context declaration retaining independent capabilities
     */
    public static EffectiveProfile withContextOperations(EffectiveProfile base, ContextLimits bounds) {
        return EffectiveProfileContracts.withContextOperations(base, bounds);
    }

    /**
     * Adds explicit Managed Retrieval policies to a PostgreSQL publication declaration.
     * Existing Context bounds must match exactly. Summary and model bounds do not enable SUMMARY.
     *
     * @param base original PostgreSQL publication profile to extend
     * @param bounds Context limits, which must equal any already declared Context limits
     * @param policyIds explicit opaque Retrieval policy identifiers to declare
     * @return a validated profile with the exact Retrieval policies and shared Context bounds
     */
    public static EffectiveProfile withManagedRetrieval(EffectiveProfile base, ContextLimits bounds,
            List<String> policyIds) {
        return EffectiveProfileContracts.withManagedRetrieval(base, bounds, policyIds);
    }

    /**
     * Adds explicit Summary policies using the original Managed Context bounds.
     *
     * @param base original PostgreSQL profile with an existing Context-bound component
     * @param policyIds explicit opaque Summary policy identifiers to declare
     * @return a validated profile preserving the original Context bounds
     */
    public static EffectiveProfile withManagedSummaries(EffectiveProfile base, List<String> policyIds) {
        return EffectiveProfileContracts.withManagedSummaries(base, policyIds);
    }

    /**
     * Adds bounded Managed Summary policies to a PostgreSQL publication declaration.
     * Existing Context bounds must match exactly. Retrieval and Session updates remain independent capabilities.
     *
     * @param base original PostgreSQL publication profile to extend
     * @param bounds Context limits, which must equal any already declared Context limits
     * @param policyIds explicit opaque Summary policy identifiers to declare
     * @return a validated profile with Summary policies and the exact shared Context bounds
     */
    public static EffectiveProfile withManagedSummaries(EffectiveProfile base, ContextLimits bounds,
            List<String> policyIds) {
        return EffectiveProfileContracts.withManagedSummaries(base, bounds, policyIds);
    }

    /**
     * Adds bounded history forks, preserving all independently declared capabilities and qualification references.
     *
     * @param base original profile to extend
     * @param limits non-null bounds for reconstructing original fork sources
     * @return a validated fork declaration; no source is read or authenticated
     */
    public static EffectiveProfile withSessionForks(EffectiveProfile base, ForkLimits limits) {
        return EffectiveProfileContracts.withSessionForks(base, limits);
    }

    /**
     * Adds exact prepared Workspace operations to a pg-session declaration, with one response reserve per interaction.
     * This grants no deployment qualification, filesystem access, target receipt or transactional target authorization.
     *
     * @param base original pg-session profile to extend
     * @param maxInteractionsPerTurn approval-response allowance from one through eight per Turn
     * @return a validated profile with Workspace-operation declarations and exact response reserves
     */
    public static EffectiveProfile withWorkspaceOperations(EffectiveProfile base, long maxInteractionsPerTurn) {
        return EffectiveProfileContracts.withWorkspaceOperations(base, maxInteractionsPerTurn);
    }

    /**
     * Declares exact approved business operations on pg-session, with bounded response reserves.
     * Registration, current permission and independent runtime qualification are still required.
     * @param base original pg-session profile
     * @param maxInteractionsPerTurn one through eight approval responses per Turn
     * @return the validated declaration, without qualifying any target or adapter
     */
    public static EffectiveProfile withBusinessOperations(EffectiveProfile base, long maxInteractionsPerTurn) {
        return EffectiveProfileContracts.withBusinessOperations(base, maxInteractionsPerTurn);
    }
}
