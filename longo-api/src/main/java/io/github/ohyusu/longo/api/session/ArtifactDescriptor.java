package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;

/**
 * Exact metadata describing an output artifact and its controlled locator.
 *
 * <p>This unstable first-party value validates structure only. Its content
 * digest and length describe the artifact bytes, not the descriptor material.
 * Construction does not fetch those bytes, verify their identity, authenticate
 * the locator or grant disclosure or execution permission.</p>
 */
public final class ArtifactDescriptor {
    private final String artifactId;
    private final String mediaType;
    private final long byteLength;
    private final String contentDigest;
    private final ResourceDescriptor.Reference locator;

    private ArtifactDescriptor(String artifactId, String mediaType, long byteLength, String contentDigest,
            ResourceDescriptor.Reference locator) {
        this.artifactId = WireScalars.opaqueRef(artifactId, "artifactId");
        this.mediaType = WireScalars.mediaType(mediaType);
        this.byteLength = WireScalars.wideUInt(byteLength, "byteLength");
        this.contentDigest = WireScalars.digest(contentDigest, "contentDigest");
        this.locator = Objects.requireNonNull(locator, "locator");
        WireScalars.mediaType(locator.mediaType());
        WireScalars.uri(locator.uri());
        locator.name().ifPresent(WireScalars::displayName);
        locator.expiresAt().ifPresent(WireScalars::microInstant);
        if (!mediaType.equals(locator.mediaType())) {
            throw new IllegalArgumentException("Artifact and locator media types must match");
        }
    }

    /**
     * Creates exact artifact metadata without resolving the locator.
     *
     * @param artifactId exact opaque artifact identity
     * @param mediaType canonical media type of the artifact bytes
     * @param byteLength exact artifact byte length, possibly zero
     * @param contentDigest exact digest of the artifact bytes
     * @param locator controlled reference with the same media type
     * @return immutable structural descriptor
     */
    public static ArtifactDescriptor of(String artifactId, String mediaType, long byteLength, String contentDigest,
            ResourceDescriptor.Reference locator) {
        return new ArtifactDescriptor(artifactId, mediaType, byteLength, contentDigest, locator);
    }

    /**
     * Returns the exact opaque artifact identity.
     *
     * @return the exact opaque artifact identity
     */
    public String artifactId() {
        return artifactId;
    }

    /**
     * Returns the media type of the artifact bytes.
     *
     * @return the media type of the artifact bytes
     */
    public String mediaType() {
        return mediaType;
    }

    /**
     * Returns the exact artifact byte length, not descriptor material length.
     *
     * @return the exact artifact byte length, not descriptor material length
     */
    public long byteLength() {
        return byteLength;
    }

    /**
     * Returns the exact artifact digest, not descriptor material digest.
     *
     * @return the exact artifact digest, not descriptor material digest
     */
    public String contentDigest() {
        return contentDigest;
    }

    /**
     * Returns the immutable locator; possession does not authorize access.
     *
     * @return the immutable locator; possession does not authorize access
     */
    public ResourceDescriptor.Reference locator() {
        return locator;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof ArtifactDescriptor that && artifactId.equals(that.artifactId)
                && mediaType.equals(that.mediaType) && byteLength == that.byteLength
                && contentDigest.equals(that.contentDigest) && locator.equals(that.locator);
    }

    @Override
    public int hashCode() {
        return Objects.hash(artifactId, mediaType, byteLength, contentDigest, locator);
    }

    @Override
    public String toString() {
        return "ArtifactDescriptor[redacted]";
    }
}
