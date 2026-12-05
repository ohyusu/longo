package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.time.Instant;
import java.util.*;

/**
 * Immutable Turn facts whose binding, progress, effects, verification and delivery
 * remain separate observation axes.
 *
 * <p>An original SUBMIT receipt establishes admission, not execution success.
 * Terminal progress does not prove verified output, delivery or known effect
 * outcomes. Factories validate structural consistency only; they do not observe,
 * authorize or execute the represented work.</p>
 */
public final class TurnView {
    private final TurnRef turnRef;
    private final CommandRef submitCommandRef;
    private final long revision;
    private final Instant acceptedAt;
    private final Binding binding;
    private final Progress progress;
    private final OutputCollection outputs;
    private final EffectCollection effects;
    private final Verification verification;
    private final Delivery delivery;
    private final Optional<Publication> publication;

    private TurnView(TurnRef turnRef, CommandRef submitCommandRef, long revision, Instant acceptedAt, Binding binding,
            Progress progress, OutputCollection outputs, EffectCollection effects, Verification verification,
            Delivery delivery, Optional<Publication> publication) {
        this.turnRef = Objects.requireNonNull(turnRef, "turnRef");
        this.submitCommandRef = Objects.requireNonNull(submitCommandRef, "submitCommandRef");
        this.revision = WireScalars.positiveCount(revision, "revision");
        this.acceptedAt = ObservationValues.instant(acceptedAt);
        this.binding = Objects.requireNonNull(binding, "binding");
        this.progress = Objects.requireNonNull(progress, "progress");
        this.outputs = Objects.requireNonNull(outputs, "outputs");
        this.effects = Objects.requireNonNull(effects, "effects");
        this.verification = Objects.requireNonNull(verification, "verification");
        this.delivery = Objects.requireNonNull(delivery, "delivery");
        this.publication = Objects.requireNonNull(publication, "publication");
        ObservationValues.require(turnRef.sessionRef().scope().equals(submitCommandRef.scope()));

        publication.ifPresent(value -> {
            if (value instanceof Publication.Sealed sealed) {
                ObservationValues.require(binding.kind() == Binding.Kind.BOUND);
                ObservationValues.require(sealed.historyHead() >= binding.historyHead().orElseThrow());
            }
        });

        progress
            .interactionRefs()
            .forEach(i -> ObservationValues.require(i.turnRef().equals(turnRef)));
        progress.termination().ifPresent(t -> {
            t
                .causalCommandRef()
                .ifPresent(c -> ObservationValues.require(c.scope().equals(turnRef.sessionRef().scope())));
        });
        if (progress.state() == Progress.State.TERMINAL
                && progress.termination().orElseThrow().reason() == Termination.Reason.COMPLETED) {
            ObservationValues.require(binding.kind() == Binding.Kind.BOUND);
        }
        if (progress.state() == Progress.State.QUEUED) {
            ObservationValues.require(binding.kind() == Binding.Kind.UNBOUND);
        }
        if (progress.state() == Progress.State.RUNNING || progress.state() == Progress.State.WAITING) {
            ObservationValues.require(binding.kind() == Binding.Kind.BOUND);
        }
    }

    /**
     * Creates a Turn observation and checks identity and state associations.
     *
     * @param turnRef complete Turn identity
     * @param submitCommandRef original SUBMIT command in the same authority scope
     * @param revision positive authority revision of this Turn observation
     * @param acceptedAt original admission timestamp
     * @param binding execution and committed-history binding declaration
     * @param progress execution-progress declaration
     * @param outputs fixed output-collection descriptor
     * @param effects effect-knowledge coverage and counts
     * @param verification independent verification declaration
     * @param delivery independent delivery declaration
     * @return validated immutable Turn view
     */
    public static TurnView of(TurnRef turnRef, CommandRef submitCommandRef, long revision, Instant acceptedAt,
            Binding binding, Progress progress, OutputCollection outputs, EffectCollection effects,
            Verification verification, Delivery delivery) {
        return new TurnView(turnRef, submitCommandRef, revision, acceptedAt, binding, progress, outputs, effects,
                verification, delivery, Optional.empty());
    }

    /**
     * Creates a Turn with an explicitly reported publication axis. Absence means unreported;
     * terminal execution alone does not invent a publication boundary.
     *
     * @param turnRef exact Turn identity
     * @param submitCommandRef original admission command
     * @param revision authority revision
     * @param acceptedAt original admission timestamp
     * @param binding original execution and history binding
     * @param progress native execution progress, independent of publication
     * @param outputs immutable output collection at this cut
     * @param effects effect knowledge at this cut
     * @param verification independent verification declaration
     * @param delivery independent delivery declaration
     * @param publication explicit publication observation, when supported and reported
     * @return immutable validated Turn observation
     */
    public static TurnView of(TurnRef turnRef, CommandRef submitCommandRef, long revision, Instant acceptedAt,
            Binding binding, Progress progress, OutputCollection outputs, EffectCollection effects,
            Verification verification, Delivery delivery, Optional<Publication> publication) {
        return new TurnView(turnRef, submitCommandRef, revision, acceptedAt, binding, progress, outputs, effects,
                verification, delivery, publication);
    }

    /**
     * Returns the reported publication axis without inferring it from execution progress.
     *
     * @return empty when this observation does not report publication
     */
    public Optional<Publication> publication() {
        return publication;
    }

    /**
     * Returns the complete identity of the observed Turn.
     *
     * @return Turn reference
     */
    public TurnRef turnRef() {
        return turnRef;
    }

    /**
     * Returns the original command that admitted this Turn.
     *
     * @return SUBMIT command identity
     */
    public CommandRef submitCommandRef() {
        return submitCommandRef;
    }

    /**
     * Returns the authority revision of this Turn observation.
     *
     * @return positive observation revision
     */
    public long revision() {
        return revision;
    }

    /**
     * Returns the recorded time of the Turn's original admission.
     *
     * @return admission timestamp
     */
    public Instant acceptedAt() {
        return acceptedAt;
    }

    /**
     * Returns the observed execution and committed-history binding.
     *
     * @return binding declaration
     */
    public Binding binding() {
        return binding;
    }

    /**
     * Returns execution progress without combining it with effects or verification.
     *
     * @return progress declaration
     */
    public Progress progress() {
        return progress;
    }

    /**
     * Returns the output collection captured by this observation.
     *
     * @return fixed output-collection descriptor
     */
    public OutputCollection outputs() {
        return outputs;
    }

    /**
     * Returns effect coverage and knowledge counts at this observation.
     *
     * @return effect-collection descriptor
     */
    public EffectCollection effects() {
        return effects;
    }

    /**
     * Returns the independent verification state and its declared evidence.
     *
     * @return verification declaration
     */
    public Verification verification() {
        return verification;
    }

    /**
     * Returns the independent delivery state and its declared evidence.
     *
     * @return delivery declaration
     */
    public Delivery delivery() {
        return delivery;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof TurnView that && turnRef.equals(that.turnRef)
                && submitCommandRef.equals(that.submitCommandRef) && revision == that.revision
                && acceptedAt.equals(that.acceptedAt) && binding.equals(that.binding) && progress.equals(that.progress)
                && outputs.equals(that.outputs) && effects.equals(that.effects)
                && verification.equals(that.verification) && delivery.equals(that.delivery)
                && publication.equals(that.publication);
    }

    @Override
    public int hashCode() {
        return Objects.hash(turnRef, submitCommandRef, revision, acceptedAt, binding, progress, outputs, effects,
                verification, delivery, publication);
    }

    @Override
    public String toString() {
        return "TurnView[redacted]";
    }

    /**
     * An explicit publication observation, independently versioned as cfa.turn-publication-view/1.
     * A sealed prefix permits the authority to hand off the Session writer while native work can
     * remain active. This value neither settles that work nor grants authority to act on the view.
     */
    public sealed interface Publication permits Publication.Open, Publication.Sealed {
        /** @return whether a publication boundary has been recorded */
        State state();

        /** @return a reported observation with no recorded seal */
        static Publication open() {
            return new Open();
        }

        /**
         * Creates the recorded boundary and foreground outcome, bound by the containing Turn.
         *
         * @param sealedSequence final causal emission sequence, including zero for an empty prefix
         * @param historyHead exact Session history head frozen at publication adoption
         * @param publishedAt authority publication timestamp at microsecond precision
         * @param evidenceRef digest of the retained cfa.turn-publication/1 proof
         * @param foregroundResult foreground outcome, independent of native settlement
         * @return an immutable sealed publication declaration
         */
        static Publication sealed(long sealedSequence, long historyHead, Instant publishedAt, String evidenceRef,
                ForegroundResult foregroundResult) {
            return new Sealed(sealedSequence, historyHead, publishedAt, evidenceRef, foregroundResult);
        }

        /** Publication state; OPEN does not promise that additional work will be admitted. */
        enum State {
            /** No immutable publication boundary is reported at this cut. */
            OPEN,
            /** An immutable publication prefix and foreground outcome have been recorded. */
            SEALED
        }

        /** No publication boundary is reported at this cut. */
        record Open() implements Publication {
            @Override public State state() { return State.OPEN; }
            @Override public String toString() { return "Publication.Open[redacted]"; }
        }

        /**
         * The immutable published prefix and outcome. The enclosing Turn supplies its original
         * Turn/Run identity and output collection; no internal SQL identity or frame is exposed.
         */
        record Sealed(long sealedSequence, long historyHead, Instant publishedAt, String evidenceRef,
                ForegroundResult foregroundResult) implements Publication {
            /**
             * Declares the immutable published prefix for the enclosing original Turn.
             * The foreground result does not settle outstanding native work or effects.
             *
             * @param sealedSequence unsigned sequence at the publication boundary
             * @param historyHead unsigned history head associated with that boundary
             * @param publishedAt microsecond-aligned publication time
             * @param evidenceRef digest of the original publication evidence
             * @param foregroundResult foreground outcome recorded at publication
             * @throws IllegalArgumentException if a coordinate, timestamp, or evidence digest is invalid
             */
            public Sealed {
                WireScalars.wideUInt(sealedSequence, "sealedSequence");
                WireScalars.wideUInt(historyHead, "historyHead");
                publishedAt = ObservationValues.instant(publishedAt);
                evidenceRef = WireScalars.digest(evidenceRef, "evidenceRef");
                foregroundResult = Objects.requireNonNull(foregroundResult, "foregroundResult");
            }
            @Override public State state() { return State.SEALED; }
            @Override public String toString() { return "Publication.Sealed[redacted]"; }
        }

        /** A foreground outcome; it is never a declaration that native execution is terminal. */
        record ForegroundResult(Reason reason, Optional<String> code) {
            /**
             * Records the foreground outcome independently of native settlement.
             *
             * @param reason foreground result classification
             * @param code optional opaque detail code
             * @throws IllegalArgumentException if the detail code is invalid
             */
            public ForegroundResult {
                reason = Objects.requireNonNull(reason, "reason");
                code = ObservationValues.ref(code);
            }
            @Override public String toString() { return "Publication.ForegroundResult[redacted]"; }
        }

        /** Foreground result classification, independent of remaining native work and effect knowledge. */
        enum Reason {
            /** The foreground execution completed. */
            COMPLETED,
            /** The foreground execution was cancelled; external effects may remain unsettled. */
            CANCELLED,
            /** The foreground execution failed. */
            FAILED,
            /** The foreground execution reached its deadline. */
            DEADLINE_EXCEEDED
        }
    }

    /**
     * An opaque local or Compileflow durable execution identity.
     *
     * <p>It associates a Turn with execution; constructing it grants no control or
     * observation authority and proves neither existence nor completion.</p>
     */
    public static final class ExecutionRef {
        private final Kind kind;
        private final String id;

        private ExecutionRef(Kind kind, String id) {
            this.kind = Objects.requireNonNull(kind, "kind");
            this.id = WireScalars.opaqueRef(id, "id");
        }

        /**
         * Creates an execution identity using the exact kind and opaque identifier.
         *
         * @param kind local or Compileflow durable execution domain
         * @param id opaque identifier within the selected domain
         * @return immutable execution reference
         */
        public static ExecutionRef of(Kind kind, String id) {
            return new ExecutionRef(kind, id);
        }

        /**
         * Returns the execution domain in which the identifier is meaningful.
         *
         * @return execution kind
         */
        public Kind kind() {
            return kind;
        }

        /**
         * Returns the opaque execution identifier without interpreting its contents.
         *
         * @return exact execution identifier
         */
        public String id() {
            return id;
        }

        @Override
        public boolean equals(Object other) {
            return this == other || other instanceof ExecutionRef that && kind.equals(that.kind) && id.equals(that.id);
        }

        @Override
        public int hashCode() {
            return Objects.hash(kind, id);
        }

        @Override
        public String toString() {
            return "ExecutionRef[redacted]";
        }

        /**
         * Creates a reference to a local execution.
         *
         * @param executionId exact opaque local execution identifier
         * @return local execution reference
         */
        public static ExecutionRef local(String executionId) {
            return of(Kind.LOCAL, executionId);
        }

        /**
         * Creates a reference to a Compileflow durable run.
         *
         * @param runId exact opaque durable run identifier
         * @return durable execution reference
         */
        public static ExecutionRef durable(String runId) {
            return of(Kind.CF_DURABLE, runId);
        }

        /**
         * Execution domains supported by the public Turn binding.
         */
        public enum Kind {
            /** A local execution owned by the configured runtime. */ LOCAL,
            /** A Compileflow durable execution identified by its run. */ CF_DURABLE
        }
    }

    /**
     * The observed association between a Turn, execution and selected committed history.
     *
     * <p>Unbound declarations contain no binding facts. Bound declarations contain all
     * three facts together; binding is separate from progress and effect outcomes.</p>
     */
    public static final class Binding {
        private final Kind kind;
        private final Optional<Instant> boundAt;
        private final Optional<Long> historyHead;
        private final Optional<ExecutionRef> executionRef;

        private Binding(Kind kind, Optional<Instant> boundAt, Optional<Long> historyHead,
                Optional<ExecutionRef> executionRef) {
            this.kind = Objects.requireNonNull(kind, "kind");
            this.boundAt = ObservationValues.time(boundAt);
            this.historyHead = ObservationValues.count(historyHead);
            this.executionRef = Objects.requireNonNull(executionRef, "executionRef");
            boolean bound = kind == Kind.BOUND;
            ObservationValues.require(
                    boundAt.isPresent() == bound && historyHead.isPresent() == bound && executionRef.isPresent() == bound);
        }

        /**
         * Creates a binding declaration with all-or-none execution facts.
         *
         * @param kind bound or unbound discriminator
         * @param boundAt binding time, present exactly when bound
         * @param historyHead nonnegative committed-history head, present exactly when bound
         * @param executionRef execution identity, present exactly when bound
         * @return immutable binding declaration
         */
        public static Binding of(Kind kind, Optional<Instant> boundAt, Optional<Long> historyHead,
                Optional<ExecutionRef> executionRef) {
            return new Binding(kind, boundAt, historyHead, executionRef);
        }

        /**
         * Returns whether an execution binding has been declared.
         *
         * @return binding discriminator
         */
        public Kind kind() {
            return kind;
        }

        /**
         * Returns the recorded binding time when an execution was selected.
         *
         * @return binding timestamp, or empty while unbound
         */
        public Optional<Instant> boundAt() {
            return boundAt;
        }

        /**
         * Returns the committed-history head fixed by the binding.
         *
         * @return history head, or empty while unbound
         */
        public Optional<Long> historyHead() {
            return historyHead;
        }

        /**
         * Returns the execution selected by the binding.
         *
         * @return execution identity, or empty while unbound
         */
        public Optional<ExecutionRef> executionRef() {
            return executionRef;
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof Binding that && kind.equals(that.kind) && boundAt.equals(that.boundAt)
                    && historyHead.equals(that.historyHead) && executionRef.equals(that.executionRef);
        }

        @Override
        public int hashCode() {
            return Objects.hash(kind, boundAt, historyHead, executionRef);
        }

        @Override
        public String toString() {
            return "Binding[redacted]";
        }

        /**
         * Creates an unbound declaration with no execution, time or history head.
         *
         * @return unbound Turn binding
         */
        public static Binding unbound() {
            return of(Kind.UNBOUND, Optional.empty(), Optional.empty(), Optional.empty());
        }

        /**
         * Creates a bound declaration retaining the selected execution and history.
         *
         * @param at binding timestamp
         * @param historyHead nonnegative committed-history head selected at binding
         * @param execution exact bound execution identity
         * @return complete bound declaration
         */
        public static Binding bound(Instant at, long historyHead, ExecutionRef execution) {
            return of(Kind.BOUND, Optional.of(at), Optional.of(historyHead), Optional.of(execution));
        }

        /**
         * Whether a Turn has an observed execution binding.
         */
        public enum Kind {
            /** No execution, binding time or committed-history head is declared. */ UNBOUND,
            /** Execution, binding time and committed-history head are all declared. */ BOUND
        }
    }

    /**
     * A declared terminal reason and its supporting time and optional cause.
     *
     * <p>Termination does not reverse prior effects or imply output verification or
     * delivery. The original causal command, when known, is retained separately.</p>
     */
    public static final class Termination {
        private final Reason reason;
        private final Instant at;
        private final Optional<String> code;
        private final Optional<CommandRef> causalCommandRef;

        private Termination(Reason reason, Instant at, Optional<String> code, Optional<CommandRef> causalCommandRef) {
            this.reason = Objects.requireNonNull(reason, "reason");
            this.at = ObservationValues.instant(at);
            this.code = ObservationValues.ref(code);
            this.causalCommandRef = Objects.requireNonNull(causalCommandRef, "causalCommandRef");
        }

        /**
         * Creates terminal-reason metadata without changing the Turn or its effects.
         *
         * @param reason declared terminal reason
         * @param at termination timestamp
         * @param code optional opaque diagnostic code
         * @param causalCommandRef optional original command responsible for termination
         * @return immutable termination declaration
         */
        public static Termination of(Reason reason, Instant at, Optional<String> code,
                Optional<CommandRef> causalCommandRef) {
            return new Termination(reason, at, code, causalCommandRef);
        }

        /**
         * Returns why the Turn was declared terminal.
         *
         * @return termination reason
         */
        public Reason reason() {
            return reason;
        }

        /**
         * Returns the recorded termination time.
         *
         * @return termination timestamp
         */
        public Instant at() {
            return at;
        }

        /**
         * Returns the diagnostic code attached to termination when available.
         *
         * @return optional opaque code
         */
        public Optional<String> code() {
            return code;
        }

        /**
         * Returns the original command identified as the cause when available.
         *
         * @return optional causal command identity
         */
        public Optional<CommandRef> causalCommandRef() {
            return causalCommandRef;
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof Termination that && reason.equals(that.reason) && at.equals(that.at)
                    && code.equals(that.code) && causalCommandRef.equals(that.causalCommandRef);
        }

        @Override
        public int hashCode() {
            return Objects.hash(reason, at, code, causalCommandRef);
        }

        @Override
        public String toString() {
            return "Termination[redacted]";
        }

        /**
         * Declared terminal reasons, independent of effect and delivery knowledge.
         */
        public enum Reason {
            /** Execution completed; verification, delivery and effects must still be read separately. */ COMPLETED,
            /** Cancellation ended execution without implying rollback of earlier effects. */ CANCELLED,
            /** Execution ended in failure, which alone does not prove that no effect occurred. */ FAILED,
            /** The deadline ended execution without reversing already applied effects. */ DEADLINE_EXCEEDED
        }
    }

    /**
     * Execution progress with state-specific interaction, block or termination facts.
     *
     * <p>WAITING carries open interaction references, BLOCKED carries a reason, and
     * TERMINAL carries termination metadata. This axis does not collapse verification,
     * delivery or effect knowledge into a single success flag.</p>
     */
    public static final class Progress {
        private final State state;
        private final List<InteractionRef> interactionRefs;
        private final Optional<String> reasonCode;
        private final Optional<Termination> termination;

        private Progress(State state, List<InteractionRef> interactionRefs, Optional<String> reasonCode,
                Optional<Termination> termination) {
            this.state = Objects.requireNonNull(state, "state");
            this.interactionRefs = ObservationValues.list(interactionRefs, 0, 256);
            this.reasonCode = ObservationValues.ref(reasonCode);
            this.termination = Objects.requireNonNull(termination, "termination");
            ObservationValues.require(!this.interactionRefs.isEmpty() == (state == State.WAITING));
            ObservationValues.unique(this.interactionRefs);
            ObservationValues.require(reasonCode.isPresent() == (state == State.BLOCKED));
            ObservationValues.require(termination.isPresent() == (state == State.TERMINAL));
        }

        /**
         * Creates a progress declaration and enforces its state-specific fields.
         *
         * @param state observed progress state
         * @param interactionRefs up to 256 unique references, nonempty exactly for WAITING
         * @param reasonCode opaque block reason, present exactly for BLOCKED
         * @param termination terminal metadata, present exactly for TERMINAL
         * @return immutable progress declaration
         */
        public static Progress of(State state, List<InteractionRef> interactionRefs, Optional<String> reasonCode,
                Optional<Termination> termination) {
            return new Progress(state, interactionRefs, reasonCode, termination);
        }

        /**
         * Returns the execution-progress state independently of other outcome axes.
         *
         * @return progress state
         */
        public State state() {
            return state;
        }

        /**
         * Returns the immutable interaction list in the supplied order.
         *
         * @return WAITING interactions, otherwise an empty list
         */
        public List<InteractionRef> interactionRefs() {
            return interactionRefs;
        }

        /**
         * Returns the reason attached to a blocked observation.
         *
         * @return block reason, otherwise empty
         */
        public Optional<String> reasonCode() {
            return reasonCode;
        }

        /**
         * Returns terminal metadata only when progress is terminal.
         *
         * @return termination facts, otherwise empty
         */
        public Optional<Termination> termination() {
            return termination;
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof Progress that && state.equals(that.state)
                    && interactionRefs.equals(that.interactionRefs) && reasonCode.equals(that.reasonCode)
                    && termination.equals(that.termination);
        }

        @Override
        public int hashCode() {
            return Objects.hash(state, interactionRefs, reasonCode, termination);
        }

        @Override
        public String toString() {
            return "Progress[redacted]";
        }

        /**
         * Creates queued progress without interactions, block reason or termination.
         *
         * @return queued progress declaration
         */
        public static Progress queued() {
            return of(State.QUEUED, List.of(), Optional.empty(), Optional.empty());
        }

        /**
         * Creates running progress without interactions, block reason or termination.
         *
         * @return running progress declaration
         */
        public static Progress running() {
            return of(State.RUNNING, List.of(), Optional.empty(), Optional.empty());
        }

        /**
         * Creates waiting progress with a copied nonempty list of unique interactions.
         *
         * @param refs one to 256 interaction references in their observed order
         * @return waiting progress declaration
         */
        public static Progress waiting(List<InteractionRef> refs) {
            return of(State.WAITING, refs, Optional.empty(), Optional.empty());
        }

        /**
         * Creates blocked progress with an explicit opaque reason.
         *
         * @param reason code explaining the block
         * @return blocked progress declaration
         */
        public static Progress blocked(String reason) {
            return of(State.BLOCKED, List.of(), Optional.of(reason), Optional.empty());
        }

        /**
         * Creates terminal progress retaining its reason and causal metadata.
         *
         * @param termination complete termination declaration
         * @return terminal progress without inferring verification or effects
         */
        public static Progress terminal(Termination termination) {
            return of(State.TERMINAL, List.of(), Optional.empty(), Optional.of(termination));
        }

        /**
         * Execution-progress states, separate from pause gates and effect knowledge.
         */
        public enum State {
            /** Admitted work awaits an execution binding. */ QUEUED,
            /** A bound execution is running without a declared interaction wait. */ RUNNING,
            /** A bound execution awaits the listed interactions. */ WAITING,
            /** Progress is blocked for the declared reason. */ BLOCKED,
            /** Execution has ended with explicit termination metadata. */ TERMINAL
        }
    }

    /**
     * A count and opaque reference for the fixed output collection of a Turn observation.
     */
    public static final class OutputCollection {
        private final long count;
        private final String collectionRef;

        private OutputCollection(long count, String collectionRef) {
            this.count = WireScalars.wideUInt(count, "count");
            this.collectionRef = WireScalars.opaqueRef(collectionRef, "collectionRef");
        }

        /**
         * Creates an output descriptor without fetching content or asserting its verification.
         *
         * @param count nonnegative number of outputs in the declared collection
         * @param collectionRef opaque identity of that fixed output collection
         * @return immutable output descriptor
         */
        public static OutputCollection of(long count, String collectionRef) {
            return new OutputCollection(count, collectionRef);
        }

        /**
         * Returns the count declared for this output collection.
         *
         * @return nonnegative output count
         */
        public long count() {
            return count;
        }

        /**
         * Returns the opaque identity used to read the fixed output collection.
         *
         * @return output collection reference
         */
        public String collectionRef() {
            return collectionRef;
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof OutputCollection that && count == that.count
                    && collectionRef.equals(that.collectionRef);
        }

        @Override
        public int hashCode() {
            return Objects.hash(count, collectionRef);
        }

        @Override
        public String toString() {
            return "OutputCollection[redacted]";
        }
    }

    /**
     * Effect-observation coverage and separate knowledge counts at one Turn observation.
     *
     * <p>UNKNOWN does not mean not applied, and PENDING does not mean applied. Complete
     * coverage may still include both categories. Later reconciliation creates new
     * observations rather than rewriting the original collection.</p>
     */
    public static final class EffectCollection {
        private final Coverage coverage;
        private final long knownApplied;
        private final long knownNotApplied;
        private final long unknown;
        private final long pending;
        private final String collectionRef;

        private EffectCollection(Coverage coverage, long knownApplied, long knownNotApplied, long unknown, long pending,
                String collectionRef) {
            this.coverage = Objects.requireNonNull(coverage, "coverage");
            this.knownApplied = WireScalars.wideUInt(knownApplied, "knownApplied");
            this.knownNotApplied = WireScalars.wideUInt(knownNotApplied, "knownNotApplied");
            this.unknown = WireScalars.wideUInt(unknown, "unknown");
            this.pending = WireScalars.wideUInt(pending, "pending");
            this.collectionRef = WireScalars.opaqueRef(collectionRef, "collectionRef");
        }

        /**
         * Creates an effect summary without inferring one knowledge category from another.
         *
         * @param coverage declared completeness of the observed effect collection
         * @param knownApplied nonnegative count explicitly observed as applied
         * @param knownNotApplied nonnegative count explicitly observed as not applied
         * @param unknown nonnegative count whose application outcome is unknown
         * @param pending nonnegative count still declared pending
         * @param collectionRef opaque identity of the fixed effect collection
         * @return immutable effect-knowledge summary
         */
        public static EffectCollection of(Coverage coverage, long knownApplied, long knownNotApplied, long unknown,
                long pending, String collectionRef) {
            return new EffectCollection(coverage, knownApplied, knownNotApplied, unknown, pending, collectionRef);
        }

        /**
         * Returns the declared completeness of this effect collection.
         *
         * @return coverage classification
         */
        public Coverage coverage() {
            return coverage;
        }

        /**
         * Returns the number of effects explicitly known to be applied.
         *
         * @return nonnegative known-applied count
         */
        public long knownApplied() {
            return knownApplied;
        }

        /**
         * Returns the number of effects explicitly known not to be applied.
         *
         * @return nonnegative known-not-applied count
         */
        public long knownNotApplied() {
            return knownNotApplied;
        }

        /**
         * Returns the number of effects whose application outcome is unknown.
         *
         * @return nonnegative unknown count
         */
        public long unknown() {
            return unknown;
        }

        /**
         * Returns the number of effects still declared pending.
         *
         * @return nonnegative pending count
         */
        public long pending() {
            return pending;
        }

        /**
         * Returns the opaque identity of this fixed effect observation collection.
         *
         * @return effect collection reference
         */
        public String collectionRef() {
            return collectionRef;
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof EffectCollection that && coverage.equals(that.coverage)
                    && knownApplied == that.knownApplied && knownNotApplied == that.knownNotApplied
                    && unknown == that.unknown && pending == that.pending && collectionRef.equals(that.collectionRef);
        }

        @Override
        public int hashCode() {
            return Objects.hash(coverage, knownApplied, knownNotApplied, unknown, pending, collectionRef);
        }

        @Override
        public String toString() {
            return "EffectCollection[redacted]";
        }

        /**
         * Completeness of the declared effect observations, not proof of business success.
         */
        public enum Coverage {
            /** The declared collection has complete coverage, even if some outcomes remain unknown or pending. */ COMPLETE,
            /** The declared collection does not claim complete effect coverage. */ PARTIAL
        }
    }

    /**
     * A verification declaration independent of execution, effect and delivery state.
     *
     * <p>VERIFIED and FAILED retain an evidence digest and timestamp; INCONCLUSIVE
     * retains a reason. Value construction does not fetch or verify the evidence and
     * cannot turn missing knowledge into a successful outcome.</p>
     */
    public static final class Verification {
        private final State state;
        private final Optional<String> evidenceRef;
        private final Optional<Instant> at;
        private final Optional<String> reasonCode;

        private Verification(State state, Optional<String> evidenceRef, Optional<Instant> at,
                Optional<String> reasonCode) {
            this.state = Objects.requireNonNull(state, "state");
            this.evidenceRef = ObservationValues.digest(evidenceRef);
            this.at = ObservationValues.time(at);
            this.reasonCode = ObservationValues.ref(reasonCode);
            boolean evidence = state == State.VERIFIED || state == State.FAILED;
            ObservationValues.require(evidenceRef.isPresent() == evidence && at.isPresent() == evidence);
            ObservationValues.require(reasonCode.isPresent() == (state == State.INCONCLUSIVE));
        }

        /**
         * Creates a verification declaration with state-specific evidence and reason fields.
         *
         * @param state verification knowledge state
         * @param evidenceRef evidence digest, present exactly for VERIFIED or FAILED
         * @param at evidence timestamp, present exactly for VERIFIED or FAILED
         * @param reasonCode opaque explanation, present exactly for INCONCLUSIVE
         * @return immutable verification declaration
         */
        public static Verification of(State state, Optional<String> evidenceRef, Optional<Instant> at,
                Optional<String> reasonCode) {
            return new Verification(state, evidenceRef, at, reasonCode);
        }

        /**
         * Returns the independent verification knowledge state.
         *
         * @return verification state
         */
        public State state() {
            return state;
        }

        /**
         * Returns the declared evidence identity for a conclusive verification outcome.
         *
         * @return evidence digest for VERIFIED or FAILED, otherwise empty
         */
        public Optional<String> evidenceRef() {
            return evidenceRef;
        }

        /**
         * Returns the recorded time of a conclusive verification outcome.
         *
         * @return timestamp for VERIFIED or FAILED, otherwise empty
         */
        public Optional<Instant> at() {
            return at;
        }

        /**
         * Returns the explanation for an inconclusive verification outcome.
         *
         * @return reason for INCONCLUSIVE, otherwise empty
         */
        public Optional<String> reasonCode() {
            return reasonCode;
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof Verification that && state.equals(that.state)
                    && evidenceRef.equals(that.evidenceRef) && at.equals(that.at) && reasonCode.equals(that.reasonCode);
        }

        @Override
        public int hashCode() {
            return Objects.hash(state, evidenceRef, at, reasonCode);
        }

        @Override
        public String toString() {
            return "Verification[redacted]";
        }

        /**
         * Declares that verification was not requested.
         *
         * @return NOT_REQUESTED verification without evidence
         */
        public static Verification notRequested() {
            return of(State.NOT_REQUESTED, Optional.empty(), Optional.empty(), Optional.empty());
        }

        /**
         * Declares that verification is pending without inferring an outcome.
         *
         * @return PENDING verification without evidence
         */
        public static Verification pending() {
            return of(State.PENDING, Optional.empty(), Optional.empty(), Optional.empty());
        }

        /**
         * Declares successful verification with the supplied evidence identity and time.
         *
         * @param evidence digest of the verification evidence
         * @param at recorded verification timestamp
         * @return VERIFIED declaration; the factory does not authenticate its evidence
         */
        public static Verification verified(String evidence, Instant at) {
            return of(State.VERIFIED, Optional.of(evidence), Optional.of(at), Optional.empty());
        }

        /**
         * Declares failed verification with the supplied evidence identity and time.
         *
         * @param evidence digest of the verification evidence
         * @param at recorded verification timestamp
         * @return FAILED declaration independent of execution and effect outcomes
         */
        public static Verification failed(String evidence, Instant at) {
            return of(State.FAILED, Optional.of(evidence), Optional.of(at), Optional.empty());
        }

        /**
         * Declares that verification could not reach a conclusive outcome.
         *
         * @param reason opaque explanation for the inconclusive result
         * @return INCONCLUSIVE declaration without conclusive evidence
         */
        public static Verification inconclusive(String reason) {
            return of(State.INCONCLUSIVE, Optional.empty(), Optional.empty(), Optional.of(reason));
        }

        /**
         * Verification knowledge states independent of Turn progress and delivery.
         */
        public enum State {
            /** No verification was requested. */ NOT_REQUESTED,
            /** Verification has not yet produced a conclusive observation. */ PENDING,
            /** Verification is declared successful with evidence and a timestamp. */ VERIFIED,
            /** Verification is declared failed with evidence and a timestamp. */ FAILED,
            /** Available verification knowledge is inconclusive for the declared reason. */ INCONCLUSIVE
        }
    }

    /**
     * A delivery declaration independent of execution, verification and effects.
     *
     * <p>Only DELIVERED carries a delivery-evidence digest and timestamp. FAILED and
     * UNKNOWN carry reasons; neither construction nor an UNKNOWN observation proves
     * that delivery did not occur.</p>
     */
    public static final class Delivery {
        private final State state;
        private final Optional<String> evidenceRef;
        private final Optional<Instant> at;
        private final Optional<String> reasonCode;

        private Delivery(State state, Optional<String> evidenceRef, Optional<Instant> at, Optional<String> reasonCode) {
            this.state = Objects.requireNonNull(state, "state");
            this.evidenceRef = ObservationValues.digest(evidenceRef);
            this.at = ObservationValues.time(at);
            this.reasonCode = ObservationValues.ref(reasonCode);
            ObservationValues.require(
                    evidenceRef.isPresent() == (state == State.DELIVERED) && at.isPresent() == (state == State.DELIVERED));
            ObservationValues.require(reasonCode.isPresent() == (state == State.FAILED || state == State.UNKNOWN));
        }

        /**
         * Creates a delivery declaration with the fields required by its knowledge state.
         *
         * @param state delivery knowledge state
         * @param evidenceRef delivery-evidence digest, present exactly for DELIVERED
         * @param at delivery timestamp, present exactly for DELIVERED
         * @param reasonCode opaque explanation, present exactly for FAILED or UNKNOWN
         * @return immutable delivery declaration
         */
        public static Delivery of(State state, Optional<String> evidenceRef, Optional<Instant> at,
                Optional<String> reasonCode) {
            return new Delivery(state, evidenceRef, at, reasonCode);
        }

        /**
         * Returns the independent delivery knowledge state.
         *
         * @return delivery state
         */
        public State state() {
            return state;
        }

        /**
         * Returns the evidence identity declared for confirmed delivery.
         *
         * @return digest for DELIVERED, otherwise empty
         */
        public Optional<String> evidenceRef() {
            return evidenceRef;
        }

        /**
         * Returns the recorded time declared for confirmed delivery.
         *
         * @return timestamp for DELIVERED, otherwise empty
         */
        public Optional<Instant> at() {
            return at;
        }

        /**
         * Returns the explanation for failed or unknown delivery knowledge.
         *
         * @return reason for FAILED or UNKNOWN, otherwise empty
         */
        public Optional<String> reasonCode() {
            return reasonCode;
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof Delivery that && state.equals(that.state)
                    && evidenceRef.equals(that.evidenceRef) && at.equals(that.at) && reasonCode.equals(that.reasonCode);
        }

        @Override
        public int hashCode() {
            return Objects.hash(state, evidenceRef, at, reasonCode);
        }

        @Override
        public String toString() {
            return "Delivery[redacted]";
        }

        /**
         * Declares that delivery was not requested.
         *
         * @return NOT_REQUESTED delivery without evidence
         */
        public static Delivery notRequested() {
            return of(State.NOT_REQUESTED, Optional.empty(), Optional.empty(), Optional.empty());
        }

        /**
         * Declares that delivery is pending without inferring its outcome.
         *
         * @return PENDING delivery without evidence
         */
        public static Delivery pending() {
            return of(State.PENDING, Optional.empty(), Optional.empty(), Optional.empty());
        }

        /**
         * Declares delivery with the supplied evidence identity and timestamp.
         *
         * @param evidence digest of delivery evidence
         * @param at recorded delivery timestamp
         * @return DELIVERED declaration; the factory does not authenticate its evidence
         */
        public static Delivery delivered(String evidence, Instant at) {
            return of(State.DELIVERED, Optional.of(evidence), Optional.of(at), Optional.empty());
        }

        /**
         * Declares failed delivery with an explicit explanation.
         *
         * @param reason opaque failure explanation
         * @return FAILED delivery declaration
         */
        public static Delivery failed(String reason) {
            return of(State.FAILED, Optional.empty(), Optional.empty(), Optional.of(reason));
        }

        /**
         * Preserves unknown delivery knowledge without inferring non-delivery.
         *
         * @param reason opaque explanation for the uncertainty
         * @return UNKNOWN delivery declaration
         */
        public static Delivery unknown(String reason) {
            return of(State.UNKNOWN, Optional.empty(), Optional.empty(), Optional.of(reason));
        }

        /**
         * Delivery knowledge states independent of Turn progress and verification.
         */
        public enum State {
            /** No delivery was requested. */ NOT_REQUESTED,
            /** Delivery has not yet produced a conclusive observation. */ PENDING,
            /** Delivery is declared with evidence and a timestamp. */ DELIVERED,
            /** Delivery is declared failed for the supplied reason. */ FAILED,
            /** The delivery outcome remains unknown and is not upgraded to absence or success. */ UNKNOWN
        }
    }
}
