package com.alibaba.compileflow.agent.skills;

import com.alibaba.compileflow.agent.api.extension.ExtensionTrust;
import com.alibaba.compileflow.agent.api.extension.RuntimeExtension;
import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Immutable, validated Agent Skills package metadata and instructions. */
public record AgentSkill(
        String name,
        String description,
        String version,
        Optional<String> license,
        Optional<String> compatibility,
        Map<String, String> metadata,
        List<String> allowedTools,
        String instructions,
        Path root,
        String packageDigest) implements RuntimeExtension {

    private static final String NAME_PATTERN = "[a-z0-9]+(?:-[a-z0-9]+)*";

    public AgentSkill {
        name = AgentApiValues.requireText(name, "name", 64);
        if (!name.matches(NAME_PATTERN)) {
            throw new IllegalArgumentException(
                    "name must contain lowercase letters, numbers, and single hyphens only");
        }
        description = AgentApiValues.requireText(
                description, "description", 1_024);
        version = AgentApiValues.requireText(version, "version", 128);
        license = normalize(license, "license", 512);
        compatibility = normalize(
                compatibility, "compatibility", 500);
        metadata = AgentApiValues.immutableStringMap(metadata, "metadata");
        allowedTools = AgentApiValues.immutableList(
                allowedTools, "allowedTools");
        if (allowedTools.size() > 256) {
            throw new IllegalArgumentException(
                    "allowedTools must not exceed 256 entries");
        }
        allowedTools = allowedTools.stream()
                .map(value -> AgentApiValues.requireText(
                        value, "allowedTool", 256))
                .toList();
        instructions = AgentApiValues.requireContent(
                instructions, "instructions", 1_048_576);
        if (instructions.isBlank()) {
            throw new IllegalArgumentException(
                    "Skill instructions must not be blank");
        }
        root = Objects.requireNonNull(root, "root").toAbsolutePath().normalize();
        packageDigest = Objects.requireNonNull(
                packageDigest, "packageDigest");
        if (!packageDigest.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException(
                    "packageDigest must be lowercase SHA-256");
        }
    }

    @Override
    public String id() {
        return name;
    }

    @Override
    public Optional<String> artifactDigest() {
        return Optional.of(packageDigest);
    }

    @Override
    public Optional<String> origin() {
        return Optional.of(root.toUri().toString());
    }

    @Override
    public Optional<String> publisher() {
        return Optional.ofNullable(metadata.get("author"));
    }

    @Override
    public ExtensionTrust trust() {
        return ExtensionTrust.DECLARATIVE_CONTENT;
    }

    private static Optional<String> normalize(
            Optional<String> value, String name, int maxLength) {
        Objects.requireNonNull(value, name);
        return value.map(text ->
                AgentApiValues.requireText(text, name, maxLength));
    }
}
