package com.alibaba.compileflow.agent.governance;

import com.alibaba.compileflow.agent.api.Agent;
import com.alibaba.compileflow.agent.api.identity.AgentId;
import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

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

/** Immutable universe of agent contracts admitted by an application release. */
public record ApplicationManifest(
        String application,
        String version,
        Set<ReliabilityLevel> reliabilityLevels,
        List<ManifestAgent> agents,
        List<ManifestComponent> components,
        Instant createdAt,
        String digest) {

    public ApplicationManifest {
        application = AgentApiValues.requireText(
                application, "application", 256);
        version = AgentApiValues.requireText(version, "version", 128);
        reliabilityLevels = Set.copyOf(reliabilityLevels);
        if (reliabilityLevels.isEmpty()) {
            throw new IllegalArgumentException(
                    "reliabilityLevels must not be empty");
        }
        agents = List.copyOf(agents);
        if (agents.isEmpty()) {
            throw new IllegalArgumentException("agents must not be empty");
        }
        Set<String> identities = new HashSet<>();
        for (ManifestAgent agent : agents) {
            String identity = agent.agentId().value() + "@" + agent.version();
            if (!identities.add(identity)) {
                throw new IllegalArgumentException(
                        "Duplicate manifest agent: " + identity);
            }
        }
        components = List.copyOf(components);
        Set<String> componentIdentities = new HashSet<>();
        for (ManifestComponent component : components) {
            String identity = component.kind() + ":" + component.id()
                    + "@" + component.version();
            if (!componentIdentities.add(identity)) {
                throw new IllegalArgumentException(
                        "Duplicate manifest component: " + identity);
            }
        }
        createdAt = Objects.requireNonNull(createdAt, "createdAt");
        CanonicalDigests.requireSha256(digest, "digest");
        String expected = computeDigest(
                application, version, reliabilityLevels, agents, components);
        if (!expected.equals(digest)) {
            throw new IllegalArgumentException(
                    "digest does not match ApplicationManifest content");
        }
    }

    public static ApplicationManifest create(
            String application,
            String version,
            Set<ReliabilityLevel> reliabilityLevels,
            Collection<Agent> agents,
            Instant createdAt) {
        return create(
                application,
                version,
                reliabilityLevels,
                agents,
                List.of(),
                createdAt);
    }

    public static ApplicationManifest create(
            String application,
            String version,
            Set<ReliabilityLevel> reliabilityLevels,
            Collection<Agent> agents,
            Collection<ManifestComponent> components,
            Instant createdAt) {
        List<ManifestAgent> manifestAgents = agents.stream()
                .map(ManifestAgent::from)
                .sorted(Comparator
                        .comparing((ManifestAgent agent) ->
                                agent.agentId().value())
                .thenComparing(ManifestAgent::version))
                .toList();
        List<ManifestComponent> sortedComponents = components.stream()
                .sorted(Comparator
                        .comparing((ManifestComponent component) ->
                                component.kind().name())
                        .thenComparing(ManifestComponent::id)
                        .thenComparing(ManifestComponent::version))
                .toList();
        return new ApplicationManifest(
                application,
                version,
                reliabilityLevels,
                manifestAgents,
                sortedComponents,
                createdAt,
                computeDigest(
                        application,
                        version,
                        reliabilityLevels,
                        manifestAgents,
                        sortedComponents));
    }

    public Optional<ManifestAgent> findAgent(
            AgentId id, String agentVersion) {
        return agents.stream()
                .filter(agent -> agent.agentId().equals(id)
                        && agent.version().equals(agentVersion))
                .findFirst();
    }

    public Optional<ManifestComponent> findComponent(
            ManifestComponentKind kind, String id, String componentVersion) {
        return components.stream()
                .filter(component -> component.kind() == kind
                        && component.id().equals(id)
                        && component.version().equals(componentVersion))
                .findFirst();
    }

    private static String computeDigest(
            String application,
            String version,
            Set<ReliabilityLevel> levels,
            List<ManifestAgent> agents,
            List<ManifestComponent> components) {
        List<String> levelNames = new ArrayList<>(
                levels.stream().map(Enum::name).toList());
        levelNames.sort(String::compareTo);
        List<String> agentDigests = new ArrayList<>(
                agents.stream().map(ManifestAgent::contractDigest).toList());
        agentDigests.sort(String::compareTo);
        List<String> componentDigests = new ArrayList<>(components.stream()
                .map(ManifestComponent::contractDigest)
                .toList());
        componentDigests.sort(String::compareTo);
        return CanonicalDigests.fields(Map.of(
                "application", application,
                "version", version,
                "reliabilityLevels", levelNames,
                "agents", agentDigests,
                "components", componentDigests));
    }
}
