package io.github.ohyusu.longo.extension;

import java.util.Objects;

/**
 * Host-resolved artifact evidence kept separate from author declarations.
 *
 * @param manifest exact package declaration found in the artifact
 * @param artifactDigest host-computed lowercase SHA-256 of immutable bytes
 * @param source host-resolved Maven coordinate, local artifact, or source URI
 */
public record ResolvedExtensionArtifact(ExtensionPackageManifest manifest, String artifactDigest, String source) {
    /**
     * Validates immutable Host evidence without assigning trust.
     *
     * @param manifest exact package declaration in the artifact
     * @param artifactDigest Host-computed artifact SHA-256
     * @param source Host-resolved artifact source
     */
    public ResolvedExtensionArtifact {
        manifest = Objects.requireNonNull(manifest, "manifest");
        artifactDigest = ExtensionValues.requireSha256(artifactDigest, "artifactDigest");
        source = ExtensionValues.requireText(source, "source", 2_048);
    }

    /**
     * @return logical identity declared by the resolved package manifest
     */
    public ExtensionDescriptor descriptor() {
        return manifest.descriptor();
    }
}
