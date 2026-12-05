package io.github.ohyusu.longo.service;

import java.nio.file.Path;

/**
 * Trusted classpath-only host assembly used by the named process entry point.
 * This is an unstable first-party launch seam, not a request-level or remotely loadable plugin API.
 * @hidden
 */
@FunctionalInterface
public interface ManagedServiceBootstrap {
    /**
     * Opens host resources and creates fixed domain/authentication configuration.
     * The provider must clean up its resources if this method fails before returning.
     * @param configuration exact local host configuration path
     * @return prepared launch with explicit ownership cleanup
     */
    ManagedServiceLaunch create(Path configuration);
}
