package io.github.ohyusu.longo.durable.session;

import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;

/** Current stable-subject Memory authority, independent of requests and rotating credentials. @hidden */
@FunctionalInterface
public interface MemoryAuthorization {
    enum Access { READ, USE_MEMORY }
    MemoryAuthorization DENY = (actor, ownerBindingRef, access) -> false;

    /**
     * Must be a current local nonblocking policy read, never a retained token or acceptance snapshot.
     * Does not establish an atomic fence against later changes in an external authorization system.
     * @param actor verified original stable subject
     * @param ownerBindingRef exact original owner binding
     * @param access current Memory permission required
     * @return whether the permission currently exists
     */
    boolean permits(IntentActor actor, String ownerBindingRef, Access access);
}
