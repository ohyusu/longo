package io.github.ohyusu.longo.durable.session;

import io.github.ohyusu.longo.durable.binding.DurableAgentBindingDigest;
import java.util.Optional;

/**
 * Trusted publication mapping from real manifest identity to the exact existing runtime binding.
 * @hidden
 */
@FunctionalInterface
public interface SessionReleaseCatalog {
    /**
     * Resolves an already validated publication; must not fetch code or perform external calls.
     *
     * @param releaseRef exact retained publication content reference
     * @return its exact installed runtime binding, or empty when that publication is unavailable
     */
    Optional<DurableAgentBindingDigest> resolve(String releaseRef);
}
