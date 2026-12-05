package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record SchemaContent(String schemaId, long schemaRevision, String codecId, Blob content) {
    /**
     * Associates content metadata with its exact schema revision and codec; payload bytes are resolved separately.
     *
     * @param schemaId identity of the schema interpreting the referenced content
     * @param schemaRevision positive revision of that schema
     * @param codecId identity of the codec for the referenced content
     * @param content immutable metadata for the schema-coded payload, including its digest and byte length
     */
    public SchemaContent {
        schemaId = MaterialValues.text(schemaId, 1, 256, "schemaId");
        schemaRevision = WireScalars.positiveCount(schemaRevision, "schemaRevision");
        codecId = WireScalars.opaqueRef(codecId, "codecId");
        content = Objects.requireNonNull(content, "content");
    }

    /**
     * Reads canonical schema-qualified content metadata bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the schema-qualified content metadata
     * @return the immutable schema-qualified content metadata after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static SchemaContent read(byte[] bytes) {
        return MaterialValues.read(bytes, null, SchemaContent::from);
    }

    /**
     * Reads and optionally checks the digest of canonical schema-qualified content metadata bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the schema-qualified content metadata
     * @param expectedDigest optional digest of this canonical descriptor, not the referenced payload; null omits this check
     * @return the immutable schema-qualified content metadata after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static SchemaContent read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, SchemaContent::from);
    }

    static SchemaContent from(RawJsonValue input) {
        var f = MaterialValues.object(input, Set.of("schemaId", "schemaRevision", "codecId", "content"));
        return new SchemaContent(MaterialValues.string(f.get("schemaId")),
                WireScalars.parsePositiveCount(MaterialValues.string(f.get("schemaRevision")), "schemaRevision"),
                MaterialValues.string(f.get("codecId")), Blob.from(f.get("content")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("schemaId", schemaId, "schemaRevision", schemaRevision, "codecId", codecId,
                "content", content);
    }

    @Override
    public String toString() {
        return "SchemaContent[redacted]";
    }
}
