package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record Blob(String digest, long byteLength, String mediaType) {
    public Blob {
        digest = WireScalars.digest(digest, "digest");
        byteLength = WireScalars.wideUInt(byteLength, "byteLength");
        mediaType = MaterialValues.text(mediaType, 1, 128, "mediaType");
    }

    /**
     * Decodes canonical blob metadata without fetching the referenced payload.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @return validated payload digest, byte length and media type
     */
    public static Blob read(byte[] bytes) {
        return MaterialValues.read(bytes, null, Blob::from);
    }

    /**
     * Decodes canonical blob metadata and optionally verifies the metadata's digest.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @param expectedDigest expected metadata digest reference, or null to omit comparison
     * @return validated metadata matching the supplied digest when present; payload bytes are not fetched
     */
    public static Blob read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, Blob::from);
    }

    static Blob from(RawJsonValue input) {
        var f = MaterialValues.object(input, Set.of("digest", "byteLength", "mediaType"));
        return new Blob(MaterialValues.string(f.get("digest")),
                WireScalars.parseWideUInt(MaterialValues.string(f.get("byteLength")), "byteLength"),
                MaterialValues.string(f.get("mediaType")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("digest", digest, "byteLength", byteLength, "mediaType", mediaType);
    }

    @Override
    public String toString() {
        return "Blob[redacted]";
    }
}
