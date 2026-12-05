package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record ResourceBinding(String resourceSlot, String targetAuthorityId, String tenantId, String applicationId,
        String accountId, String namespace, String credentialSlot, CredentialRef credentialRef,
        String resolverContractRef, String audience) {
    /**
     * Retains trusted target resolution facts independently of current business or disclosure permission.
     *
     * @param resourceSlot published slot being resolved
     * @param targetAuthorityId authority owning the actual target resource
     * @param tenantId tenant within that target authority
     * @param applicationId application within that target tenant
     * @param accountId configured target business account
     * @param namespace resource namespace within that account
     * @param credentialSlot published slot selecting the target credential
     * @param credentialRef logical credential identity without secret material
     * @param resolverContractRef digest of the exact resource resolver contract
     * @param audience credential audience for the resolved target
     */
    public ResourceBinding {
        resourceSlot = WireScalars.opaqueRef(resourceSlot, "resourceSlot");
        targetAuthorityId = WireScalars.opaqueRef(targetAuthorityId, "targetAuthorityId");
        tenantId = WireScalars.opaqueRef(tenantId, "tenantId");
        applicationId = WireScalars.opaqueRef(applicationId, "applicationId");
        accountId = WireScalars.opaqueRef(accountId, "accountId");
        namespace = WireScalars.opaqueRef(namespace, "namespace");
        credentialSlot = WireScalars.opaqueRef(credentialSlot, "credentialSlot");
        credentialRef = Objects.requireNonNull(credentialRef, "credentialRef");
        resolverContractRef = WireScalars.digest(resolverContractRef, "resolverContractRef");
        audience = WireScalars.opaqueRef(audience, "audience");
    }

    /**
     * Reads canonical resolved target resource binding bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the resolved target resource binding
     * @return the immutable resolved target resource binding after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static ResourceBinding read(byte[] bytes) {
        return MaterialValues.read(bytes, null, ResourceBinding::from);
    }

    /**
     * Reads and optionally checks the digest of canonical resolved target resource binding bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the resolved target resource binding
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable resolved target resource binding after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static ResourceBinding read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, ResourceBinding::from);
    }

    static ResourceBinding from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("resourceSlot", "targetAuthorityId", "tenantId", "applicationId", "accountId", "namespace",
                        "credentialSlot", "credentialRef", "resolverContractRef", "audience"));
        return new ResourceBinding(MaterialValues.string(f.get("resourceSlot")),
                MaterialValues.string(f.get("targetAuthorityId")), MaterialValues.string(f.get("tenantId")),
                MaterialValues.string(f.get("applicationId")), MaterialValues.string(f.get("accountId")),
                MaterialValues.string(f.get("namespace")), MaterialValues.string(f.get("credentialSlot")),
                CredentialRef.from(f.get("credentialRef")), MaterialValues.string(f.get("resolverContractRef")),
                MaterialValues.string(f.get("audience")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("resourceSlot", resourceSlot, "targetAuthorityId", targetAuthorityId, "tenantId",
                tenantId, "applicationId", applicationId, "accountId", accountId, "namespace", namespace,
                "credentialSlot", credentialSlot, "credentialRef", credentialRef, "resolverContractRef",
                resolverContractRef, "audience", audience);
    }

    @Override
    public String toString() {
        return "ResourceBinding[redacted]";
    }
}
