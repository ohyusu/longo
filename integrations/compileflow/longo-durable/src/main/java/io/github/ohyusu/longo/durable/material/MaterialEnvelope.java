package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Authenticated storage envelope for canonical material bytes. Plaintext identity is independent of encryption key and nonce.
 * All keys are loaded before entering a storage transaction. There is no resolver callback or network path.
 * @hidden
 */
public final class MaterialEnvelope {
    public static final int MAX_PLAINTEXT_BYTES = 16 * 1024 * 1024;
    public static final int MAX_OVERHEAD_BYTES = 4096;
    private static final int LENGTH_BYTES = 4;
    private static final int TAG_BYTES = 16;
    private static final int NONCE_BYTES = 12;
    // The contract bounds header length to 4080 AND total overhead to 4096. Both must hold.
    private static final int MAX_HEADER_BYTES = Math.min(4080, MAX_OVERHEAD_BYTES - LENGTH_BYTES - TAG_BYTES);
    private static final SecureRandom RANDOM = new SecureRandom();

    private MaterialEnvelope() {
    }

    /**
     * A namespace assigned by the trusted Host, with its complete independently configured domain.
     *
     * @param storageNamespaceRef trusted storage namespace, independent of caller-supplied envelope fields
     * @param scopeContext exact authority, tenant and application domain configured for that namespace
     */
    public record StorageIdentity(String storageNamespaceRef, ScopeContext scopeContext) {
        /**
         * Validates the bounded namespace and retains its complete independently supplied domain.
         *
         * @param storageNamespaceRef opaque storage namespace of at most 160 UTF-16 code units
         * @param scopeContext trusted authority, tenant and application identity
         * @throws IllegalArgumentException if the namespace is malformed or exceeds its bound
         */
        public StorageIdentity {
            storageNamespaceRef = WireScalars.opaqueRef(storageNamespaceRef, "storageNamespaceRef");
            if (storageNamespaceRef.length() > 160) {
                throw invalid();
            }
            Objects.requireNonNull(scopeContext, "scopeContext");
        }

        @Override
        public String toString() {
            return "StorageIdentity[redacted]";
        }
    }

    /**
     * Logical key identity. It is not a key lookup permission or a credential.
     *
     * @param keyAuthorityId authority that assigned the encryption-key identity
     * @param keyId exact logical key identifier within that authority
     */
    public record KeyIdentity(String keyAuthorityId, String keyId) {
        /**
         * Validates the two opaque key identifiers without resolving or loading a key.
         *
         * @param keyAuthorityId original key authority identity
         * @param keyId original key identity within that authority
         * @throws IllegalArgumentException if either identifier is invalid
         */
        public KeyIdentity {
            keyAuthorityId = WireScalars.opaqueRef(keyAuthorityId, "keyAuthorityId");
            keyId = WireScalars.opaqueRef(keyId, "keyId");
        }

        @Override
        public String toString() {
            return "KeyIdentity[redacted]";
        }
    }

    /**
     * Owned immutable AES-256 key snapshot. Opaque remote/HSM handles require a separately qualified storage adapter.
     *
     * @param keyAuthorityId authority assigning the logical encryption-key identity
     * @param keyId logical identity of this exact preloaded key
     * @param key locally available AES key whose encoded bytes are copied on construction
     */
    public record KeyMaterial(String keyAuthorityId, String keyId, SecretKey key) {
        /**
         * Snapshots an exportable 32-byte AES key, retaining no caller-owned key implementation.
         *
         * @param keyAuthorityId original key authority identity
         * @param keyId original key identity within that authority
         * @param key preloaded AES-256 key; remote opaque handles are not accepted
         * @throws IllegalArgumentException if an identity, algorithm or encoded key length is invalid
         */
        public KeyMaterial {
            keyAuthorityId = WireScalars.opaqueRef(keyAuthorityId, "keyAuthorityId");
            keyId = WireScalars.opaqueRef(keyId, "keyId");
            Objects.requireNonNull(key, "key");
            if (!"AES".equals(key.getAlgorithm())) {
                throw invalid();
            }
            byte[] encoded = key.getEncoded();
            if (encoded == null || encoded.length != 32) {
                throw invalid();
            }
            byte[] bytes = encoded.clone();
            try {
                key = new SecretKeySpec(bytes, "AES");
            } finally {
                Arrays.fill(bytes, (byte) 0);
            }
        }

        KeyIdentity identity() {
            return new KeyIdentity(keyAuthorityId, keyId);
        }

        @Override
        public String toString() {
            return "KeyMaterial[redacted]";
        }
    }

    /**
     * Immutable preloaded keys. Construction performs no network I/O; open never invokes caller code.
     */
    public static final class KeyRing {
        private final Map<KeyIdentity, KeyMaterial> keys;

        /**
         * Copies a bounded set of already loaded keys before any storage transaction uses the ring.
         *
         * @param loaded 1 through 1,024 exact key identities and locally available AES-256 keys
         * @throws IllegalArgumentException if the set size or a key's identity, algorithm or encoded length is invalid
         */
        public KeyRing(Map<KeyIdentity, SecretKey> loaded) {
            Objects.requireNonNull(loaded, "loaded");
            if (loaded.isEmpty() || loaded.size() > 1024) {
                throw invalid();
            }
            Map<KeyIdentity, KeyMaterial> copy = new HashMap<>();
            loaded.forEach((id, key) -> {
                Objects.requireNonNull(id, "key identity");
                copy.put(id, new KeyMaterial(id.keyAuthorityId(), id.keyId(), key));
            });
            keys = Map.copyOf(copy);
        }

        /**
         * Builds an immutable local key ring, rejecting duplicate logical key identities.
         *
         * @param loaded 1 through 1,024 preloaded key snapshots with distinct identities
         * @return a ring owning copies of the supplied key material and performing no lookup callback during reads
         * @throws IllegalArgumentException if identities repeat or the key count or material is invalid
         */
        public static KeyRing of(KeyMaterial... loaded) {
            Objects.requireNonNull(loaded, "loaded");
            Map<KeyIdentity, SecretKey> values = new HashMap<>();
            for (KeyMaterial key : loaded) {
                Objects.requireNonNull(key, "key");
                if (values.putIfAbsent(key.identity(), key.key()) != null) {
                    throw invalid();
                }
            }
            return new KeyRing(values);
        }

        private KeyMaterial require(String authority, String keyId) {
            KeyMaterial key = keys.get(new KeyIdentity(authority, keyId));
            if (key == null) {
                throw invalid();
            }
            return key;
        }

        @Override
        public String toString() {
            return "KeyRing[redacted]";
        }
    }

    /**
     * Encrypts a material value's exact canonical bytes and schema using the default cryptographic nonce source.
     *
     * @param value original typed material to retain
     * @param identity independently configured storage namespace and domain
     * @param key preloaded AES-256 write key
     * @return authenticated envelope retaining the original plaintext identity
     * @throws IllegalArgumentException if material or header bounds fail or encryption is unavailable
     */
    public static byte[] seal(Material value, StorageIdentity identity, KeyMaterial key) {
        Objects.requireNonNull(value, "value");
        return seal(value.bytes(), value.schema(), identity, key, RANDOM);
    }

    /**
     * Encrypts exact bytes without parsing or normalizing them, using the default cryptographic nonce source.
     *
     * @param exactPlaintext original plaintext, copied before hashing and encryption
     * @param plaintextSchema schema bound into the authenticated header
     * @param identity independently configured storage namespace and domain
     * @param key preloaded AES-256 write key
     * @return authenticated envelope carrying the exact plaintext digest in its header
     * @throws IllegalArgumentException if plaintext or header bounds fail or encryption is unavailable
     */
    public static byte[] seal(byte[] exactPlaintext, String plaintextSchema, StorageIdentity identity, KeyMaterial key) {
        return seal(exactPlaintext, plaintextSchema, identity, key, RANDOM);
    }

    /**
     * Encrypts owned plaintext bytes under a fresh 96-bit nonce. The supplied source must be a cryptographic SecureRandom.
     *
     * @param exactPlaintext original plaintext of at most 16 MiB, copied before hashing and encryption
     * @param plaintextSchema original schema authenticated with the plaintext digest and length
     * @param identity independently configured storage namespace and complete authority domain
     * @param key preloaded AES-256 write key; no key resolution occurs here
     * @param random trusted cryptographic source producing a fresh nonce for this encryption
     * @return envelope authenticating the length prefix and complete header as associated data
     * @throws IllegalArgumentException if plaintext or header bounds fail or encryption is unavailable
     */
    public static byte[] seal(byte[] exactPlaintext, String plaintextSchema, StorageIdentity identity, KeyMaterial key,
            SecureRandom random) {
        Objects.requireNonNull(exactPlaintext, "exactPlaintext");
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(random, "random");
        if (exactPlaintext.length > MAX_PLAINTEXT_BYTES) {
            throw invalid();
        }
        byte[] plaintext = exactPlaintext.clone();
        try {
            byte[] nonce = new byte[NONCE_BYTES];
            random.nextBytes(nonce);
            StorageHeader header = new StorageHeader(identity.storageNamespaceRef(), identity.scopeContext(),
                    MaterialValues.sha(plaintext), plaintextSchema, plaintext.length, key.keyAuthorityId(), key.keyId(),
                    Base64.getEncoder().encodeToString(nonce));
            byte[] headerBytes = header.bytes();
            if (headerBytes.length > MAX_HEADER_BYTES) {
                throw invalid();
            }
            byte[] aad =
                    ByteBuffer
                .allocate(LENGTH_BYTES + headerBytes.length)
                .putInt(headerBytes.length)
                .put(headerBytes)
                .array();
            Cipher cipher = cipher(Cipher.ENCRYPT_MODE, key, nonce, aad);
            byte[] encrypted = cipher.doFinal(plaintext);
            return ByteBuffer.allocate(aad.length + encrypted.length).put(aad).put(encrypted).array();
        } catch (GeneralSecurityException unavailable) {
            throw invalid();
        } finally {
            Arrays.fill(plaintext, (byte) 0);
        }
    }

    /**
     * Authenticates the exact envelope; plaintext is not an authenticated storage format.
     *
     * @param envelope original encoded envelope, copied before parsing
     * @param expectedIdentity independently configured namespace and domain, never learned from this envelope
     * @param expectedDigest independently retained exact plaintext digest, including its sha256: prefix
     * @param expectedSchema independently expected plaintext schema
     * @param keys immutable preloaded read keys; header identifiers select only within this local ring
     * @return detached plaintext after header identity, AEAD authentication, exact length and digest verification
     * @throws IllegalArgumentException if encoding, bounds, expected identity, key availability or authentication fails
     */
    public static byte[] open(byte[] envelope, StorageIdentity expectedIdentity, String expectedDigest,
            String expectedSchema, KeyRing keys) {
        Objects.requireNonNull(envelope, "envelope");
        Objects.requireNonNull(expectedIdentity, "expectedIdentity");
        Objects.requireNonNull(keys, "keys");
        WireScalars.digest(expectedDigest, "expectedDigest");
        MaterialValues.text(expectedSchema, 1, 256, "expectedSchema");
        if (envelope.length < LENGTH_BYTES + TAG_BYTES + 1 || envelope.length > MAX_PLAINTEXT_BYTES + MAX_OVERHEAD_BYTES) {
            throw invalid();
        }
        byte[] owned = envelope.clone();
        long headerLength = Integer.toUnsignedLong(ByteBuffer.wrap(owned, 0, LENGTH_BYTES).getInt());
        if (headerLength < 1 || headerLength > MAX_HEADER_BYTES
                || LENGTH_BYTES + headerLength + TAG_BYTES > owned.length) {
            throw invalid();
        }
        int offset = LENGTH_BYTES + (int) headerLength;
        StorageHeader header;
        try {
            header = StorageHeader.read(Arrays.copyOfRange(owned, LENGTH_BYTES, offset));
        } catch (IllegalArgumentException malformed) {
            throw invalid();
        }
        if (!expectedIdentity.storageNamespaceRef().equals(header.storageNamespaceRef())
                || !expectedIdentity.scopeContext().equals(header.scopeContext())
                || !expectedDigest.equals(header.plaintextDigest()) || !expectedSchema.equals(header.plaintextSchema())
                || owned.length - offset != header.plaintextByteLength() + TAG_BYTES) {
            throw invalid();
        }
        KeyMaterial key = keys.require(header.keyAuthorityId(), header.keyId());
        try {
            Cipher cipher = cipher(Cipher.DECRYPT_MODE, key, WireScalars.decodeBase64(header.nonceBase64()),
                    Arrays.copyOfRange(owned, 0, offset));
            byte[] plain = cipher.doFinal(owned, offset, owned.length - offset);
            if (plain.length != header.plaintextByteLength() || !expectedDigest.equals(MaterialValues.sha(plain))) {
                Arrays.fill(plain, (byte) 0);
                throw invalid();
            }
            return plain;
        } catch (GeneralSecurityException unauthenticated) {
            throw invalid();
        }
    }

    private static Cipher cipher(int mode, KeyMaterial key, byte[] nonce, byte[] aad) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key.key(), new GCMParameterSpec(128, nonce));
        cipher.updateAAD(aad);
        return cipher;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Material envelope authentication or bounds failed");
    }
}
