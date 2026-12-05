package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/**
 * Reference to a retained artifact and its content metadata. Structural validation does not establish current authority.
 * @hidden
 */
public record ArtifactReference(String artifactId, Blob content) {
    /**
     * Validates artifact identity and content metadata without fetching the artifact.
     *
     * @param artifactId opaque artifact identity within the execution definition
     * @param content digest, length and media type of the retained artifact bytes
     */
    public ArtifactReference {
        artifactId = WireScalars.opaqueRef(artifactId, "artifactId");
        content = Objects.requireNonNull(content, "content");
    }

    /**
     * Decodes canonical artifact metadata and validates its local invariants.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @return validated artifact metadata, without establishing current authority
     */
    public static ArtifactReference read(byte[] bytes) {
        return MaterialValues.read(bytes, null, ArtifactReference::from);
    }

    /**
     * Decodes canonical artifact metadata and optionally verifies the retained digest.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @param expectedDigest expected canonical digest reference, or null to omit digest comparison
     * @return validated artifact metadata matching the supplied digest when present
     */
    public static ArtifactReference read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, ArtifactReference::from);
    }

    static ArtifactReference from(RawJsonValue input) {
        var f = MaterialValues.object(input, Set.of("artifactId", "content"));
        return new ArtifactReference(MaterialValues.string(f.get("artifactId")), Blob.from(f.get("content")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("artifactId", artifactId, "content", content);
    }

    @Override
    public String toString() {
        return "ArtifactReference[redacted]";
    }
}
