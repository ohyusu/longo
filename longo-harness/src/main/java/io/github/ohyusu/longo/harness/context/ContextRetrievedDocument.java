package io.github.ohyusu.longo.harness.context;

import java.nio.charset.StandardCharsets;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Immutable source revision, with plain text kept as data and independently checked by its binding. */
public record ContextRetrievedDocument(String id, String revision, String text, Optional<Instant> expiresAt) {
    /**
     * Validates an immutable source revision; plain text remains data subject to binding authorization.
     *
     * @param id opaque source document identity
     * @param revision opaque exact source revision
     * @param text nonblank text bounded to 262144 UTF-16 code units and 262144 UTF-8 bytes
     * @param expiresAt optional microsecond-aligned source expiry
     * @throws IllegalArgumentException if an identity, timestamp, or text bound is invalid
     */
    public ContextRetrievedDocument {
        id = WireScalars.opaqueRef(id, "documentId");
        revision = WireScalars.opaqueRef(revision, "documentRevision");
        Objects.requireNonNull(text, "text");
        expiresAt = Objects.requireNonNull(expiresAt, "expiresAt");
        expiresAt.ifPresent(WireScalars::microInstant);
        if (text.length() > 262_144 || text.isBlank()
                || text.getBytes(StandardCharsets.UTF_8).length > 262_144)
            throw new IllegalArgumentException("Context document text bound");
    }

    /**
     * Computes the exact material identity including the source revision, text, and optional expiry.
     *
     * @return the canonical document material digest
     */
    public String materialRef() { return InternalMaterialCodec.encode(fields(), 1_048_576).digest(); }

    Map<String, Object> fields() {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("schema", "cfa.context-document/1");
        fields.put("id", id);
        fields.put("revision", revision);
        fields.put("text", text);
        expiresAt.ifPresent(value -> fields.put("expiresAt", WireScalars.microInstant(value)));
        return Map.copyOf(fields);
    }

    @Override public String toString() { return "ContextRetrievedDocument[redacted]"; }
}
