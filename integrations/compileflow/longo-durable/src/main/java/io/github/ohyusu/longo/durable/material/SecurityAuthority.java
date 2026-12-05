package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record SecurityAuthority(String authorityId, String realmId) {
    /**
     * Names the security authority and its actor realm without asserting any current permission.
     *
     * @param authorityId identity of the security authority
     * @param realmId actor realm interpreted by that authority
     */
    public SecurityAuthority {
        authorityId = WireScalars.opaqueRef(authorityId, "authorityId");
        realmId = WireScalars.opaqueRef(realmId, "realmId");
    }

    /**
     * Reads canonical security authority identity bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the security authority identity
     * @return the immutable security authority identity after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static SecurityAuthority read(byte[] bytes) {
        return MaterialValues.read(bytes, null, SecurityAuthority::from);
    }

    /**
     * Reads and optionally checks the digest of canonical security authority identity bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the security authority identity
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable security authority identity after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static SecurityAuthority read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, SecurityAuthority::from);
    }

    static SecurityAuthority from(RawJsonValue input) {
        var f = MaterialValues.object(input, Set.of("authorityId", "realmId"));
        return new SecurityAuthority(MaterialValues.string(f.get("authorityId")),
                MaterialValues.string(f.get("realmId")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("authorityId", authorityId, "realmId", realmId);
    }

    @Override
    public String toString() {
        return "SecurityAuthority[redacted]";
    }
}
