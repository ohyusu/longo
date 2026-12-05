package io.github.ohyusu.longo.skill;

import io.github.ohyusu.longo.api.validation.ApiValues;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable, validated Agent Skills package metadata and instructions.
 *
 * <p>A Skill is a declarative artifact. Regular resource or script files are
 * covered by {@link #packageDigest()} but gain no execution authority merely
 * by being present in the package.</p>
 */
public record AgentSkill(String name, String description, String version, Optional<String> license,
        Optional<String> compatibility, Map<String, String> metadata, List<String> allowedTools, String instructions,
        Path root, String packageDigest) {
    private static final String NAME_PATTERN = "[a-z0-9]+(?:-[a-z0-9]+)*";

    /**
     * Validates declared metadata, resource limits and immutable package identity.
     *
     * @param name lowercase package and extension identity
     * @param description bounded catalog description
     * @param version declared version or content-derived version
     * @param license optional declared license
     * @param compatibility optional host compatibility statement
     * @param metadata bounded package metadata
     * @param allowedTools declarative tool allow-list from the package
     * @param instructions untrusted instruction body
     * @param root normalized package root
     * @param packageDigest lowercase SHA-256 digest of package contents
     */
    public AgentSkill {
        Declaration declaration = new Declaration(name, description, version, license, compatibility,
                metadata, allowedTools, instructions);
        name = declaration.name();
        description = declaration.description();
        version = declaration.version();
        license = declaration.license();
        compatibility = declaration.compatibility();
        metadata = declaration.metadata();
        allowedTools = declaration.allowedTools();
        instructions = declaration.instructions();
        root = Objects.requireNonNull(root, "root").toAbsolutePath().normalize();
        packageDigest = Objects.requireNonNull(packageDigest, "packageDigest");
        if (!packageDigest.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("packageDigest must be lowercase SHA-256");
        }
    }

    /** Shared pure declaration validation, without inventing a filesystem root for retained bytes. */
    record Declaration(String name, String description, String version, Optional<String> license,
            Optional<String> compatibility, Map<String, String> metadata, List<String> allowedTools,
            String instructions) {
        Declaration {
            name = ApiValues.requireText(name, "name", 64);
            if (!name.matches(NAME_PATTERN)) {
                throw new IllegalArgumentException("name must contain lowercase letters, numbers, and single hyphens only");
            }
            description = requireDisplayText(description, "description", 1_024);
            version = requireDisplayText(version, "version", 128);
            license = normalizeDisplayText(license, "license", 512);
            compatibility = normalizeDisplayText(compatibility, "compatibility", 500);
            metadata = ApiValues.immutableStringMap(metadata, "metadata");
            allowedTools = ApiValues.immutableList(allowedTools, "allowedTools");
            if (allowedTools.size() > 256) {
                throw new IllegalArgumentException("allowedTools must not exceed 256 entries");
            }
            allowedTools = allowedTools
                .stream()
                .map(value -> requireDisplayText(value, "allowedTool", 256))
                .toList();
            instructions = ApiValues.requireContent(instructions, "instructions", 1_048_576);
            if (instructions.isBlank()) {
                throw new IllegalArgumentException("Skill instructions must not be blank");
            }
        }
    }

    /**
     * @return stable Skill identity
     */
    public String id() {
        return name;
    }

    /**
     * @return package digest as immutable artifact evidence
     */
    public Optional<String> artifactDigest() {
        return Optional.of(packageDigest);
    }

    @Override
    public String toString() {
        return "AgentSkill[name=" + name + ", version=" + version + ", license=" + license.isPresent()
                + ", compatibility=" + compatibility.isPresent() + ", metadataEntries=" + metadata.size()
                + ", allowedTools=" + allowedTools.size() + ", instructionChars=" + instructions.length()
                + ", packageDigest=" + packageDigest + ']';
    }

    private static Optional<String> normalizeDisplayText(Optional<String> value, String name, int maxLength) {
        Objects.requireNonNull(value, name);
        return value.map(text -> requireDisplayText(text, name, maxLength));
    }

    private static String requireDisplayText(String value, String name, int maxLength) {
        String normalized = ApiValues.requireText(value, name, maxLength);
        if (normalized
            .codePoints()
            .anyMatch(codePoint -> (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE)
                    || Character.isISOControl(codePoint) || Character.getType(codePoint) == Character.FORMAT
                    || Character.getType(codePoint) == Character.LINE_SEPARATOR
                    || Character.getType(codePoint) == Character.PARAGRAPH_SEPARATOR)) {
            throw new IllegalArgumentException(name + " must be display-safe single-line text");
        }
        return normalized;
    }
}
