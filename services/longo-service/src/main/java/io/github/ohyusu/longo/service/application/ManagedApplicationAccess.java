package io.github.ohyusu.longo.service.application;

import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.durable.material.TargetResource;
import io.github.ohyusu.longo.http.SessionPrincipal;
import io.github.ohyusu.longo.http.SessionRequestAuthenticator;
import io.github.ohyusu.longo.http.ManagementPrincipal;
import java.util.Optional;

/**
 * Connects an application's existing identity and resource authorities to Managed execution.
 * This adapter owns no users, grants, tokens, caches or background refresh process.
 * Every method is called again for a new decision; an earlier result is not a capability.
 *
 * <p>Implementations must be bounded and nonblocking: current checks may run inside the
 * original Session transaction. Resolve existing enterprise policy state directly and fail
 * closed if it is unavailable or too old for that authority's contract. Credentials and
 * authenticated identities must never come from model arguments or request metadata.</p>
 */
public interface ManagedApplicationAccess extends SessionRequestAuthenticator {
    /**
     * Resolves current grants for the exact retained owner, independently of a rotating token.
     * The returned tenant, application, actor and owner binding must all match the request.
     * @param actor original authenticated stable actor
     * @param ownerBindingRef original retained owner binding
     * @return current matching principal, or empty after revocation or when unavailable
     */
    Optional<SessionPrincipal> currentOwner(IntentActor actor, String ownerBindingRef);

    /**
     * Checks this owner's current access to one exact declared online resource. The resource
     * identity is publication data; its kind and possession confer no permission.
     * @param owner current authenticated owner, already checked against the retained identity
     * @param resource exact published target within the bound tenant and application
     * @return current read permission; absent integration denies online resource use
     */
    default boolean permitsRead(SessionPrincipal owner, TargetResource resource) { return false; }

    /**
     * Independent management credential validation. Business grants do not imply management.
     * @param bearerToken exact management credential
     * @return current management principal, or empty by default
     */
    default Optional<ManagementPrincipal> authenticateManagement(String bearerToken) { return Optional.empty(); }

    /**
     * Resolves a separately declared Child target owner. Ambiguous actor-to-owner mappings
     * must return empty; the runtime never chooses a workspace or substitutes a parent owner.
     * @param actor trusted configured target actor
     * @return one explicitly configured current Child owner, or empty by default
     */
    default Optional<SessionPrincipal> childOwner(IntentActor actor) { return Optional.empty(); }
}
