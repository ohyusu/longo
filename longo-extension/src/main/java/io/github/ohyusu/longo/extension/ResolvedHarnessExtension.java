package io.github.ohyusu.longo.extension;

import java.util.Objects;

/**
 * Exact Harness face paired with Host-resolved immutable artifact facts.
 */
public record ResolvedHarnessExtension(HarnessExtension extension, ResolvedExtensionArtifact artifact) {
    /**
     * Rejects a package whose declaration differs from resolved evidence.
     *
     * @param extension immutable typed Harness face
     * @param artifact Host-resolved artifact evidence
     */
    public ResolvedHarnessExtension {
        extension = Objects.requireNonNull(extension, "extension");
        artifact = Objects.requireNonNull(artifact, "artifact");
        if (!artifact.descriptor().equals(extension.descriptor())) {
            throw new IllegalArgumentException("Extension descriptor does not match resolved artifact");
        }
        if (!artifact.manifest().entrypoints().containsKey("harness")) {
            throw new IllegalArgumentException("Resolved artifact does not declare a Harness entrypoint");
        }
    }
}
