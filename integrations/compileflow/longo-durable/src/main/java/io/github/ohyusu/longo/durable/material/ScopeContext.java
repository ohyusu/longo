package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record ScopeContext(String authorityId, String tenantId, String applicationId) {
    /**
     * Keeps authority, tenant and application identities separate in a material's ownership domain.
     *
     * @param authorityId authority that owns the material domain
     * @param tenantId tenant identity within that authority
     * @param applicationId application identity within that tenant
     */
    public ScopeContext {
        authorityId = WireScalars.opaqueRef(authorityId, "authorityId");
        tenantId = WireScalars.opaqueRef(tenantId, "tenantId");
        applicationId = WireScalars.opaqueRef(applicationId, "applicationId");
    }

    /**
     * Reads canonical material ownership scope bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the material ownership scope
     * @return the immutable material ownership scope after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static ScopeContext read(byte[] bytes) {
        return MaterialValues.read(bytes, null, ScopeContext::from);
    }

    /**
     * Reads and optionally checks the digest of canonical material ownership scope bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the material ownership scope
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable material ownership scope after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static ScopeContext read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, ScopeContext::from);
    }

    static ScopeContext from(RawJsonValue input) {
        var f = MaterialValues.object(input, Set.of("authorityId", "tenantId", "applicationId"));
        return new ScopeContext(MaterialValues.string(f.get("authorityId")), MaterialValues.string(f.get("tenantId")),
                MaterialValues.string(f.get("applicationId")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("authorityId", authorityId, "tenantId", tenantId, "applicationId", applicationId);
    }

    @Override
    public String toString() {
        return "ScopeContext[redacted]";
    }
}
