package io.github.ohyusu.longo.skill;

import org.snakeyaml.engine.v2.api.Load;
import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.schema.JsonSchema;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Safe loader for the open Agent Skills {@code SKILL.md} format.
 *
 * <p>This loader validates and identifies declarative package content. It does
 * not execute package resources, create Tools from scripts, or admit an
 * evolution candidate into a Runtime Generation.</p>
 */
public final class SkillLoader {
    private final SkillLoaderOptions options;

    /**
     * Creates a loader with conservative package limits.
     */
    public SkillLoader() {
        this(SkillLoaderOptions.defaults());
    }

    /**
     * @param options explicit limits for untrusted package content
     */
    public SkillLoader(SkillLoaderOptions options) {
        this.options = Objects.requireNonNull(options, "options");
    }

    /**
     * Loads and content-hashes one regular, non-symlink skill package.
     *
     * @param skillRoot directory whose name must match SKILL.md metadata
     * @return validated immutable skill package
     * @throws SkillLoadException when content, shape or resource limits fail
     */
    public AgentSkill load(Path skillRoot) {
        Objects.requireNonNull(skillRoot, "skillRoot");
        try {
            if (Files.isSymbolicLink(skillRoot)) {
                throw new SkillLoadException("skill.symlink-rejected", "Skill root must not be a symbolic link");
            }
            Path root = skillRoot.toRealPath();
            if (!Files.isDirectory(root)) {
                throw new SkillLoadException("skill.root-not-directory", "Skill root is not a directory: " + root);
            }
            Path skillFile = root.resolve("SKILL.md");
            if (!Files.isRegularFile(skillFile, LinkOption.NOFOLLOW_LINKS)) {
                throw new SkillLoadException("skill.file-missing", "Skill package requires a regular SKILL.md file");
            }
            byte[] skillBytes = readSkillFile(skillFile);
            String source = decodeUtf8(skillBytes);
            ParsedDocument document = parseDocument(source);
            Map<String, Object> frontmatter = parseFrontmatter(document.frontmatter());
            String name = requiredString(frontmatter, "name");
            String directoryName = root.getFileName().toString();
            if (!name.equals(directoryName)) {
                throw new SkillLoadException("skill.name-directory-mismatch",
                        "Skill name must match its parent directory name");
            }
            String description = requiredString(frontmatter, "description");
            Optional<String> license = optionalString(frontmatter, "license");
            Optional<String> compatibility = optionalString(frontmatter, "compatibility");
            Map<String, String> metadata = stringMap(frontmatter.get("metadata"), "metadata");
            List<String> allowedTools = allowedTools(frontmatter.get("allowed-tools"));
            String digest = SkillDigests.packageDigest(root, options);
            String confirmedDigest = SkillDigests.packageDigest(root, options);
            if (!digest.equals(confirmedDigest) || !Arrays.equals(skillBytes, readSkillFile(skillFile))) {
                throw new SkillLoadException("skill.package-changed", "Skill package changed while it was being loaded");
            }
            String version = metadata.getOrDefault("version", "sha256-" + digest.substring(0, 16));
            return new AgentSkill(name, description, version, license, compatibility, metadata, allowedTools,
                    document.body(), root, digest);
        } catch (IOException io) {
            throw new SkillLoadException("skill.read-failed", "Could not read skill package: " + skillRoot, io);
        } catch (IllegalArgumentException invalid) {
            throw new SkillLoadException("skill.invalid", "Invalid skill package: " + invalid.getMessage(), invalid);
        }
    }

    // The snapshot codec reuses the same syntax reader, without creating a fake filesystem root.
    SkillSnapshot.Revision snapshotRevision(byte[] skillBytes, String digest) {
        if (skillBytes.length > options.maxSkillFileBytes()) throw new IllegalArgumentException("Snapshot SKILL.md byte limit");
        ParsedDocument document = parseDocument(decodeUtf8(skillBytes));
        Map<String, Object> fields = parseFrontmatter(document.frontmatter());
        Map<String,String> metadata = stringMap(fields.get("metadata"), "metadata");
        AgentSkill.Declaration declaration = new AgentSkill.Declaration(requiredString(fields, "name"),
                requiredString(fields, "description"),
                metadata.getOrDefault("version", "sha256-" + digest.substring(0, 16)),
                optionalString(fields, "license"), optionalString(fields, "compatibility"), metadata,
                allowedTools(fields.get("allowed-tools")), document.body());
        if (!declaration.name().equals(requiredString(fields, "name"))) {
            throw new IllegalArgumentException("Snapshot name must match the portable package directory exactly");
        }
        return new SkillSnapshot.Revision(declaration.name(), declaration.version(), digest);
    }

    private byte[] readSkillFile(Path skillFile) throws IOException {
        try (InputStream input = Files.newInputStream(skillFile, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(options.maxSkillFileBytes() + 1);
            if (bytes.length > options.maxSkillFileBytes()) {
                throw new SkillLoadException("skill.file-too-large", "SKILL.md exceeds the configured byte limit");
            }
            return bytes;
        }
    }

    private Map<String, Object> parseFrontmatter(String yaml) {
        try {
            LoadSettings settings = LoadSettings
                .builder()
                .setLabel("Agent Skill frontmatter")
                .setAllowDuplicateKeys(false)
                .setAllowRecursiveKeys(false)
                .setAllowNonScalarKeys(false)
                .setMaxAliasesForCollections(0)
                .setCodePointLimit(options.maxSkillFileBytes())
                .setSchema(new JsonSchema())
                .build();
            Object loaded = new Load(settings).loadFromString(yaml);
            if (!(loaded instanceof Map<?, ?> values)) {
                throw new SkillLoadException("skill.frontmatter-not-map", "SKILL.md frontmatter must be a YAML mapping");
            }
            Map<String, Object> result = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : values.entrySet()) {
                if (!(entry.getKey() instanceof String key)) {
                    throw new SkillLoadException("skill.frontmatter-key-invalid", "Frontmatter keys must be strings");
                }
                result.put(key, entry.getValue());
            }
            return Map.copyOf(result);
        } catch (SkillLoadException known) {
            throw known;
        } catch (RuntimeException yamlFailure) {
            throw new SkillLoadException("skill.frontmatter-invalid", "Could not parse SKILL.md frontmatter",
                    yamlFailure);
        }
    }

    private static ParsedDocument parseDocument(String input) {
        String normalized = input.replace("\r\n", "\n").replace('\r', '\n');
        if (!normalized.startsWith("---\n")) {
            throw new SkillLoadException("skill.frontmatter-missing", "SKILL.md must start with YAML frontmatter");
        }
        int end = normalized.indexOf("\n---\n", 4);
        if (end < 0) {
            throw new SkillLoadException("skill.frontmatter-unclosed", "SKILL.md frontmatter has no closing delimiter");
        }
        String frontmatter = normalized.substring(4, end);
        String body = normalized.substring(end + 5);
        if (body.isBlank()) {
            throw new SkillLoadException("skill.instructions-missing", "SKILL.md must contain instruction body content");
        }
        return new ParsedDocument(frontmatter, body);
    }

    private static String requiredString(Map<String, Object> values, String key) {
        return optionalString(values, key)
            .orElseThrow(() -> new SkillLoadException("skill.field-required",
                    "Required frontmatter field is missing: " + key));
    }

    private static Optional<String> optionalString(Map<String, Object> values, String key) {
        Object value = values.get(key);
        if (value == null) {
            return Optional.empty();
        }
        if (!(value instanceof String text)) {
            throw new SkillLoadException("skill.field-type-invalid", "Frontmatter field must be a string: " + key);
        }
        return Optional.of(text);
    }

    private static Map<String, String> stringMap(Object value, String key) {
        if (value == null) {
            return Map.of();
        }
        if (!(value instanceof Map<?, ?> values)) {
            throw new SkillLoadException("skill.field-type-invalid", "Frontmatter field must be a mapping: " + key);
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : values.entrySet()) {
            if (!(entry.getKey() instanceof String mapKey) || !(entry.getValue() instanceof String mapValue)) {
                throw new SkillLoadException("skill.metadata-type-invalid",
                        "Skill metadata keys and values must be strings");
            }
            result.put(mapKey, mapValue);
        }
        return Map.copyOf(result);
    }

    private static List<String> allowedTools(Object value) {
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof String text)) {
            throw new SkillLoadException("skill.field-type-invalid", "allowed-tools must be a space-separated string");
        }
        List<String> tools = new ArrayList<>();
        for (String token : text.trim().split("\\s+")) {
            if (!token.isBlank()) {
                if (token.length() > 256) {
                    throw new SkillLoadException("skill.allowed-tool-too-long",
                            "allowed-tools contains an oversized token");
                }
                tools.add(token);
            }
        }
        return List.copyOf(tools);
    }

    private static String decodeUtf8(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
        } catch (CharacterCodingException invalidUtf8) {
            throw new SkillLoadException("skill.invalid-utf8", "SKILL.md must be valid UTF-8", invalidUtf8);
        }
    }

    private record ParsedDocument(String frontmatter, String body) {}
}
