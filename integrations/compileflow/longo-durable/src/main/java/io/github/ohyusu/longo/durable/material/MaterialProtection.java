package io.github.ohyusu.longo.durable.material;

import java.util.Objects;

/**
 * Trusted immutable key snapshot loaded before any storage transaction.
 * @hidden
 */
public record MaterialProtection(MaterialEnvelope.StorageIdentity identity, MaterialEnvelope.KeyMaterial writeKey,
        MaterialEnvelope.KeyRing readKeys) {
    /**
     * Checks the key snapshot at assembly time by sealing and reopening an empty probe.
     * The configured read keys must authenticate and decrypt a new envelope written with the write key.
     *
     * @param identity exact storage namespace and protection-domain identity
     * @param writeKey key used to seal newly retained material
     * @param readKeys immutable key ring used to authenticate and open retained material
     */
    public MaterialProtection {
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(writeKey, "writeKey");
        Objects.requireNonNull(readKeys, "readKeys");
        // A configuration that cannot read its own new writes must fail at assembly time.
        String probeSchema = "longo.key-probe/1";
        byte[] probe = new byte[0];
        MaterialEnvelope.open(MaterialEnvelope.seal(probe, probeSchema, identity, writeKey), identity,
                "sha256:e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", probeSchema, readKeys);
    }

    @Override
    public String toString() {
        return "MaterialProtection[redacted]";
    }
}
