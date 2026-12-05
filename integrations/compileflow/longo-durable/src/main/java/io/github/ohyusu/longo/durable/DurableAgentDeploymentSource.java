package io.github.ohyusu.longo.durable;

import io.github.ohyusu.longo.durable.binding.DurableAgentBindingDigest;
import java.util.Optional;

/**
 * Resolves the exact historical semantic capabilities pinned by a run.
 *
 * <p>Implementations are application-owned, thread-safe capability lookups.
 * Resolution must not perform business work or create externally visible side
 * effects. A returned deployment is immutable and must match the requested
 * semantic digest; temporary absence is expressed with {@link Optional#empty()}.
 * </p>
 */
@FunctionalInterface
public interface DurableAgentDeploymentSource {
    /**
     * Resolves one exact retained deployment.
     *
     * @param binding exact semantic binding digest from durable state
     * @return the matching deployment when it is currently executable
     */
    Optional<DurableAgentDeployment> resolve(DurableAgentBindingDigest binding);
}
