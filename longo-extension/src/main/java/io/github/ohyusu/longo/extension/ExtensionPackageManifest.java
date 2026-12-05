package io.github.ohyusu.longo.extension;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Minimal open-package declaration kept outside Harness runtime semantics.
 *
 * <p>The manifest declares compatibility and named package faces. It does not
 * declare trust, granted permissions, activation order, or dependency
 * resolution. Those decisions remain Host-owned.</p>
 */
public record ExtensionPackageManifest(int schemaVersion, ExtensionDescriptor descriptor, String requiresAgentApi,
        Map<String, String> entrypoints) {
    /**
     * Current manifest schema understood by this release.
     */
    public static final int SCHEMA_VERSION = 1;

    /**
     * Validates one bounded package declaration.
     *
     * @param schemaVersion exact manifest schema, currently {@value #SCHEMA_VERSION}
     * @param descriptor stable logical package identity
     * @param requiresAgentApi Host-interpreted Agent API compatibility range
     * @param entrypoints named package faces; declaration never activates code
     */
    public ExtensionPackageManifest {
        if (schemaVersion != SCHEMA_VERSION) {
            throw new IllegalArgumentException("Unsupported Extension package manifest schema: " + schemaVersion);
        }
        descriptor = Objects.requireNonNull(descriptor, "descriptor");
        requiresAgentApi = ExtensionValues.requireText(requiresAgentApi, "requiresAgentApi", 128);
        Objects.requireNonNull(entrypoints, "entrypoints");
        if (entrypoints.isEmpty() || entrypoints.size() > 32) {
            throw new IllegalArgumentException("entrypoints must contain between 1 and 32 named faces");
        }
        TreeMap<String, String> validated = new TreeMap<>();
        entrypoints.forEach((kind, entrypoint) -> validated.put(ExtensionValues.requireEntrypointKind(kind),
                ExtensionValues.requireText(entrypoint, "entrypoint", 1_024)));
        entrypoints = Collections.unmodifiableMap(validated);
    }

    /**
     * Creates the common schema-v1 package with one trusted-native Harness
     * face. The Host still decides whether that face may run in-process.
     *
     * @param descriptor stable logical package identity
     * @param requiresAgentApi Agent API compatibility range
     * @param harnessEntrypoint Java Harness-face entrypoint class name
     * @return immutable schema-v1 manifest
     */
    public static ExtensionPackageManifest harness(ExtensionDescriptor descriptor, String requiresAgentApi,
            String harnessEntrypoint) {
        return new ExtensionPackageManifest(SCHEMA_VERSION, descriptor, requiresAgentApi,
                Map.of("harness", harnessEntrypoint));
    }
}
