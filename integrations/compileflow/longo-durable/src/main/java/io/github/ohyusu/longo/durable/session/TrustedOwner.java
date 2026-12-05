package io.github.ohyusu.longo.durable.session;

import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Authenticated composition-root binding; never constructed from a request body.
 * @hidden
 */
public record TrustedOwner(IntentActor actor, String ownerBindingRef, Predicate<Action> currentAuthority) {
    /** Owner actions checked against current Host policy at the authority boundary. */
    public enum Action {
        /** Create Session work under this owner. */
        CREATE_SESSION,
        /** Atomically branch an authorized original Session prefix. */
        FORK_SESSION,
        /** Admit new input to an owned Session. */
        SUBMIT,
        /** Admit original required work on a Host-approved child relationship. */
        SUBMIT_CHILD,
        /** Settle an exact unresolved child-work cut without declaring physical stop. */
        SETTLE_CHILD_WORK,
        /** Change Session configuration within its retained limits. */
        UPDATE_SESSION,
        /** Prepare Context in the exact original Run. */
        PREPARE_CONTEXT,
        /** Cancel the original Context preparation. */
        CANCEL_CONTEXT_WORK,
        /** Adopt authorized Context in a future legal Step. */
        USE_CONTEXT,
        /** Contribute an explicitly sourced Memory claim. */
        CONTRIBUTE_MEMORY,
        /** Revoke the exact original Memory source. */
        REVOKE_MEMORY_SOURCE,
        /** Use explicitly selected Memory in a future legal Step. */
        USE_MEMORY,
        /** Request cancellation of the exact Turn. */
        CANCEL_TURN,
        /** Add an independent pause cause to the exact Turn. */
        PAUSE_TURN,
        /** Release the specified original pause cause. */
        RESUME_TURN,
        /** Submit a response through the applicable interaction authority. */
        RESPOND,
        /** Close the Session boundary to new work while preserving accepted commands. */
        CLOSE_NEW_WORK,
        /** Seal command acceptance after the required quiescence conditions hold. */
        SEAL_COMMANDS,
        /** Read authorized Session state and material under current disclosure policy. */
        READ
    }

    /**
     * Validates the already authenticated owner identity and retains its live policy callback.
     *
     * @param actor stable subject resolved by trusted authentication
     * @param ownerBindingRef exact content identity of the owner binding
     * @param currentAuthority callback evaluating the owner's current permission for each action
     * @throws IllegalArgumentException if the owner binding reference is not a canonical digest
     * @throws NullPointerException if the actor or policy callback is null
     */
    public TrustedOwner {
        Objects.requireNonNull(actor, "actor");
        ownerBindingRef = WireScalars.digest(ownerBindingRef, "ownerBindingRef");
        Objects.requireNonNull(currentAuthority, "currentAuthority");
    }

    /**
     * Requires current permission without reusing an earlier acceptance or disclosure decision.
     *
     * @param action owner action being performed
     * @throws SessionAuthorityException with UNAUTHORIZED when the live policy denies the action
     */
    public void require(Action action) {
        if (!currentAuthority.test(Objects.requireNonNull(action, "action"))) {
            throw new SessionAuthorityException(SessionAuthorityException.Reason.UNAUTHORIZED);
        }
    }

    @Override
    public String toString() {
        return "TrustedOwner[redacted]";
    }
}
