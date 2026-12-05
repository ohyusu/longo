package io.github.ohyusu.longo.http;

import java.util.Optional;

/**
 * Current management credential validation supplied by trusted HTTP assembly.
 * Management routes use this resolver independently of business authentication;
 * the original authority still checks current management permissions.
 */
@FunctionalInterface
public interface ManagementRequestAuthenticator {
    /**
     * Resolves the trusted domain, stable actor and current management permissions on every call.
     *
     * @param bearerToken credential portion of the Bearer authorization field, used for current validation
     * @return authenticated current principal, or an empty result when the credential is not valid
     */
    Optional<ManagementPrincipal> authenticate(String bearerToken);
}
