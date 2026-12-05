package io.github.ohyusu.longo.http;

import java.util.Optional;

/**
 * Current business credential validation supplied by trusted HTTP assembly.
 * The returned principal supplies stable owner identity and current permissions;
 * the original authority still checks each requested operation.
 */
@FunctionalInterface
public interface SessionRequestAuthenticator {
    /**
     * Resolves current validity, stable identity and current permissions on every call.
     * @param bearerToken exact presented credential, never a routing identity
     * @return current principal, or empty for an invalid or revoked credential
     */
    Optional<SessionPrincipal> authenticate(String bearerToken);
}
