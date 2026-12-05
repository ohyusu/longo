package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record BusinessKey(String targetAuthorityId, String tenantId, String applicationId, String namespace,
        String businessKey) {
    public BusinessKey {
        targetAuthorityId = WireScalars.opaqueRef(targetAuthorityId, "targetAuthorityId");
        tenantId = WireScalars.opaqueRef(tenantId, "tenantId");
        applicationId = WireScalars.opaqueRef(applicationId, "applicationId");
        namespace = WireScalars.opaqueRef(namespace, "namespace");
        businessKey = WireScalars.opaqueRef(businessKey, "businessKey");
    }

    /**
     * Decodes canonical target business-key fields; noncanonical encodings are rejected.
     *
     * @param bytes exact canonical JSON bytes
     * @return validated authority, tenant, application and namespace identity for the business key
     */
    public static BusinessKey read(byte[] bytes) {
        return MaterialValues.read(bytes, null, BusinessKey::from);
    }

    /**
     * Decodes canonical target business-key fields and optionally verifies its digest.
     *
     * @param bytes exact canonical JSON bytes
     * @param expectedDigest expected canonical digest reference, or null to omit comparison
     * @return validated authority, tenant, application and namespace identity for the business key
     */
    public static BusinessKey read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, BusinessKey::from);
    }

    static BusinessKey from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("targetAuthorityId", "tenantId", "applicationId", "namespace", "businessKey"));
        return new BusinessKey(MaterialValues.string(f.get("targetAuthorityId")),
                MaterialValues.string(f.get("tenantId")), MaterialValues.string(f.get("applicationId")),
                MaterialValues.string(f.get("namespace")), MaterialValues.string(f.get("businessKey")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("targetAuthorityId", targetAuthorityId, "tenantId", tenantId, "applicationId",
                applicationId, "namespace", namespace, "businessKey", businessKey);
    }

    @Override
    public String toString() {
        return "BusinessKey[redacted]";
    }
}
