package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.*;

/**
 * Direct retained dependency. SOURCE_EVIDENCE must be resolved by its original authority codec, never skipped.
 * @hidden
 */
public record MaterialReference(String digest, Kind kind, String role, Optional<String> expectedSchema) {
    /**
     * Resolution category for a direct retained dependency.
     */
    public enum Kind {
        /** Canonical material decoded against an explicitly required schema. */
        TYPED_MATERIAL,
        /** Exact content bytes identified by their digest. */
        EXACT_BLOB,
        /** Original evidence requiring its authority's own codec. */
        SOURCE_EVIDENCE,
        /** Digest identifying the execution runtime distribution. */
        RUNTIME_DISTRIBUTION
    }

    /**
     * Validates a direct dependency reference without resolving or authenticating its content.
     *
     * @param digest exact dependency content digest
     * @param kind required resolution category
     * @param role opaque role of the dependency in its enclosing material
     * @param expectedSchema required schema for typed material; optional for other categories
     */
    public MaterialReference {
        digest = WireScalars.digest(digest, "digest");
        Objects.requireNonNull(kind);
        role = WireScalars.opaqueRef(role, "role");
        Objects.requireNonNull(expectedSchema);
        expectedSchema.ifPresent(v -> MaterialValues.text(v, 1, 256, "schema"));
        if (kind == Kind.TYPED_MATERIAL && expectedSchema.isEmpty()) {
            throw MaterialValues.invalid("typed reference schema");
        }
    }
}
