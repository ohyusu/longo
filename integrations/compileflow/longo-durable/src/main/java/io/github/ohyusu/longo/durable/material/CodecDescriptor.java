package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/**
 * Immutable description of a codec schema and its reader, writer and artifact dependencies. Structural validation does not establish current authority.
 * @hidden
 */
public record CodecDescriptor(String schemaId, long schemaRevision, Encoding encoding, Blob schemaContent, ImplementationDescriptor reader,
        ImplementationDescriptor writer, List<String> dependencyArtifactIds) {
    /**
     * Wire encoding declared by this codec.
     */
    public enum Encoding {
        /** JSON Canonicalization Scheme text encoded as UTF-8. */
        JCS_UTF8,
        /** Byte identity is retained without JSON canonicalization. */
        EXACT_BYTES
    }

    /**
     * Validates the codec's schema and implementation identities and retains an immutable dependency list.
     *
     * @param schemaId schema identity interpreted by this codec
     * @param schemaRevision positive schema revision
     * @param encoding required content encoding
     * @param schemaContent digest, length and media type of the schema bytes
     * @param reader implementation that reads this schema
     * @param writer implementation that writes this schema
     * @param dependencyArtifactIds unique artifact identities required by the codec
     */
    public CodecDescriptor {
        schemaId = MaterialValues.text(schemaId, 1, 256, "schemaId");
        schemaRevision = WireScalars.positiveCount(schemaRevision, "schemaRevision");
        encoding = Objects.requireNonNull(encoding, "encoding");
        schemaContent = Objects.requireNonNull(schemaContent, "schemaContent");
        reader = Objects.requireNonNull(reader, "reader");
        writer = Objects.requireNonNull(writer, "writer");
        dependencyArtifactIds = MaterialValues.list(dependencyArtifactIds, 0, 512, true, item -> WireScalars.opaqueRef(item,
                "item"));
    }

    /**
     * Decodes canonical codec metadata; noncanonical encodings are rejected.
     *
     * @param bytes exact canonical JSON bytes
     * @return validated schema, implementation and dependency references without loading code
     */
    public static CodecDescriptor read(byte[] bytes) {
        return MaterialValues.read(bytes, null, CodecDescriptor::from);
    }

    /**
     * Decodes canonical codec metadata and optionally verifies its digest.
     *
     * @param bytes exact canonical JSON bytes
     * @param expectedDigest expected canonical digest reference, or null to omit comparison
     * @return validated schema, implementation and dependency references without loading code
     */
    public static CodecDescriptor read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, CodecDescriptor::from);
    }

    static CodecDescriptor from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("schemaId", "schemaRevision", "encoding", "schemaContent", "reader", "writer",
                        "dependencyArtifactIds"));
        return new CodecDescriptor(MaterialValues.string(f.get("schemaId")),
                WireScalars.parsePositiveCount(MaterialValues.string(f.get("schemaRevision")), "schemaRevision"),
                MaterialValues.enumeration(f.get("encoding"), Encoding.class), Blob.from(f.get("schemaContent")),
                ImplementationDescriptor.from(f.get("reader")), ImplementationDescriptor.from(f.get("writer")),
                MaterialValues.array(f.get("dependencyArtifactIds"), true, item -> MaterialValues.string(item)));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("schemaId", schemaId, "schemaRevision", schemaRevision, "encoding", encoding,
                "schemaContent", schemaContent, "reader", reader, "writer", writer, "dependencyArtifactIds",
                dependencyArtifactIds);
    }

    @Override
    public String toString() {
        return "CodecDescriptor[redacted]";
    }
}
