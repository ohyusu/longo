package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentDelegation;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.api.session.InteractionRef;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import java.util.Objects;
import java.util.Optional;

/**
 * Explicit route context supplied before interpreting a request body.
 *
 * <p>This is an unstable first-party implementation, not a supported extension
 * contract. Construction validates shape, not authentication or authorization.
 * Each complete reference supplies its own scope ancestry; only creation takes
 * an explicit parent scope. Delegation presence does not imply profile support.</p>
 */
public sealed interface CommandReadContext
        permits CommandReadContext.Fork, CommandReadContext.PrepareContext, CommandReadContext.CancelContextWork,
        CommandReadContext.ContributeMemory, CommandReadContext.RevokeMemorySource, CommandReadContext.SubmitChild,
        CommandReadContext.SettleChildWork, CommandReadContext.PauseTurn, CommandReadContext.ResumeTurn,
        CommandReadContext.UpdateSession, CommandReadContext.Create, CommandReadContext.Submit,
        CommandReadContext.Cancel, CommandReadContext.Respond, CommandReadContext.CloseNewWork,
        CommandReadContext.SealCommands {
    /**
     * Returns the supplied immutable actor identity.
     *
     * @return actor without authentication claims
     */
    IntentActor actor();
    /**
     * One parent-owned fork route; source Session identity remains explicit in its original request.
     *
     * @param parentScope opaque parent scope whose authority will receive the fork command
     * @param actor actor declaration bound to the original intent
     * @param delegation optional declaration without authentication or authorization claims
     */
    record Fork(String parentScope, IntentActor actor, Optional<IntentDelegation> delegation) implements CommandReadContext {
        /**
         * Validates the opaque parent scope and non-null identity declarations.
         *
         * @param parentScope opaque parent scope whose authority will receive the fork command
         * @param actor actor declaration bound to the original intent
         * @param delegation optional declaration without authentication or authorization claims
         */
        public Fork {parentScope=WireScalars.opaqueRef(parentScope,"parentScope");Objects.requireNonNull(actor);Objects.requireNonNull(delegation);}
        @Override public String toString(){return "Fork[redacted]";}
    }
    /**
     * Explicit Session route for Context preparation.
     * Construction validates presence without authenticating or authorizing the request.
     *
     * @param target exact Session addressed by the route
     * @param actor actor declaration bound to the original intent
     * @param delegation optional declaration whose validity remains the command authority's responsibility
     */
    record PrepareContext(SessionRef target,IntentActor actor,Optional<IntentDelegation> delegation) implements CommandReadContext {
        /**
         * Retains the non-null route, actor and delegation container.
         *
         * @param target exact Session addressed by the route
         * @param actor actor declaration bound to the original intent
         * @param delegation optional declaration whose validity remains the command authority's responsibility
         */
        public PrepareContext{Objects.requireNonNull(target);Objects.requireNonNull(actor);Objects.requireNonNull(delegation);}
    }
    /**
     * Explicit Session route for cancellation of original Context work.
     * Construction validates presence without authenticating or authorizing the request.
     *
     * @param target exact Session addressed by the route
     * @param actor actor declaration bound to the original intent
     * @param delegation optional declaration whose validity remains the command authority's responsibility
     */
    record CancelContextWork(SessionRef target,IntentActor actor,Optional<IntentDelegation> delegation) implements CommandReadContext {
        /**
         * Retains the non-null route, actor and delegation container.
         *
         * @param target exact Session addressed by the route
         * @param actor actor declaration bound to the original intent
         * @param delegation optional declaration whose validity remains the command authority's responsibility
         */
        public CancelContextWork{Objects.requireNonNull(target);Objects.requireNonNull(actor);Objects.requireNonNull(delegation);}
    }
    /**
     * Explicit Session route for Memory contribution.
     * Construction validates presence without authenticating or authorizing the request.
     *
     * @param target exact Session addressed by the route
     * @param actor actor declaration bound to the original intent
     * @param delegation optional declaration whose validity remains the command authority's responsibility
     */
    record ContributeMemory(SessionRef target,IntentActor actor,Optional<IntentDelegation> delegation) implements CommandReadContext {
        /**
         * Retains the non-null route, actor and delegation container.
         *
         * @param target exact Session addressed by the route
         * @param actor actor declaration bound to the original intent
         * @param delegation optional declaration whose validity remains the command authority's responsibility
         */
        public ContributeMemory{Objects.requireNonNull(target);Objects.requireNonNull(actor);Objects.requireNonNull(delegation);}
    }
    /**
     * Explicit Session route for Memory-source revocation.
     * Construction validates presence without authenticating or authorizing the request.
     *
     * @param target exact Session addressed by the route
     * @param actor actor declaration bound to the original intent
     * @param delegation optional declaration whose validity remains the command authority's responsibility
     */
    record RevokeMemorySource(SessionRef target,IntentActor actor,Optional<IntentDelegation> delegation) implements CommandReadContext {
        /**
         * Retains the non-null route, actor and delegation container.
         *
         * @param target exact Session addressed by the route
         * @param actor actor declaration bound to the original intent
         * @param delegation optional declaration whose validity remains the command authority's responsibility
         */
        public RevokeMemorySource{Objects.requireNonNull(target);Objects.requireNonNull(actor);Objects.requireNonNull(delegation);}
    }


    /**
     * Returns exact delegation presence without checking current support.
     *
     * @return optional supplied delegation
     */
    Optional<IntentDelegation> delegation();

    /**
     * Exact parent Turn route for required-child admission.
     *
     * @param target original parent Turn addressed by the child submission
     * @param actor actor declaration bound to the original intent
     * @param delegation optional declaration without authentication or authorization claims
     */
    record SubmitChild(TurnRef target,IntentActor actor,Optional<IntentDelegation> delegation) implements CommandReadContext {
        /**
         * Retains the non-null original Turn and identity declarations.
         *
         * @param target original parent Turn addressed by the child submission
         * @param actor actor declaration bound to the original intent
         * @param delegation optional declaration without authentication or authorization claims
         */
        public SubmitChild {Objects.requireNonNull(target);Objects.requireNonNull(actor);Objects.requireNonNull(delegation);}
        @Override public String toString(){return "SubmitChild[redacted]";}
    }
    /**
     * Exact parent Turn route for failure settlement.
     *
     * @param target original parent Turn whose child work is being settled
     * @param actor actor declaration bound to the original intent
     * @param delegation optional declaration without authentication or authorization claims
     */
    record SettleChildWork(TurnRef target,IntentActor actor,Optional<IntentDelegation> delegation) implements CommandReadContext {
        /**
         * Retains the non-null original Turn and identity declarations.
         *
         * @param target original parent Turn whose child work is being settled
         * @param actor actor declaration bound to the original intent
         * @param delegation optional declaration without authentication or authorization claims
         */
        public SettleChildWork {Objects.requireNonNull(target);Objects.requireNonNull(actor);Objects.requireNonNull(delegation);}
        @Override public String toString(){return "SettleChildWork[redacted]";}
    }

    /**
     * Explicit Turn route for a pause, with caller identity declarations.
     * Construction checks value presence; it does not authorize the operation.
     *
     * @param target exact Turn addressed by the control route
     * @param actor actor declaration included in the original command intent
     * @param delegation optional delegation declaration, without verification by this value
     * @hidden
     */
    record PauseTurn(TurnRef target, IntentActor actor, Optional<IntentDelegation> delegation) implements CommandReadContext {
        /**
         * Retains the non-null route, actor and delegation container for a pause.
         *
         * @param target exact Turn addressed by the control route
         * @param actor actor declaration to bind into the original intent
         * @param delegation optional declaration whose validity is checked by the command authority
         */
        public PauseTurn { Objects.requireNonNull(target,"target"); Objects.requireNonNull(actor,"actor"); Objects.requireNonNull(delegation,"delegation"); }
        @Override public String toString() { return "PauseTurn[redacted]"; }
    }

    /**
     * Explicit Turn route for a resume, with caller identity declarations.
     * Construction checks value presence; it does not authorize the operation.
     *
     * @param target exact Turn addressed by the control route
     * @param actor actor declaration included in the original command intent
     * @param delegation optional delegation declaration, without verification by this value
     * @hidden
     */
    record ResumeTurn(TurnRef target, IntentActor actor, Optional<IntentDelegation> delegation) implements CommandReadContext {
        /**
         * Retains the non-null route, actor and delegation container for a resume.
         *
         * @param target exact Turn addressed by the control route
         * @param actor actor declaration to bind into the original intent
         * @param delegation optional declaration whose validity is checked by the command authority
         */
        public ResumeTurn { Objects.requireNonNull(target,"target"); Objects.requireNonNull(actor,"actor"); Objects.requireNonNull(delegation,"delegation"); }
        @Override public String toString() { return "ResumeTurn[redacted]"; }
    }

    /**
     * Explicit Session route for a configuration update, with caller identity declarations.
     * Construction checks value presence; it does not authorize the operation.
     *
     * @param target exact Session whose configuration is targeted
     * @param actor actor declaration included in the original command intent
     * @param delegation optional delegation declaration, without verification by this value
     * @hidden
     */
    record UpdateSession(SessionRef target, IntentActor actor, Optional<IntentDelegation> delegation) implements CommandReadContext {
        /**
         * Retains the non-null route, actor and delegation container for a configuration update.
         *
         * @param target exact Session whose configuration is targeted
         * @param actor actor declaration to bind into the original intent
         * @param delegation optional declaration whose validity is checked by the command authority
         */
        public UpdateSession {
            Objects.requireNonNull(target, "target"); Objects.requireNonNull(actor, "actor"); Objects.requireNonNull(delegation, "delegation");
        }
        @Override public String toString() { return "UpdateSession[redacted]"; }
    }

    /**
     * Creation context for one parent scope. This is an unstable first-party value.
     *
     * @param parentScope exact parent identity
     * @param actor supplied actor
     * @param delegation exact delegation presence
     */
    record Create(String parentScope, IntentActor actor, Optional<IntentDelegation> delegation)
            implements CommandReadContext {
        /**
         * Validates context shape without authenticating it.
         *
         * @param parentScope exact parent identity
         * @param actor supplied actor
         * @param delegation exact delegation presence
         */
        public Create {
            parentScope = WireScalars.opaqueRef(parentScope, "parentScope");
            Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(delegation, "delegation");
        }

        @Override
        public String toString() {
            return "Create[redacted]";
        }
    }

    /**
     * Submission context for one Session. This is an unstable first-party value.
     *
     * @param target complete Session identity
     * @param actor supplied actor
     * @param delegation exact delegation presence
     */
    record Submit(SessionRef target, IntentActor actor, Optional<IntentDelegation> delegation)
            implements CommandReadContext {
        /**
         * Validates context shape without authenticating it.
         *
         * @param target complete Session identity
         * @param actor supplied actor
         * @param delegation exact delegation presence
         */
        public Submit {
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(delegation, "delegation");
        }

        @Override
        public String toString() {
            return "Submit[redacted]";
        }
    }

    /**
     * Cancellation context for one Turn. This is an unstable first-party value.
     *
     * @param target complete Turn ancestry
     * @param actor supplied actor
     * @param delegation exact delegation presence
     */
    record Cancel(TurnRef target, IntentActor actor, Optional<IntentDelegation> delegation)
            implements CommandReadContext {
        /**
         * Validates context shape without authenticating it.
         *
         * @param target complete Turn ancestry
         * @param actor supplied actor
         * @param delegation exact delegation presence
         */
        public Cancel {
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(delegation, "delegation");
        }

        @Override
        public String toString() {
            return "Cancel[redacted]";
        }
    }

    /**
     * Response context for one Interaction. This is an unstable first-party value.
     *
     * @param target complete Interaction ancestry
     * @param actor supplied actor
     * @param delegation exact delegation presence
     */
    record Respond(InteractionRef target, IntentActor actor, Optional<IntentDelegation> delegation)
            implements CommandReadContext {
        /**
         * Validates context shape without authenticating it.
         *
         * @param target complete Interaction ancestry
         * @param actor supplied actor
         * @param delegation exact delegation presence
         */
        public Respond {
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(delegation, "delegation");
        }

        @Override
        public String toString() {
            return "Respond[redacted]";
        }
    }

    /**
     * New-work boundary context. This is an unstable first-party value.
     *
     * @param target complete Session identity
     * @param actor supplied actor
     * @param delegation exact delegation presence
     */
    record CloseNewWork(SessionRef target, IntentActor actor, Optional<IntentDelegation> delegation)
            implements CommandReadContext {
        /**
         * Validates context shape without authenticating it.
         *
         * @param target complete Session identity
         * @param actor supplied actor
         * @param delegation exact delegation presence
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
     * Command-seal context. This is an unstable first-party value.
     *
     * @param target complete Session identity
     * @param actor supplied actor
     * @param delegation exact delegation presence
     */
    record SealCommands(SessionRef target, IntentActor actor, Optional<IntentDelegation> delegation)
            implements CommandReadContext {
        /**
         * Validates context shape without authenticating it.
         *
         * @param target complete Session identity
         * @param actor supplied actor
         * @param delegation exact delegation presence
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
}
