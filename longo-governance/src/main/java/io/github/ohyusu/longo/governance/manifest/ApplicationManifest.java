package io.github.ohyusu.longo.governance.manifest;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.validation.ApiValues;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Immutable set of executable Agent contracts admitted by one application release.
 */
public record ApplicationManifest(String application, String version, List<ManifestAgent> agents, Instant createdAt,
        String digest) {
    /**
     * Validates one immutable admission manifest.
     *
     * @param application application or distribution identity
     * @param version application release version
     * @param agents exact admitted Agent contracts
     * @param createdAt manifest creation time
     * @param digest canonical manifest digest
     */
    public ApplicationManifest {
        application = ApiValues.requireText(application, "application", 256);
        version = ApiValues.requireText(version, "version", 128);
        agents = List.copyOf(agents);
        if (agents.isEmpty()) {
            throw new IllegalArgumentException("agents must not be empty");
        }
        Set<String> identities = new HashSet<>();
        for (ManifestAgent agent : agents) {
            String identity = agent.agentId().value() + "@" + agent.version();
            if (!identities.add(identity)) {
                throw new IllegalArgumentException("Duplicate manifest agent: " + identity);
            }
        }
        createdAt = Objects.requireNonNull(createdAt, "createdAt");
        CanonicalDigests.requireSha256(digest, "digest");
        String expected = computeDigest(application, version, agents);
        if (!expected.equals(digest)) {
            throw new IllegalArgumentException("digest does not match ApplicationManifest content");
        }
    }

    /**
     * Creates a sorted, content-digested admission manifest.
     *
     * @param application application or distribution identity
     * @param version application release version
     * @param agents executable Agent definitions admitted by the release
     * @param createdAt manifest creation time
     * @return immutable canonical admission manifest
     */
    public static ApplicationManifest create(String application, String version, Collection<Agent> agents,
            Instant createdAt) {
        List<ManifestAgent> manifestAgents = agents
            .stream()
            .map(ManifestAgent::from)
            .sorted(Comparator
                .comparing((ManifestAgent agent) -> agent.agentId().value())
                .thenComparing(ManifestAgent::version))
            .toList();
        return new ApplicationManifest(application, version, manifestAgents, createdAt,
                computeDigest(application, version, manifestAgents));
    }

    /**
     * Returns the exact admitted contract, when present.
     *
     * @param id Agent identity
     * @param agentVersion Agent semantic version
     * @return matching admitted contract, or empty when not admitted
     */
    public Optional<ManifestAgent> findAgent(AgentId id, String agentVersion) {
        return agents
            .stream()
            .filter(agent -> agent.agentId().equals(id) && agent.version().equals(agentVersion))
            .findFirst();
    }

    private static String computeDigest(String application, String version, List<ManifestAgent> agents) {
        List<String> agentDigests = new ArrayList<>(agents.stream().map(ManifestAgent::contractDigest).toList());
        agentDigests.sort(String::compareTo);
        return CanonicalDigests.fields(Map.of("application", application, "version", version, "agents", agentDigests));
    }
}
