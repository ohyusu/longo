package io.github.ohyusu.longo.service;

import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentDeploymentSource;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingDigest;
import io.github.ohyusu.longo.durable.session.SessionReleaseCatalog;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable trusted publication catalog; resolving never loads code, contacts a registry or creates resources. @hidden
 */
public final class ManagedReleaseCatalog implements SessionReleaseCatalog, DurableAgentDeploymentSource {
    private final Map<String, PublishedRelease> releases;
    private final Map<DurableAgentBindingDigest, DurableAgentDeployment> deployments;

    private ManagedReleaseCatalog(List<PublishedRelease> publications) {
        Map<String, PublishedRelease> byRelease = new LinkedHashMap<>();
        Map<DurableAgentBindingDigest, DurableAgentDeployment> byBinding = new LinkedHashMap<>();
        for (PublishedRelease release : Objects.requireNonNull(publications, "publications")) {
            if (byRelease.size() >= 1024) {
                throw new IllegalArgumentException("Publication capacity exceeded");
            }
            Objects.requireNonNull(release, "release");
            if (byRelease.putIfAbsent(release.releaseRef(), release) != null) {
                throw new IllegalArgumentException("Duplicate publication");
            }
            DurableAgentDeployment prior = byBinding.putIfAbsent(release.binding(), release.deployment());
            if (prior != null && prior != release.deployment()) {
                throw new IllegalArgumentException("Conflicting runtime registration");
            }
        }
        if (byRelease.isEmpty()) {
            throw new IllegalArgumentException("At least one publication is required");
        }
        releases = Map.copyOf(byRelease);
        deployments = Map.copyOf(byBinding);
    }

    /**
     * @param publications verified exact publications @return fixed immutable catalog
     */
    public static ManagedReleaseCatalog of(List<PublishedRelease> publications) {
        return new ManagedReleaseCatalog(publications);
    }

    @Override
    public Optional<DurableAgentBindingDigest> resolve(String releaseRef) {
        PublishedRelease release = releases.get(Objects.requireNonNull(releaseRef, "releaseRef"));
        return release == null ? Optional.empty() : Optional.of(release.binding());
    }

    @Override
    public Optional<DurableAgentDeployment> resolve(DurableAgentBindingDigest binding) {
        return Optional.ofNullable(deployments.get(Objects.requireNonNull(binding, "binding")));
    }

    @Override
    public String toString() {
        return "ManagedReleaseCatalog[redacted]";
    }
}
