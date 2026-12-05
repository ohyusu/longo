package io.github.ohyusu.longo.api.wire;

import io.github.ohyusu.longo.api.session.ChildSettlementRequest;
import io.github.ohyusu.longo.api.session.ChildSubmitRequest;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.ContextPreparationRequest;
import io.github.ohyusu.longo.api.session.ContextUse;
import io.github.ohyusu.longo.api.session.MemoryRevokeRequest;
import io.github.ohyusu.longo.api.session.MemoryUse;
import io.github.ohyusu.longo.api.session.MemoryWriteRequest;
import io.github.ohyusu.longo.api.session.PauseTurnRequest;
import io.github.ohyusu.longo.api.session.ResumeTurnRequest;
import io.github.ohyusu.longo.api.session.UpdateSessionRequest;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.session.InteractionRef;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Closed structural inputs to the first-party command intent writer.
 *
 * <p>This interface, its command variants and the intent writers remain unstable
 * first-party implementation contracts. The nested {@link IntentActor} and
 * {@link ActorKind} values are separately supported by public management,
 * authentication and Harness APIs; that support does not extend to the
 * surrounding command inputs or writers.</p>
 *
 * <p>Construction does not authenticate an actor or admit a command. Content
 * and metadata wire validation completes only during encoding.</p>
 */
public sealed interface CommandIntentInput
        permits CommandIntentInput.ForkSession, CommandIntentInput.PrepareContext, CommandIntentInput.CancelContextWork, CommandIntentInput.ContributeMemory, CommandIntentInput.RevokeMemorySource, CommandIntentInput.SubmitChild, CommandIntentInput.SettleChildWork, CommandIntentInput.CreateSession, CommandIntentInput.Submit, CommandIntentInput.CancelTurn,
        CommandIntentInput.Respond, CommandIntentInput.CloseNewWork, CommandIntentInput.SealCommands, CommandIntentInput.UpdateSession, CommandIntentInput.PauseTurn, CommandIntentInput.ResumeTurn {
    /**
     * Returns the supplied stable actor identity without authenticating it.
     *
     * @return supplied stable actor identity, without authentication claims
     */
    IntentActor actor();

    /**
     * Returns the exact optional delegation supplied for this intent.
     *
     * @return exact delegation presence; encoding does not imply profile support
     */
    Optional<IntentDelegation> delegation();

    /**
     * Describes one original parent-scope history-fork command; the authority allocates its target identity.
     *
     * @param parentScope original parent command namespace
     * @param actor supplied stable actor identity, without authentication claims
     * @param request exact source, history selection and target creation parameters
     * @param delegation exact optional delegation; no profile support is inferred
     */
    record ForkSession(String parentScope, IntentActor actor,
            io.github.ohyusu.longo.api.session.ForkSessionRequest request,
            Optional<IntentDelegation> delegation) implements CommandIntentInput {
        /**
         * Validates the original scope and non-null structural inputs without admitting a fork.
         *
         * @param parentScope original parent command namespace
         * @param actor supplied stable actor identity, without authentication claims
         * @param request exact fork request
         * @param delegation exact optional delegation; no profile support is inferred
         */
        public ForkSession {
            parentScope = WireScalars.opaqueRef(parentScope, "parentScope");
            Objects.requireNonNull(actor, "actor"); Objects.requireNonNull(request, "request"); Objects.requireNonNull(delegation, "delegation");
        }
        @Override public String toString() { return "ForkSession[redacted]"; }
    }

    /**
     * Describes preparation of Context for the declared origin Session.
     *
     * @param target complete target Session reference
     * @param actor supplied stable actor identity, without authentication claims
     * @param request original summary or retrieval preparation request
     * @param delegation exact optional delegation; no profile support is inferred
     */
    record PrepareContext(SessionRef target, IntentActor actor, ContextPreparationRequest request, Optional<IntentDelegation> delegation) implements CommandIntentInput {
        /**
         * Requires the request's origin Turn to belong to the declared target Session.
         *
         * @param target complete target Session reference
         * @param actor supplied stable actor identity, without authentication claims
         * @param request original summary or retrieval preparation request
         * @param delegation exact optional delegation; no profile support is inferred
         */
        public PrepareContext { Objects.requireNonNull(target); Objects.requireNonNull(actor); Objects.requireNonNull(request); Objects.requireNonNull(delegation); if (!target.equals(request.originTurn().sessionRef())) throw new IllegalArgumentException("Context origin Session mismatch"); }
        @Override public String toString() { return "PrepareContext[redacted]"; }
    }
    /**
     * Describes cancellation of one original Context preparation in the same parent scope.
     *
     * @param target complete target Session reference
     * @param actor supplied stable actor identity, without authentication claims
     * @param preparation original preparation command reference
     * @param delegation exact optional delegation; no profile support is inferred
     */
    record CancelContextWork(SessionRef target, IntentActor actor, CommandRef preparation, Optional<IntentDelegation> delegation) implements CommandIntentInput {
        /**
         * Requires non-null inputs and a preparation reference in the target's parent scope.
         *
         * @param target complete target Session reference
         * @param actor supplied stable actor identity, without authentication claims
         * @param preparation original preparation command reference
         * @param delegation exact optional delegation; no profile support is inferred
         */
        public CancelContextWork { Objects.requireNonNull(target); Objects.requireNonNull(actor); Objects.requireNonNull(preparation); Objects.requireNonNull(delegation); if (!target.scope().equals(preparation.scope())) throw new IllegalArgumentException("Context preparation scope mismatch"); }
        @Override public String toString() { return "CancelContextWork[redacted]"; }
    }

    /**
     * Describes one explicit Memory contribution in the declared Session command namespace.
     *
     * @param target complete target Session reference
     * @param actor supplied stable actor identity, without authentication claims
     * @param request original Memory contribution and source declarations
     * @param delegation exact optional delegation; no profile support is inferred
     */
    record ContributeMemory(SessionRef target,IntentActor actor,MemoryWriteRequest request,Optional<IntentDelegation> delegation) implements CommandIntentInput {
        /**
         * Requires the non-null structural Memory contribution inputs.
         *
         * @param target complete target Session reference
         * @param actor supplied stable actor identity, without authentication claims
         * @param request original Memory contribution and source declarations
         * @param delegation exact optional delegation; no profile support is inferred
         */
        public ContributeMemory {Objects.requireNonNull(target);Objects.requireNonNull(actor);Objects.requireNonNull(request);Objects.requireNonNull(delegation);}
        @Override public String toString(){return "ContributeMemory[redacted]";}
    }
    /**
     * Describes revocation of an explicitly selected Memory source.
     *
     * @param target complete target Session reference
     * @param actor supplied stable actor identity, without authentication claims
     * @param request original source and source-revision fence
     * @param delegation exact optional delegation; no profile support is inferred
     */
    record RevokeMemorySource(SessionRef target,IntentActor actor,MemoryRevokeRequest request,Optional<IntentDelegation> delegation) implements CommandIntentInput {
        /**
         * Requires the non-null structural source-revocation inputs.
         *
         * @param target complete target Session reference
         * @param actor supplied stable actor identity, without authentication claims
         * @param request original source and source-revision fence
         * @param delegation exact optional delegation; no profile support is inferred
         */
        public RevokeMemorySource {Objects.requireNonNull(target);Objects.requireNonNull(actor);Objects.requireNonNull(request);Objects.requireNonNull(delegation);}
        @Override public String toString(){return "RevokeMemorySource[redacted]";}
    }
    /**
     * Describes required-child submission in the original parent Turn command namespace.
     *
     * @param target complete original parent Turn reference
     * @param actor supplied stable actor identity, without authentication claims
     * @param request exact child destination and submission
     * @param delegation exact optional delegation; no profile support is inferred
     */
    record SubmitChild(TurnRef target,IntentActor actor,ChildSubmitRequest request,Optional<IntentDelegation> delegation) implements CommandIntentInput {
        /**
         * Requires the non-null structural required-child submission inputs.
         *
         * @param target complete original parent Turn reference
         * @param actor supplied stable actor identity, without authentication claims
         * @param request exact child destination and submission
         * @param delegation exact optional delegation; no profile support is inferred
         */
        public SubmitChild {Objects.requireNonNull(target);Objects.requireNonNull(actor);Objects.requireNonNull(request);Objects.requireNonNull(delegation);}
        @Override public String toString(){return "SubmitChild[redacted]";}
    }
    /**
     * Describes an explicit non-success disposition of an exact required-work cut.
     *
     * @param target complete original parent Turn reference
     * @param actor supplied stable actor identity, without authentication claims
     * @param request original required-work revision and item dispositions
     * @param delegation exact optional delegation; no profile support is inferred
     */
    record SettleChildWork(TurnRef target,IntentActor actor,ChildSettlementRequest request,Optional<IntentDelegation> delegation) implements CommandIntentInput {
        /**
         * Requires the non-null structural required-work settlement inputs.
         *
         * @param target complete original parent Turn reference
         * @param actor supplied stable actor identity, without authentication claims
         * @param request original required-work revision and item dispositions
         * @param delegation exact optional delegation; no profile support is inferred
         */
        public SettleChildWork {Objects.requireNonNull(target);Objects.requireNonNull(actor);Objects.requireNonNull(request);Objects.requireNonNull(delegation);}
        @Override public String toString(){return "SettleChildWork[redacted]";}
    }

    /**
     * Adds a pause cause to one exact Turn in its original Session command namespace.
     * Construction is structural and does not admit or authorize the command.
     *
     * @param target complete Turn identity including its Session scope
     * @param actor supplied stable actor identity, without authentication claims
     * @param request explicit bounded pause reason
     * @param delegation exact optional delegation; no profile support is inferred
     */
    record PauseTurn(TurnRef target, IntentActor actor,
            PauseTurnRequest request,
            Optional<IntentDelegation> delegation) implements CommandIntentInput {
        /**
         * Validates the required structural input fields without admitting the command.
         *
         * @param target complete Turn identity including its Session scope
         * @param actor supplied stable actor identity, without authentication claims
         * @param request explicit bounded pause reason
         * @param delegation exact optional delegation; no profile support is inferred
         */
        public PauseTurn {
            Objects.requireNonNull(target, "target"); Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(request, "request"); Objects.requireNonNull(delegation, "delegation");

        }
        @Override public String toString() { return "PauseTurn[redacted]"; }
    }

    /**
     * Releases one exact pause cause in its original Session command namespace.
     * Construction is structural and does not admit or authorize the command.
     *
     * @param target complete Turn identity matching the cause being released
     * @param actor supplied stable actor identity, without authentication claims
     * @param request exact retained pause-cause reference
     * @param delegation exact optional delegation; no profile support is inferred
     */
    record ResumeTurn(TurnRef target, IntentActor actor,
            ResumeTurnRequest request,
            Optional<IntentDelegation> delegation) implements CommandIntentInput {
        /**
         * Validates the structural input and requires the retained cause to target this exact Turn.
         *
         * @param target complete Turn identity matching the cause being released
         * @param actor supplied stable actor identity, without authentication claims
         * @param request exact retained pause-cause reference
         * @param delegation exact optional delegation; no profile support is inferred
         */
        public ResumeTurn {
            Objects.requireNonNull(target, "target"); Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(request, "request"); Objects.requireNonNull(delegation, "delegation");
            if (!request.causeRef().turnRef().equals(target)) throw new IllegalArgumentException("Resume cause targets another Turn");
        }
        @Override public String toString() { return "ResumeTurn[redacted]"; }
    }

    /**
     * Requests one exact configuration update in its original Session command namespace.
     * Construction is structural and does not admit or authorize the command.
     *
     * @param target complete Session identity including its authority scope
     * @param actor supplied stable actor identity, without authentication claims
     * @param request expected configuration revision and explicit patch fields
     * @param delegation exact optional delegation; no profile support is inferred
     */
    record UpdateSession(SessionRef target, IntentActor actor,
            UpdateSessionRequest request,
            Optional<IntentDelegation> delegation) implements CommandIntentInput {
        /**
         * Validates the required structural input fields without admitting the command.
         *
         * @param target complete Session identity including its authority scope
         * @param actor supplied stable actor identity, without authentication claims
         * @param request expected configuration revision and explicit patch fields
         * @param delegation exact optional delegation; no profile support is inferred
         */
        public UpdateSession {
            Objects.requireNonNull(target, "target"); Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(request, "request"); Objects.requireNonNull(delegation, "delegation");
        }
        @Override public String toString() { return "UpdateSession[redacted]"; }
    }

    /**
     * Creates under one explicit parent scope.
     * This is an unstable first-party input value.
     *
     * @param parentScope exact parent scope
     * @param actor supplied stable actor
     * @param request explicit request values
     * @param delegation exact optional delegation
     */
    record CreateSession(String parentScope, IntentActor actor, CreateRequest request,
            Optional<IntentDelegation> delegation) implements CommandIntentInput {
        /**
         * Validates and snapshots this structural input.
         *
         * @param parentScope exact parent scope
         * @param actor supplied stable actor
         * @param request explicit request values
         * @param delegation exact optional delegation
         */
        public CreateSession {
            parentScope = WireScalars.opaqueRef(parentScope, "parentScope");
            Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(request, "request");
            Objects.requireNonNull(delegation, "delegation");
        }

        @Override
        public String toString() {
            return "CreateSession[redacted]";
        }
    }

    /**
     * Submits to one complete Session target.
     * This is an unstable first-party input value.
     *
     * @param target complete target identity
     * @param actor supplied stable actor
     * @param request explicit request values
     * @param delegation exact optional delegation
     */
    record Submit(SessionRef target, IntentActor actor, SubmitRequest request, Optional<IntentDelegation> delegation)
            implements CommandIntentInput {
        /**
         * Validates and snapshots this structural input.
         *
         * @param target complete target identity
         * @param actor supplied stable actor
         * @param request explicit request values
         * @param delegation exact optional delegation
         */
        public Submit {
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(request, "request");
            Objects.requireNonNull(delegation, "delegation");
            if(request.context().isPresent()&&!target.scope().equals(request.context().orElseThrow().preparation().scope()))throw new IllegalArgumentException("Context use Session scope mismatch");
        }

        @Override
        public String toString() {
            return "Submit[redacted]";
        }
    }

    /**
     * Cancels one complete Turn target.
     * This is an unstable first-party input value.
     *
     * @param target complete target identity
     * @param actor supplied stable actor
     * @param delegation exact optional delegation
     */
    record CancelTurn(TurnRef target, IntentActor actor, Optional<IntentDelegation> delegation)
            implements CommandIntentInput {
        /**
         * Validates and snapshots this structural input.
         *
         * @param target complete target identity
         * @param actor supplied stable actor
         * @param delegation exact optional delegation
         */
        public CancelTurn {
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(delegation, "delegation");
        }

        @Override
        public String toString() {
            return "CancelTurn[redacted]";
        }
    }

    /**
     * Responds to one complete Interaction target.
     * This is an unstable first-party input value.
     *
     * @param target complete target identity
     * @param actor supplied stable actor
     * @param request explicit request values
     * @param delegation exact optional delegation
     */
    record Respond(InteractionRef target, IntentActor actor, RespondRequest request,
            Optional<IntentDelegation> delegation) implements CommandIntentInput {
        /**
         * Validates and snapshots this structural input.
         *
         * @param target complete target identity
         * @param actor supplied stable actor
         * @param request explicit request values
         * @param delegation exact optional delegation
         */
        public Respond {
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(request, "request");
            Objects.requireNonNull(delegation, "delegation");
        }

        @Override
        public String toString() {
            return "Respond[redacted]";
        }
    }

    /**
     * Closes new work for one Session.
     * This is an unstable first-party input value.
     *
     * @param target complete target identity
     * @param actor supplied stable actor
     * @param delegation exact optional delegation
     */
    record CloseNewWork(SessionRef target, IntentActor actor, Optional<IntentDelegation> delegation)
            implements CommandIntentInput {
        /**
         * Validates and snapshots this structural input.
         *
         * @param target complete target identity
         * @param actor supplied stable actor
         * @param delegation exact optional delegation
         */
        public CloseNewWork {
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(delegation, "delegation");
        }

        @Override
        public String toString() {
            return "CloseNewWork[redacted]";
        }
    }

    /**
     * Seals new commands for one Session.
     * This is an unstable first-party input value.
     *
     * @param target complete target identity
     * @param actor supplied stable actor
     * @param delegation exact optional delegation
     */
    record SealCommands(SessionRef target, IntentActor actor, Optional<IntentDelegation> delegation)
            implements CommandIntentInput {
        /**
         * Validates and snapshots this structural input.
         *
         * @param target complete target identity
         * @param actor supplied stable actor
         * @param delegation exact optional delegation
         */
        public SealCommands {
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(delegation, "delegation");
        }

        @Override
        public String toString() {
            return "SealCommands[redacted]";
        }
    }

    /**
     * Category of a supplied actor used by public management, authentication and Harness APIs.
     * This supported value does not authenticate a subject or grant current permissions.
     */
    enum ActorKind {
        /**
         * Human subject.
         */
        HUMAN,
        /**
         * Service subject.
         */
        SERVICE
    }

    /**
     * Supplied actor identity used by public management, authentication and Harness APIs.
     * This supported value retains the issuer, subject and category independently of
     * rotating credentials. Construction validates the structural identity only;
     * the trusted authenticator and original authority establish current validity
     * and permissions.
     *
     * @param issuerId exact issuer identity
     * @param subjectId exact subject identity
     * @param kind stable actor category
     */
    record IntentActor(String issuerId, String subjectId, ActorKind kind) {
        /**
         * Validates and snapshots this structural input.
         *
         * @param issuerId exact issuer identity
         * @param subjectId exact subject identity
         * @param kind stable actor category
         */
        public IntentActor {
            issuerId = WireScalars.opaqueRef(issuerId, "issuerId");
            subjectId = WireScalars.opaqueRef(subjectId, "subjectId");
            Objects.requireNonNull(kind, "kind");
        }

        @Override
        public String toString() {
            return "IntentActor[redacted]";
        }
    }

    /**
     * Exact delegation expression; current profiles may reject it.
     * This is an unstable first-party input value.
     *
     * @param issuerId exact grant issuer
     * @param grantId exact grant identity
     * @param grantRevision nonnegative grant revision
     * @param grantMaterialRef exact grant digest
     */
    record IntentDelegation(String issuerId, String grantId, long grantRevision, String grantMaterialRef) {
        /**
         * Validates and snapshots this structural input.
         *
         * @param issuerId exact grant issuer
         * @param grantId exact grant identity
         * @param grantRevision nonnegative grant revision
         * @param grantMaterialRef exact grant digest
         */
        public IntentDelegation {
            issuerId = WireScalars.opaqueRef(issuerId, "issuerId");
            grantId = WireScalars.opaqueRef(grantId, "grantId");
            WireScalars.wideUInt(grantRevision, "grantRevision");
            grantMaterialRef = WireScalars.digest(grantMaterialRef, "grantMaterialRef");
        }

        @Override
        public String toString() {
            return "IntentDelegation[redacted]";
        }
    }

    /**
     * Creation fields preserve absence and explicit empty values.
     * This is an unstable first-party input value.
     *
     * @param releaseRef optional exact Release digest
     * @param requiredGuarantees optional guarantees in original order
     * @param requestedLimits optional explicit limits
     */
    record CreateRequest(Optional<String> releaseRef, Optional<List<RequiredGuarantee>> requiredGuarantees,
            Optional<RequestedLimits> requestedLimits) {
        /**
         * Validates and snapshots this structural input.
         *
         * @param releaseRef optional exact Release digest
         * @param requiredGuarantees optional guarantees in original order
         * @param requestedLimits optional explicit limits
         */
        public CreateRequest {
            releaseRef = Objects
                .requireNonNull(releaseRef, "releaseRef")
                .map(value -> WireScalars.digest(value, "releaseRef"));
            requiredGuarantees = Objects
                .requireNonNull(requiredGuarantees, "requiredGuarantees")
                .map(CommandIntentInput::copyGuarantees);
            Objects.requireNonNull(requestedLimits, "requestedLimits");
        }

        @Override
        public String toString() {
            return "CreateRequest[redacted]";
        }
    }

    /**
     * One requested guarantee; support is checked by the authority.
     * This is an unstable first-party input value.
     *
     * @param id canonical lower-case guarantee identifier
     * @param version positive guarantee version
     */
    record RequiredGuarantee(String id, long version) {
        /**
         * Validates and snapshots this structural input.
         *
         * @param id canonical lower-case guarantee identifier
         * @param version positive guarantee version
         */
        public RequiredGuarantee {
            id = WireScalars.guaranteeId(id);
            WireScalars.positiveCount(version, "version");
        }

        @Override
        public String toString() {
            return "RequiredGuarantee[redacted]";
        }
    }

    /**
     * Explicit positive limits, without defaults or negotiation.
     * This is an unstable first-party input value.
     *
     * @param maxAcceptedTurns optional positive accepted Turn limit
     * @param maxQueuedTurns optional positive queued Turn limit
     * @param maxInputBytesPerCommand optional positive input byte limit
     */
    record RequestedLimits(OptionalLong maxAcceptedTurns, OptionalLong maxQueuedTurns,
            OptionalLong maxInputBytesPerCommand) {
        /**
         * Validates and snapshots this structural input.
         *
         * @param maxAcceptedTurns optional positive accepted Turn limit
         * @param maxQueuedTurns optional positive queued Turn limit
         * @param maxInputBytesPerCommand optional positive input byte limit
         */
        public RequestedLimits {
            Objects
                .requireNonNull(maxAcceptedTurns, "maxAcceptedTurns")
                .ifPresent(value -> WireScalars.positiveCount(value, "maxAcceptedTurns"));
            Objects
                .requireNonNull(maxQueuedTurns, "maxQueuedTurns")
                .ifPresent(value -> WireScalars.positiveCount(value, "maxQueuedTurns"));
            Objects
                .requireNonNull(maxInputBytesPerCommand, "maxInputBytesPerCommand")
                .ifPresent(value -> WireScalars.positiveCount(value, "maxInputBytesPerCommand"));
        }

        @Override
        public String toString() {
            return "RequestedLimits[redacted]";
        }
    }

    /**
     * Submission fields preserve explicit history and deadline.
     * This is an unstable first-party input value.
     *
     * @param input structural content snapshot
     * @param history optional explicit history policy
     * @param expectedConfigRevision optional nonnegative revision
     * @param deadline optional exact microsecond deadline
     * @param memory optional exact claim selection, normalized to absence when empty
     * @param context optional original preparation and candidate selected for adoption
     */
    record SubmitRequest(UserInput input, Optional<History> history, OptionalLong expectedConfigRevision,
            Optional<Instant> deadline, Optional<MemoryUse> memory,
            Optional<ContextUse> context) {
        /**
         * Creates a submission with explicit Memory use and no Context adoption.
         *
         * @param input structural content snapshot
         * @param history optional exact history policy
         * @param revision optional nonnegative configuration revision
         * @param deadline optional exact microsecond deadline
         * @param memory optional selected claim versions; an empty claim selection is normalized to absence
         */
        public SubmitRequest(UserInput input,Optional<History> history,OptionalLong revision,Optional<Instant> deadline,Optional<MemoryUse> memory){this(input,history,revision,deadline,memory,Optional.empty());}
        /**
         * Creates a submission without explicit Memory use or Context adoption.
         *
         * @param input structural content snapshot
         * @param history optional exact history policy
         * @param revision optional nonnegative configuration revision
         * @param deadline optional exact microsecond deadline
         */
        public SubmitRequest(UserInput input,Optional<History> history,OptionalLong revision,Optional<Instant> deadline){this(input,history,revision,deadline,Optional.empty());}
        /**
         * Validates and snapshots this structural input.
         *
         * @param input structural content snapshot
         * @param history optional explicit history policy
         * @param expectedConfigRevision optional nonnegative revision
         * @param deadline optional exact microsecond deadline
         * @param memory optional exact claim selection, normalized to absence when empty
         * @param context optional original preparation and candidate selected for adoption
         */
        public SubmitRequest {
            context=Objects.requireNonNull(context,"context");
            memory=Objects.requireNonNull(memory).filter(v->!v.claims().isEmpty());
            Objects.requireNonNull(input, "input");
            Objects.requireNonNull(history, "history");
            Objects
                .requireNonNull(expectedConfigRevision, "expectedConfigRevision")
                .ifPresent(value -> WireScalars.wideUInt(value, "expectedConfigRevision"));
            Objects.requireNonNull(deadline, "deadline").ifPresent(WireScalars::microInstant);
        }

        @Override
        public String toString() {
            return "SubmitRequest[redacted]";
        }
    }

    /**
     * Bounded structural snapshot; wire text validation occurs in the codec.
     * This is an unstable first-party input value.
     *
     * @param content nonempty ordered immutable content snapshot
     * @param metadata optional exact metadata snapshot
     */
    record UserInput(List<MessageContent> content, Optional<Map<String, String>> metadata) {
        /**
         * Validates and snapshots this structural input.
         *
         * @param content nonempty ordered immutable content snapshot
         * @param metadata optional exact metadata snapshot
         */
        public UserInput {
            content = ContentNodes.copyMessageContent(content);
            ContentNodes.Budget budget = new ContentNodes.Budget(CommandIntentCodec.MAX_INTENT_BYTES);
            ContentNodes.includeMessageContent(budget, content);
            metadata = Objects
                .requireNonNull(metadata, "metadata")
                .map(values -> copyMetadata(values, budget));
        }

        @Override
        public String toString() {
            return "UserInput[redacted]";
        }
    }

    /**
     * Closed history choices for the unstable first-party intent input.
     */
    sealed interface History permits SerialCommittedAtStart, ExactCommittedHead {
    }

    /**
     * Explicit serial history choice, distinct from absence.
     * This is an unstable first-party input value.
     */
    record SerialCommittedAtStart() implements History {
        /**
         * Creates the explicit serial history choice.
         */
        public SerialCommittedAtStart {
        }

        @Override
        public String toString() {
            return "SerialCommittedAtStart[redacted]";
        }
    }

    /**
     * Explicit committed head; zero remains a valid expression.
     * This is an unstable first-party input value.
     *
     * @param head nonnegative committed history head
     */
    record ExactCommittedHead(long head) implements History {
        /**
         * Validates and snapshots this structural input.
         *
         * @param head nonnegative committed history head
         */
        public ExactCommittedHead {
            WireScalars.wideUInt(head, "head");
        }

        @Override
        public String toString() {
            return "ExactCommittedHead[redacted]";
        }
    }

    /**
     * Exact revision and decision for one Interaction.
     * This is an unstable first-party input value.
     *
     * @param expectedRevision positive Interaction revision
     * @param decision explicit approval or rejection
     */
    record RespondRequest(long expectedRevision, Decision decision) {
        /**
         * Validates and snapshots this structural input.
         *
         * @param expectedRevision positive Interaction revision
         * @param decision explicit approval or rejection
         */
        public RespondRequest {
            WireScalars.positiveCount(expectedRevision, "expectedRevision");
            Objects.requireNonNull(decision, "decision");
        }

        @Override
        public String toString() {
            return "RespondRequest[redacted]";
        }
    }

    /**
     * Closed response decisions for the unstable first-party intent input.
     */
    sealed interface Decision permits Approve, Reject {
    }

    /**
     * References the original PreparedCall, without granting permission.
     * This is an unstable first-party input value.
     *
     * @param preparedCallRef exact original PreparedCall digest
     */
    record Approve(String preparedCallRef) implements Decision {
        /**
         * Validates and snapshots this structural input.
         *
         * @param preparedCallRef exact original PreparedCall digest
         */
        public Approve {
            preparedCallRef = WireScalars.digest(preparedCallRef, "preparedCallRef");
        }

        @Override
        public String toString() {
            return "Approve[redacted]";
        }
    }

    /**
     * Expresses an exact rejection reason code.
     * This is an unstable first-party input value.
     *
     * @param reasonCode exact opaque reason code
     */
    record Reject(String reasonCode) implements Decision {
        /**
         * Validates and snapshots this structural input.
         *
         * @param reasonCode exact opaque reason code
         */
        public Reject {
            reasonCode = WireScalars.opaqueRef(reasonCode, "reasonCode");
        }

        @Override
        public String toString() {
            return "Reject[redacted]";
        }
    }

    private static List<RequiredGuarantee> copyGuarantees(List<RequiredGuarantee> source) {
        Objects.requireNonNull(source, "requiredGuarantees");
        checkOptionalCollectionCount(source.size(), "requiredGuarantees");
        List<RequiredGuarantee> copy = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (RequiredGuarantee guarantee : source) {
            if (copy.size() == 64) {
                throw new IllegalArgumentException("requiredGuarantees must contain at most 64 items");
            }
            Objects.requireNonNull(guarantee, "requiredGuarantee");
            if (!ids.add(guarantee.id())) {
                throw new IllegalArgumentException("requiredGuarantees must have distinct identifiers");
            }
            copy.add(guarantee);
        }
        checkOptionalCollectionCount(copy.size(), "requiredGuarantees");
        return List.copyOf(copy);
    }

    private static Map<String, String> copyMetadata(Map<String, String> source, ContentNodes.Budget budget) {
        Objects.requireNonNull(source, "metadata");
        checkOptionalCollectionCount(source.size(), "metadata");
        Map<String, String> copy = new LinkedHashMap<>();
        int count = 0;
        for (Map.Entry<String, String> entry : source.entrySet()) {
            if (++count > 64) {
                throw new IllegalArgumentException("metadata must contain at most 64 items");
            }
            Objects.requireNonNull(entry, "metadata entry");
            String key = Objects.requireNonNull(entry.getKey(), "metadata key");
            String value = Objects.requireNonNull(entry.getValue(), "metadata value");
            // Reject oversized text before even hashing a metadata key.
            budget.include(key);
            budget.include(value);
            if (copy.putIfAbsent(key, value) != null) {
                throw new IllegalArgumentException("metadata entries must have distinct keys");
            }
        }
        checkOptionalCollectionCount(copy.size(), "metadata");
        return Collections.unmodifiableMap(copy);
    }

    private static void checkOptionalCollectionCount(int count, String name) {
        if (count < 0 || count > 64) {
            throw new IllegalArgumentException(name + " must contain at most 64 items");
        }
    }
}
