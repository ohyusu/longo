package io.github.ohyusu.longo.service;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;

/**
 * Exact trusted tenant/application routing key. It is not an authentication token. @hidden
 */
public final class DomainKey {
    private final String tenant;
    private final String application;

    private DomainKey(String tenant, String application) {
        this.tenant = WireScalars.opaqueRef(tenant, "tenant");
        this.application = WireScalars.opaqueRef(application, "application");
    }

    /**
     * Creates an exact, non-normalized routing identity.
     * @param tenant registered tenant
     * @param application registered application
     * @return immutable complete routing key
     */
    public static DomainKey of(String tenant, String application) {
        return new DomainKey(tenant, application);
    }

    /**
     * @return exact registered tenant
     */
    public String tenant() {
        return tenant;
    }

    /**
     * @return exact registered application
     */
    public String application() {
        return application;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof DomainKey key && tenant.equals(key.tenant) && application.equals(key.application);
    }

    @Override
    public int hashCode() {
        return Objects.hash(tenant, application);
    }

    @Override
    public String toString() {
        return "DomainKey[redacted]";
    }
}
