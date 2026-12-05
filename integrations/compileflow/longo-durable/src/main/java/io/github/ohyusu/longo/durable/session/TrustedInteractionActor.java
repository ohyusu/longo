package io.github.ohyusu.longo.durable.session;

import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Authenticated approver identity. No owner binding can be supplied or inherited.
 * @hidden
 */
public record TrustedInteractionActor(IntentActor actor, Predicate<InteractionAction> currentAuthority) {
    /**
     * Retains an already authenticated actor and the live interaction policy supplied by the Host.
     *
     * @param actor stable authenticated subject; never resolved from untrusted request claims
     * @param currentAuthority callback checking current permission for each interaction action
     * @throws NullPointerException if either trusted input is null
     */
    public TrustedInteractionActor {
        Objects.requireNonNull(actor);
        Objects.requireNonNull(currentAuthority);
    }

    /**
     * Checks the actor's current permission for this interaction operation.
     *
     * @param action exact interaction operation being admitted or observed
     * @throws SessionAuthorityException with UNAUTHORIZED when current permission is absent
     */
    public void require(InteractionAction action) {
        if (!currentAuthority.test(Objects.requireNonNull(action))) {
            throw new SessionAuthorityException(SessionAuthorityException.Reason.UNAUTHORIZED);
        }
    }

    @Override
    public String toString() {
        return "TrustedInteractionActor[redacted]";
    }
}
