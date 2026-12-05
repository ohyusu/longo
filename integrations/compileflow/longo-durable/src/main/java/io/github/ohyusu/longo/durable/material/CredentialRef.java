package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record CredentialRef(String authorityId, String logicalId) {
    public CredentialRef {
        authorityId = WireScalars.opaqueRef(authorityId, "authorityId");
        logicalId = WireScalars.opaqueRef(logicalId, "logicalId");
    }

    /**
     * Decodes canonical credential references; noncanonical encodings are rejected.
     *
     * @param bytes exact canonical JSON bytes
     * @return validated authority and logical credential identities without resolving a secret
     */
    public static CredentialRef read(byte[] bytes) {
        return MaterialValues.read(bytes, null, CredentialRef::from);
    }

    /**
     * Decodes canonical credential references and optionally verifies its digest.
     *
     * @param bytes exact canonical JSON bytes
     * @param expectedDigest expected canonical digest reference, or null to omit comparison
     * @return validated authority and logical credential identities without resolving a secret
     */
    public static CredentialRef read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, CredentialRef::from);
    }

    static CredentialRef from(RawJsonValue input) {
        var f = MaterialValues.object(input, Set.of("authorityId", "logicalId"));
        return new CredentialRef(MaterialValues.string(f.get("authorityId")), MaterialValues.string(f.get("logicalId")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("authorityId", authorityId, "logicalId", logicalId);
    }

    @Override
    public String toString() {
        return "CredentialRef[redacted]";
    }
}
