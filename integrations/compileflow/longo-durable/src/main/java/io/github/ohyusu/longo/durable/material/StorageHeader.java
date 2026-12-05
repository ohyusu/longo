package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record StorageHeader(String storageNamespaceRef, ScopeContext scopeContext, String plaintextDigest,
        String plaintextSchema, long plaintextByteLength, String keyAuthorityId, String keyId, String nonceBase64)
        implements Material {
    public static final String SCHEMA = "compileflow-agent.storage-aead/v1";

    public String schema() {
        return SCHEMA;
    }

    public String algorithm() {
        return "A256GCM";
    }

    /**
     * Validates AEAD header metadata without authenticating or decrypting the payload.
     *
     * @param storageNamespaceRef exact namespace retaining the encrypted material
     * @param scopeContext authority, tenant and application owning the plaintext
     * @param plaintextDigest digest of the original plaintext material
     * @param plaintextSchema schema identity of the original plaintext
     * @param plaintextByteLength nonnegative original plaintext size, at most 16 MiB
     * @param keyAuthorityId authority managing the envelope encryption key
     * @param keyId logical encryption-key identity without secret bytes
     * @param nonceBase64 Base64-encoded 12-byte GCM nonce
     */
    public StorageHeader {
        storageNamespaceRef = WireScalars.opaqueRef(storageNamespaceRef, "storageNamespaceRef");
        scopeContext = Objects.requireNonNull(scopeContext, "scopeContext");
        plaintextDigest = WireScalars.digest(plaintextDigest, "plaintextDigest");
        plaintextSchema = MaterialValues.text(plaintextSchema, 1, 256, "plaintextSchema");
        plaintextByteLength = WireScalars.wideUInt(plaintextByteLength, "plaintextByteLength");
        keyAuthorityId = WireScalars.opaqueRef(keyAuthorityId, "keyAuthorityId");
        keyId = WireScalars.opaqueRef(keyId, "keyId");
        nonceBase64 = MaterialValues.text(nonceBase64, 0, 256, "nonceBase64");
        if (WireScalars.decodeBase64(nonceBase64).length != 12) {
            throw MaterialValues.invalid("nonce size");
        }
        if (plaintextByteLength > 16L * 1024 * 1024) {
            throw MaterialValues.invalid("plaintext size");
        }
    }

    /**
     * Reads canonical AEAD storage header bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the AEAD storage header
     * @return the immutable AEAD storage header after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static StorageHeader read(byte[] bytes) {
        return MaterialValues.read(bytes, null, StorageHeader::from);
    }

    /**
     * Reads and optionally checks the digest of canonical AEAD storage header bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the AEAD storage header
     * @param expectedDigest optional digest of these canonical header bytes, not the plaintext digest; null omits this check
     * @return the immutable AEAD storage header after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static StorageHeader read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, StorageHeader::from);
    }

    @Override
    public CanonicalMaterial value() {
        return MaterialValues.encode(fields());
    }

    static StorageHeader from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("schema", "algorithm", "storageNamespaceRef", "scopeContext", "plaintextDigest",
                        "plaintextSchema", "plaintextByteLength", "keyAuthorityId", "keyId", "nonceBase64"));
        MaterialValues.same(SCHEMA, MaterialValues.string(f.get("schema")), "schema");
        MaterialValues.same("A256GCM", MaterialValues.string(f.get("algorithm")), "algorithm");
        return new StorageHeader(MaterialValues.string(f.get("storageNamespaceRef")),
                ScopeContext.from(f.get("scopeContext")), MaterialValues.string(f.get("plaintextDigest")),
                MaterialValues.string(f.get("plaintextSchema")),
                WireScalars.parseWideUInt(MaterialValues.string(f.get("plaintextByteLength")), "plaintextByteLength"),
                MaterialValues.string(f.get("keyAuthorityId")), MaterialValues.string(f.get("keyId")),
                MaterialValues.string(f.get("nonceBase64")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("schema", SCHEMA, "algorithm", "A256GCM",
                "storageNamespaceRef", storageNamespaceRef, "scopeContext", scopeContext, "plaintextDigest",
                plaintextDigest, "plaintextSchema", plaintextSchema, "plaintextByteLength", plaintextByteLength,
                "keyAuthorityId", keyAuthorityId, "keyId", keyId, "nonceBase64", nonceBase64);
    }

    @Override
    public String toString() {
        return "StorageHeader[redacted]";
    }
}
