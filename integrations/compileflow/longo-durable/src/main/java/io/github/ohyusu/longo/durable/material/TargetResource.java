package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record TargetResource(String targetAuthorityId, String tenantId, String applicationId, String accountId,
        String namespace, String kind, String resourceId) {

    /**
     * Names one business resource in an exact target domain and account without granting access to it.
     *
     * @param targetAuthorityId authority owning the target resource
     * @param tenantId tenant containing that resource
     * @param applicationId application within the target tenant
     * @param accountId business account containing that resource
     * @param namespace resource namespace interpreted within the account
     * @param kind explicit business kind; the kind itself grants no access
     * @param resourceId exact resource identity within that namespace
     */
    public TargetResource {
        targetAuthorityId = WireScalars.opaqueRef(targetAuthorityId, "targetAuthorityId");
        tenantId = WireScalars.opaqueRef(tenantId, "tenantId");
        applicationId = WireScalars.opaqueRef(applicationId, "applicationId");
        accountId = WireScalars.opaqueRef(accountId, "accountId");
        namespace = WireScalars.opaqueRef(namespace, "namespace");
        kind = WireScalars.opaqueRef(kind, "kind");
        resourceId = WireScalars.opaqueRef(resourceId, "resourceId");
    }

    /**
     * Reads canonical target resource identity bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the target resource identity
     * @return the immutable target resource identity after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static TargetResource read(byte[] bytes) {
        return MaterialValues.read(bytes, null, TargetResource::from);
    }

    /**
     * Reads and optionally checks the digest of canonical target resource identity bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the target resource identity
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable target resource identity after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static TargetResource read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, TargetResource::from);
    }

    /** Explicit constructor for the existing order business authority; no implicit kind default. */
    public static TargetResource order(String targetAuthorityId, String tenantId, String applicationId,
            String accountId, String namespace, String resourceId) {
        return new TargetResource(targetAuthorityId, tenantId, applicationId, accountId, namespace, "ORDER", resourceId);
    }

    static TargetResource from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("targetAuthorityId", "tenantId", "applicationId", "accountId", "namespace", "kind", "resourceId"));
        return new TargetResource(MaterialValues.string(f.get("targetAuthorityId")),
                MaterialValues.string(f.get("tenantId")), MaterialValues.string(f.get("applicationId")),
                MaterialValues.string(f.get("accountId")), MaterialValues.string(f.get("namespace")),
                MaterialValues.string(f.get("kind")), MaterialValues.string(f.get("resourceId")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("targetAuthorityId", targetAuthorityId, "tenantId", tenantId, "applicationId",
                applicationId, "accountId", accountId, "namespace", namespace, "kind", kind, "resourceId", resourceId);
    }

    @Override
    public String toString() {
        return "TargetResource[redacted]";
    }
}
