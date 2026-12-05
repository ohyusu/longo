package io.github.ohyusu.longo.durable.session;

import io.github.ohyusu.longo.api.session.InteractionRef;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;

/**
 * Current local target grants, shared by admission, disclosure and recovery.
 * @hidden
 */
@FunctionalInterface
public interface InteractionAuthorization {
    /**
     * Default local policy granting no interaction action.
     */
    InteractionAuthorization DENY = (actor, target, action) -> false;

    /**
     * Checks current local permission for the exact interaction, independently of its retained receipt.
     *
     * @param actor authenticated stable subject whose target grant is checked
     * @param target exact Turn and interaction identity
     * @param action interaction operation requiring permission
     * @return whether the subject currently has the requested permission
     */
    boolean permits(IntentActor actor, InteractionRef target, InteractionAction action);
}
