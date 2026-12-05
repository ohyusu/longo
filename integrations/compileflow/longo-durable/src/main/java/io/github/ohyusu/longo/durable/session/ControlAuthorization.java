package io.github.ohyusu.longo.durable.session;

import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;

/**
 * Current stable-subject authority for accepted-control recovery, independent of rotating credentials.
 * @hidden
 */
@FunctionalInterface
public interface ControlAuthorization {
    /**
     * Must be a current, local, nonblocking policy read; never use a retained bearer token or acceptance snapshot.
     *
     * @param actor original authenticated stable subject of the accepted control
     * @param ownerBindingRef exact owner binding of the target Session
     * @param action control action whose current permission is required
     * @return whether the subject currently has permission for this action and owner binding
     */
    boolean permits(IntentActor actor, String ownerBindingRef, TrustedOwner.Action action);
}
