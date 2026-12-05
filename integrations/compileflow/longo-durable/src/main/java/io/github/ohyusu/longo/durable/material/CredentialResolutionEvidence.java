package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record CredentialResolutionEvidence(String credentialSlot, String credentialAuthorityId,
        String logicalCredentialId, String resolvedAccountId, String targetAuthorityId, String audience,
        Instant resolvedAt) {
    public CredentialResolutionEvidence {
        credentialSlot = WireScalars.opaqueRef(credentialSlot, "credentialSlot");
        credentialAuthorityId = WireScalars.opaqueRef(credentialAuthorityId, "credentialAuthorityId");
        logicalCredentialId = WireScalars.opaqueRef(logicalCredentialId, "logicalCredentialId");
        resolvedAccountId = WireScalars.opaqueRef(resolvedAccountId, "resolvedAccountId");
        targetAuthorityId = WireScalars.opaqueRef(targetAuthorityId, "targetAuthorityId");
        audience = WireScalars.opaqueRef(audience, "audience");
        resolvedAt = MaterialValues.instant(resolvedAt);
    }

    /**
     * Decodes retained credential resolution evidence.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @return validated resolution metadata without resolving credentials or authenticating the account
     */
    public static CredentialResolutionEvidence read(byte[] bytes) {
        return MaterialValues.read(bytes, null, CredentialResolutionEvidence::from);
    }

    /**
     * Decodes retained credential resolution evidence and optionally verifies the material digest.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @param expectedDigest expected canonical digest reference, or null to omit comparison
     * @return validated resolution metadata without resolving credentials or authenticating the account
     */
    public static CredentialResolutionEvidence read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, CredentialResolutionEvidence::from);
    }

    static CredentialResolutionEvidence from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("credentialSlot", "credentialAuthorityId", "logicalCredentialId", "resolvedAccountId",
                        "targetAuthorityId", "audience", "resolvedAt"));
        return new CredentialResolutionEvidence(MaterialValues.string(f.get("credentialSlot")),
                MaterialValues.string(f.get("credentialAuthorityId")),
                MaterialValues.string(f.get("logicalCredentialId")), MaterialValues.string(f.get("resolvedAccountId")),
                MaterialValues.string(f.get("targetAuthorityId")), MaterialValues.string(f.get("audience")),
                WireScalars.parseMicroInstant(MaterialValues.string(f.get("resolvedAt"))));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("credentialSlot", credentialSlot, "credentialAuthorityId", credentialAuthorityId,
                "logicalCredentialId", logicalCredentialId, "resolvedAccountId", resolvedAccountId, "targetAuthorityId",
                targetAuthorityId, "audience", audience, "resolvedAt", resolvedAt);
    }

    @Override
    public String toString() {
        return "CredentialResolutionEvidence[redacted]";
    }
}
