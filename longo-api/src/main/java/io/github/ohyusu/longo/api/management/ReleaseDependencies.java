package io.github.ohyusu.longo.api.management;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Read-only observations for one exact Release in one registered execution domain.
 *
 * <p>The source observation is one database statement snapshot. The local observation is
 * captured separately; the pair is not atomic. Counts describe their named sources and may
 * overlap. Zero counts do not establish global absence, recovery support or deletion permission.
 * Other workers, target facts and artifact pins are not observed by this contract.</p>
 *
 * @param domainRef registered execution domain being observed
 * @param releaseRef exact Release digest being observed
 * @param source counters from one source-database statement snapshot
 * @param local separately sampled local service facts
 * @param coverage declared observation boundary
 */
public record ReleaseDependencies(String domainRef, String releaseRef, Source source, Local local, Coverage coverage) {
    /**
     * Wire schema identifier for the declared Release dependency observation.
     */
    public static final String SCHEMA = "compileflow-agent.release-dependencies/v1";

    /**
     * Validates the exact domain, Release and both observation values.
     *
     * @param domainRef registered execution domain being observed
     * @param releaseRef exact Release digest being observed
     * @param source counters from one source-database statement snapshot
     * @param local separately sampled local service facts
     * @param coverage declared observation boundary
     */
    public ReleaseDependencies {
        ManagementValues.domain(domainRef);
        WireScalars.digest(releaseRef, "releaseRef");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(local, "local");
        Objects.requireNonNull(coverage, "coverage");
    }

    /**
     * Returns the wire schema for this dependency observation.
     *
     * @return Release dependency schema identifier
     */
    public String schema() {
        return SCHEMA;
    }

    /**
     * Boundary of the sources covered by this observation.
     */
    public enum Coverage {
        /**
         * Only the registered source database is covered; external targets and other workers are not.
         */
        SOURCE_DATABASE_ONLY
    }

    /**
     * How this local service selects execution requirements.
     */
    public enum RoutingMode {
        /**
         * Uses an immutable set of exact registered requirements.
         */
        REGISTERED,
        /**
         * Selects native work without an original execution requirement.
         */
        UNTAGGED
    }

    /**
     * Qualification knowledge supplied by this observation.
     */
    public enum Qualification {
        /**
         * No deployment qualification decision was evaluated.
         */
        NOT_EVALUATED
    }

    /**
     * Local service lifecycle state sampled for this observation.
     */
    public enum ServiceState {
        /**
         * Resources are assembled; service startup has not begun.
         */
        ASSEMBLED,
        /**
         * Service startup is in progress.
         */
        STARTING,
        /**
         * The local service is running.
         */
        RUNNING,
        /**
         * The local service is draining accepted work.
         */
        DRAINING,
        /**
         * The local service has completed draining.
         */
        DRAINED,
        /**
         * Local resource closure is in progress.
         */
        CLOSING,
        /**
         * The local service is closed.
         */
        CLOSED,
        /**
         * The local service entered a failed state.
         */
        FAILED
    }

    /**
     * Exact source counters, including work whose original native requirement is absent.
     * An absent policy means no online admission policy was observed; static CREATE policy is not inferred.
     *
     * @param observedAt source database observation time
     * @param policy online admission policy observed in this snapshot, if any
     * @param sessions Session state and receipt-coverage counters
     * @param turns queued, bound and terminal Turn counters
     * @param runs Run state and untagged routing counters
     * @param activeWaits number of active waits in the source observation
     * @param effects effect counters that may overlap
     * @param interactions Interaction state and knowledge counters
     * @param commands command application and claim counters
     * @param projection projection, admission and outbox counters
     * @param retention retained source material roots and distinct content objects
     */
    public record Source(Instant observedAt, Optional<Policy> policy, Sessions sessions, Turns turns, Runs runs,
            long activeWaits, Effects effects, Interactions interactions, Commands commands, Projection projection,
            Retention retention) {
        /**
         * Validates source observation time, nonnegative counts and required counter groups.
         *
         * @param observedAt source database observation time
         * @param policy online admission policy observed in this snapshot, if any
         * @param sessions Session state and receipt-coverage counters
         * @param turns queued, bound and terminal Turn counters
         * @param runs Run state and untagged routing counters
         * @param activeWaits number of active waits in the source observation
         * @param effects effect counters that may overlap
         * @param interactions Interaction state and knowledge counters
         * @param commands command application and claim counters
         * @param projection projection, admission and outbox counters
         * @param retention retained source material roots and distinct content objects
         */
        public Source {
            time(observedAt);
            policy = Objects.requireNonNull(policy, "policy");
            Objects.requireNonNull(sessions, "sessions");
            Objects.requireNonNull(turns, "turns");
            Objects.requireNonNull(runs, "runs");
            counts(activeWaits);
            Objects.requireNonNull(effects, "effects");
            Objects.requireNonNull(interactions, "interactions");
            Objects.requireNonNull(commands, "commands");
            Objects.requireNonNull(projection, "projection");
            Objects.requireNonNull(retention, "retention");
        }
    }

    /**
     * Online policy fact selected in the source snapshot; it is not execution permission.
     *
     * @param policyRef digest of the observed online policy
     * @param revision positive revision of that policy
     * @param admittedForNewSessions whether the policy admits this Release for new Sessions
     * @param defaultForNewSessions whether this Release is the policy default for new Sessions
     */
    public record Policy(String policyRef, long revision, boolean admittedForNewSessions, boolean defaultForNewSessions) {
        /**
         * Validates the observed policy identity and requires every default Release to be admitted.
         *
         * @param policyRef digest of the observed online policy
         * @param revision positive revision of that policy
         * @param admittedForNewSessions whether the policy admits this Release for new Sessions
         * @param defaultForNewSessions whether this Release is the policy default for new Sessions
         */
        public Policy {
            WireScalars.digest(policyRef, "policyRef");
            WireScalars.positiveCount(revision, "policy revision");
            if (defaultForNewSessions && !admittedForNewSessions) {
                throw new IllegalArgumentException("Default Release must be admitted by its observed policy");
            }
        }
    }

    /**
     * One local service observation. Registration counts are exact-R entries in its immutable routing set,
     * not proof of current qualification or support for every historical registration of that Release.
     *
     * @param observedAt local service observation time
     * @param serviceState sampled local service lifecycle state
     * @param routingMode registered or untagged routing mode
     * @param registeredRequirementCount number of exact requirements registered for this Release
     * @param qualification qualification result retained by this observation
     */
    public record Local(Instant observedAt, ServiceState serviceState, RoutingMode routingMode,
            long registeredRequirementCount, Qualification qualification) {
        /**
         * Validates the local observation and rejects registered requirements in untagged routing.
         *
         * @param observedAt local service observation time
         * @param serviceState sampled local service lifecycle state
         * @param routingMode registered or untagged routing mode
         * @param registeredRequirementCount number of exact requirements registered for this Release
         * @param qualification qualification result retained by this observation
         */
        public Local {
            time(observedAt);
            Objects.requireNonNull(serviceState, "serviceState");
            Objects.requireNonNull(routingMode, "routingMode");
            counts(registeredRequirementCount);
            Objects.requireNonNull(qualification, "qualification");
            if (routingMode == RoutingMode.UNTAGGED && registeredRequirementCount != 0) {
                throw new IllegalArgumentException("Untagged routing has no registered exact requirement set");
            }
        }
    }

    /**
     * Session counters for this Release in the source snapshot.
     *
     * @param total total number of observed Sessions
     * @param open Sessions open to new work
     * @param newWorkClosed Sessions with new work closed but commands not sealed
     * @param sealed Sessions with command admission sealed
     * @param receiptCoverageFull Sessions whose receipt coverage is full
     */
    public record Sessions(long total, long open, long newWorkClosed, long sealed, long receiptCoverageFull) {
        /**
         * Validates nonnegative Session counts and their lifecycle partition.
         *
         * @param total total number of observed Sessions
         * @param open Sessions open to new work
         * @param newWorkClosed Sessions with new work closed but commands not sealed
         * @param sealed Sessions with command admission sealed
         * @param receiptCoverageFull Sessions whose receipt coverage is full
         */
        public Sessions {
            counts(total, open, newWorkClosed, sealed, receiptCoverageFull);
            if (open > total || newWorkClosed > total - open || sealed != total - open - newWorkClosed
                    || receiptCoverageFull > total) {
                throw new IllegalArgumentException("Session counters contradict their source partition");
            }
        }
    }

    /**
     * Turn state counters in the source snapshot.
     *
     * @param queued Turns still queued
     * @param bound Turns bound to an execution
     * @param terminal Turns with a terminal source state
     */
    public record Turns(long queued, long bound, long terminal) {
        /**
         * Validates nonnegative Turn counts.
         *
         * @param queued Turns still queued
         * @param bound Turns bound to an execution
         * @param terminal Turns with a terminal source state
         */
        public Turns {
            counts(queued, bound, terminal);
        }
    }

    /**
     * Run state counters and the overlapping count of Runs without an execution requirement.
     *
     * @param nonTerminal Runs without a terminal source state
     * @param terminal Runs with a terminal source state
     * @param untagged Runs lacking an original registered native requirement
     */
    public record Runs(long nonTerminal, long terminal, long untagged) {
        /**
         * Validates nonnegative Run counts.
         *
         * @param nonTerminal Runs without a terminal source state
         * @param terminal Runs with a terminal source state
         * @param untagged Runs lacking an original registered native requirement
         */
        public Runs {
            counts(nonTerminal, terminal, untagged);
        }
    }

    /**
     * Counters may overlap; they are not a partition of effect lifecycle states.
     *
     * @param pending effects awaiting dispatch
     * @param running effects recorded as running
     * @param unknownOutcome effects whose outcome is unknown
     * @param reconciling effects undergoing reconciliation
     * @param reviewRequired effects requiring review
     */
    public record Effects(long pending, long running, long unknownOutcome, long reconciling, long reviewRequired) {
        /**
         * Validates nonnegative, potentially overlapping effect counts.
         *
         * @param pending effects awaiting dispatch
         * @param running effects recorded as running
         * @param unknownOutcome effects whose outcome is unknown
         * @param reconciling effects undergoing reconciliation
         * @param reviewRequired effects requiring review
         */
        public Effects {
            counts(pending, running, unknownOutcome, reconciling, reviewRequired);
        }
    }

    /**
     * Interaction lifecycle and unresolved knowledge counters.
     *
     * @param open Interactions still open
     * @param responding Interactions whose response is being processed
     * @param closedKnowledgeUnknown closed Interactions whose outcome knowledge remains unknown
     */
    public record Interactions(long open, long responding, long closedKnowledgeUnknown) {
        /**
         * Validates nonnegative Interaction counts.
         *
         * @param open Interactions still open
         * @param responding Interactions whose response is being processed
         * @param closedKnowledgeUnknown closed Interactions whose outcome knowledge remains unknown
         */
        public Interactions {
            counts(open, responding, closedKnowledgeUnknown);
        }
    }

    /**
     * Application knowledge and claim closure are independent observations.
     *
     * @param pending commands whose application remains pending
     * @param unknown commands whose application outcome is unknown
     * @param unclosedClaims command claims not yet closed
     */
    public record Commands(long pending, long unknown, long unclosedClaims) {
        /**
         * Validates nonnegative application and claim counts.
         *
         * @param pending commands whose application remains pending
         * @param unknown commands whose application outcome is unknown
         * @param unclosedClaims command claims not yet closed
         */
        public Commands {
            counts(pending, unknown, unclosedClaims);
        }
    }

    /**
     * Outstanding source projection and delivery work for this Release.
     *
     * @param laggingRuns Runs whose projection is behind the source
     * @param unsettledTerminalRuns terminal Runs whose settlement remains outstanding
     * @param unreleasedAdmissions admissions not yet released
     * @param pendingOutbox outbox entries awaiting delivery
     * @param deliveringOutbox outbox entries currently being delivered
     */
    public record Projection(long laggingRuns, long unsettledTerminalRuns, long unreleasedAdmissions, long pendingOutbox,
            long deliveringOutbox) {
        /**
         * Validates nonnegative projection, admission and outbox counts.
         *
         * @param laggingRuns Runs whose projection is behind the source
         * @param unsettledTerminalRuns terminal Runs whose settlement remains outstanding
         * @param unreleasedAdmissions admissions not yet released
         * @param pendingOutbox outbox entries awaiting delivery
         * @param deliveringOutbox outbox entries currently being delivered
         */
        public Projection {
            counts(laggingRuns, unsettledTerminalRuns, unreleasedAdmissions, pendingOutbox, deliveringOutbox);
        }
    }

    /**
     * Existing source material roots and distinct CAS objects, not a complete artifact-pin inventory.
     *
     * @param materialRoots retained source material roots
     * @param distinctContentObjects distinct content-addressed objects referenced by those roots
     */
    public record Retention(long materialRoots, long distinctContentObjects) {
        /**
         * Validates nonnegative retained-material counts.
         *
         * @param materialRoots retained source material roots
         * @param distinctContentObjects distinct content-addressed objects referenced by those roots
         */
        public Retention {
            counts(materialRoots, distinctContentObjects);
        }
    }

    private static void time(Instant value) {
        WireScalars.microInstant(Objects.requireNonNull(value, "observedAt"));
    }

    private static void counts(long... values) {
        for (long value : values) {
            if (value < 0) {
                throw new IllegalArgumentException("Dependency counters cannot be negative");
            }
        }
    }

    @Override
    public String toString() {
        return "ReleaseDependencies[redacted]";
    }
}
