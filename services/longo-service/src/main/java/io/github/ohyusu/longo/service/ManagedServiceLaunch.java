package io.github.ohyusu.longo.service;

import io.github.ohyusu.longo.http.SessionRequestAuthenticator;
import io.github.ohyusu.longo.http.ManagementRequestAuthenticator;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Explicit prepared launch; the process owns resources only through the supplied cleanup owner. @hidden
 */
public record ManagedServiceLaunch(List<ManagedDomain> domains, int maximumDomains,
        SessionRequestAuthenticator authenticator, InetSocketAddress bindAddress, int httpWorkers, int httpQueueCapacity,
        AutoCloseable resources, Optional<ManagementRequestAuthenticator> managementAuthenticator) {
    /**
     * Validates immutable configuration shape without starting any application or listener.
     */
    public ManagedServiceLaunch {
        domains = List.copyOf(Objects.requireNonNull(domains, "domains"));
        Objects.requireNonNull(authenticator, "authenticator");
        managementAuthenticator = Objects.requireNonNull(managementAuthenticator, "managementAuthenticator");
        Objects.requireNonNull(bindAddress, "bindAddress");
        Objects.requireNonNull(resources, "resources");
        if (maximumDomains < 1 || maximumDomains > 1024 || domains.isEmpty() || domains.size() > maximumDomains
                || bindAddress.isUnresolved() || httpWorkers < 1 || httpWorkers > 256 || httpQueueCapacity < 1
                || httpQueueCapacity > 65536) {
            throw new IllegalArgumentException("Invalid prepared service launch");
        }
    }

    /**
     * Prepares business routes only; management authentication is absent by default.
     * @param domains immutable registered domains
     * @param maximumDomains explicit domain capacity
     * @param authenticator current business authentication
     * @param bindAddress explicit listener address
     * @param httpWorkers bounded HTTP workers
     * @param httpQueueCapacity bounded pending HTTP requests
     * @param resources cleanup owner for this launch
     */
    public ManagedServiceLaunch(List<ManagedDomain> domains, int maximumDomains,
            SessionRequestAuthenticator authenticator, InetSocketAddress bindAddress, int httpWorkers,
            int httpQueueCapacity, AutoCloseable resources) {
        this(domains, maximumDomains, authenticator, bindAddress, httpWorkers, httpQueueCapacity, resources,
                Optional.empty());
    }

    /**
     * Returns the launch with independent, explicit management authentication.
     * Domains must separately enable release-admission policy management; this method does not grant
     * business permissions or change domain configuration. The returned launch borrows the same cleanup
     * owner and is used instead of this launch, not as a second resource owner.
     * @param management current trusted management authenticator
     * @return replacement launch, with all other assembly and ownership fields unchanged
     */
    public ManagedServiceLaunch withManagementAuthenticator(ManagementRequestAuthenticator management) {
        return new ManagedServiceLaunch(domains, maximumDomains, authenticator, bindAddress, httpWorkers,
                httpQueueCapacity, resources, Optional.of(Objects.requireNonNull(management, "management")));
    }

    @Override
    public String toString() {
        return "ManagedServiceLaunch[redacted]";
    }
}
