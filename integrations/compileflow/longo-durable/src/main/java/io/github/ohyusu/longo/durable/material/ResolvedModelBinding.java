package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record ResolvedModelBinding(String modelSlot, String endpointUri, String endpointAuthorityId, String accountId,
        String credentialSlot, CredentialRef credentialRef, String resolverContractRef, String audience) {
    /**
     * Retains trusted model-resolution facts without opening an endpoint or resolving credential secrets.
     *
     * @param modelSlot published model slot being resolved
     * @param endpointUri retained bounded endpoint address text; no URI or network resolution occurs here
     * @param endpointAuthorityId authority identity for the actual model endpoint
     * @param accountId logical account selected at that endpoint
     * @param credentialSlot published slot selecting the credential
     * @param credentialRef logical credential identity without secret material
     * @param resolverContractRef digest of the exact resolver contract
     * @param audience credential audience bound to this endpoint
     */
    public ResolvedModelBinding {
        modelSlot = WireScalars.opaqueRef(modelSlot, "modelSlot");
        endpointUri = MaterialValues.text(endpointUri, 1, 2048, "endpointUri");
        endpointAuthorityId = WireScalars.opaqueRef(endpointAuthorityId, "endpointAuthorityId");
        accountId = WireScalars.opaqueRef(accountId, "accountId");
        credentialSlot = WireScalars.opaqueRef(credentialSlot, "credentialSlot");
        credentialRef = Objects.requireNonNull(credentialRef, "credentialRef");
        resolverContractRef = WireScalars.digest(resolverContractRef, "resolverContractRef");
        audience = WireScalars.opaqueRef(audience, "audience");
    }

    /**
     * Reads canonical resolved model binding bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the resolved model binding
     * @return the immutable resolved model binding after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static ResolvedModelBinding read(byte[] bytes) {
        return MaterialValues.read(bytes, null, ResolvedModelBinding::from);
    }

    /**
     * Reads and optionally checks the digest of canonical resolved model binding bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the resolved model binding
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable resolved model binding after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static ResolvedModelBinding read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, ResolvedModelBinding::from);
    }

    static ResolvedModelBinding from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("modelSlot", "endpointUri", "endpointAuthorityId", "accountId", "credentialSlot", "credentialRef",
                        "resolverContractRef", "audience"));
        return new ResolvedModelBinding(MaterialValues.string(f.get("modelSlot")),
                MaterialValues.string(f.get("endpointUri")), MaterialValues.string(f.get("endpointAuthorityId")),
                MaterialValues.string(f.get("accountId")), MaterialValues.string(f.get("credentialSlot")),
                CredentialRef.from(f.get("credentialRef")), MaterialValues.string(f.get("resolverContractRef")),
                MaterialValues.string(f.get("audience")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("modelSlot", modelSlot, "endpointUri", endpointUri, "endpointAuthorityId",
                endpointAuthorityId, "accountId", accountId, "credentialSlot", credentialSlot, "credentialRef",
                credentialRef, "resolverContractRef", resolverContractRef, "audience", audience);
    }

    @Override
    public String toString() {
        return "ResolvedModelBinding[redacted]";
    }
}
