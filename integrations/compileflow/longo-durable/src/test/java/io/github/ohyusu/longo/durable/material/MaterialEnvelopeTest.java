package io.github.ohyusu.longo.durable.material;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.*;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import io.github.ohyusu.longo.durable.material.MaterialEnvelope.*;

class MaterialEnvelopeTest {
    private static final StorageIdentity ID = new StorageIdentity("namespace1", new ScopeContext("cfa", "t1", "app1"));
    private static final String SCHEMA = "opaque-bytes/v1";

    @Test
    void matchesIndependentNodeCryptoVectorIncludingExactHeaderAad() throws Exception {
        byte[] original = resource("plaintext.bin"), expected = resource("envelope.bin");
        KeyMaterial key = key("v1", 0);
        assertThat(MaterialEnvelope.seal(original, SCHEMA, ID, key, new FixedRandom())).containsExactly(expected);
        assertThat(MaterialEnvelope.open(expected, ID, digest(), SCHEMA, KeyRing.of(key))).containsExactly(original);
        assertThat(original).containsExactly(resource("plaintext.bin"));
    }

    @Test
    void rejectsTamperedCiphertextHeaderAndNonce() throws Exception {
        KeyRing ring = KeyRing.of(key("v1", 0));
        byte[] ciphertext = resource("envelope.bin");
        ciphertext[ciphertext.length - 1] ^= 1;
        assertThatThrownBy(() -> MaterialEnvelope.open(ciphertext, ID, digest(), SCHEMA, ring))
            .isInstanceOf(IllegalArgumentException.class);
        byte[] header = replaceHeader(resource("envelope.bin"), "app1", "app2");
        StorageIdentity changed = new StorageIdentity("namespace1", new ScopeContext("cfa", "t1", "app2"));
        // Matching caller expectation cannot make a forged header authentic: its exact bytes are AEAD AAD.
        assertThatThrownBy(() -> MaterialEnvelope.open(header, changed, digest(), SCHEMA, ring))
            .isInstanceOf(IllegalArgumentException.class);
        byte[] nonce = replaceHeader(resource("envelope.bin"), "AAECAwQFBgcICQoL", "BAECAwQFBgcICQoL");
        assertThatThrownBy(() -> MaterialEnvelope.open(nonce, ID, digest(), SCHEMA, ring))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsOtherNamespaceDomainSchemaDigestAndUnloadedKey() throws Exception {
        byte[] envelope = resource("envelope.bin");
        KeyRing ring = KeyRing.of(key("v1", 0));
        assertThatThrownBy(() -> MaterialEnvelope.open(envelope, new StorageIdentity("namespace2", ID.scopeContext()),
                digest(), SCHEMA, ring))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MaterialEnvelope.open(envelope,
                new StorageIdentity("namespace1", new ScopeContext("cfa", "t2", "app1")), digest(), SCHEMA, ring))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MaterialEnvelope.open(envelope, ID, digest(), PreparedCall.SCHEMA, ring))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MaterialEnvelope.open(envelope, ID, "sha256:" + "a".repeat(64), SCHEMA, ring))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MaterialEnvelope.open(envelope, ID, digest(), SCHEMA, KeyRing.of(key("v2", 1))))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MaterialEnvelope.open(envelope, ID, digest(), SCHEMA, KeyRing.of(key("v1", 1))))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rotationPreservesPlaintextReferenceAndReadsRetainedOldKey() throws Exception {
        byte[] plain = resource("plaintext.bin");
        KeyMaterial first = key("v1", 0), second = key("v2", 1);
        KeyRing ring = KeyRing.of(first, second);
        byte[] old = MaterialEnvelope.seal(plain, SCHEMA, ID, first, new FixedRandom()), rotated =
                MaterialEnvelope.seal(plain, SCHEMA, ID, second, new FixedRandom());
        assertThat(rotated).isNotEqualTo(old);
        assertThat(MaterialEnvelope.open(old, ID, digest(), SCHEMA, ring)).containsExactly(plain);
        assertThat(MaterialEnvelope.open(rotated, ID, digest(), SCHEMA, ring)).containsExactly(plain);
    }

    @Test
    void exactMaximumPlaintextFitsAndOversizeIsRejected() {
        byte[] plain = new byte[MaterialEnvelope.MAX_PLAINTEXT_BYTES];
        KeyMaterial key = key("v1", 0);
        String digest = MaterialValues.sha(plain);
        byte[] encrypted = MaterialEnvelope.seal(plain, SCHEMA, ID, key, new FixedRandom());
        assertThat(encrypted.length).isLessThanOrEqualTo(plain.length + MaterialEnvelope.MAX_OVERHEAD_BYTES);
        assertThat(MaterialEnvelope.open(encrypted, ID, digest, SCHEMA, KeyRing.of(key))).containsExactly(plain);
        assertThatThrownBy(() -> MaterialEnvelope.seal(new byte[MaterialEnvelope.MAX_PLAINTEXT_BYTES + 1], SCHEMA, ID,
                key, new FixedRandom()))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsUnsignedLengthOverflowNoncanonicalHeaderAndLegacyPlaintext() throws Exception {
        KeyRing ring = KeyRing.of(key("v1", 0));
        for (int size : new int[] {-1, 0, 4080, Integer.MAX_VALUE}) {
            byte[] malformed = resource("envelope.bin");
            ByteBuffer.wrap(malformed).putInt(size);
            assertThatThrownBy(() -> MaterialEnvelope.open(malformed, ID, digest(), SCHEMA, ring))
                .isInstanceOf(IllegalArgumentException.class);
        }
        byte[] source = resource("envelope.bin");
        int length = ByteBuffer.wrap(source).getInt();
        byte[] noncanonical = ByteBuffer
            .allocate(source.length + 1)
            .putInt(length + 1)
            .put((byte) ' ')
            .put(source, 4, source.length - 4)
            .array();
        assertThatThrownBy(() -> MaterialEnvelope.open(noncanonical, ID, digest(), SCHEMA, ring))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MaterialEnvelope.open("{\"legacy\":\"plaintext\"}".getBytes(StandardCharsets.UTF_8), ID,
                digest(), SCHEMA, ring))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void keyRingIsOwnedAndOnlyAcceptsAes256() throws Exception {
        Map<KeyIdentity, SecretKey> loaded = new HashMap<>();
        loaded.put(new KeyIdentity("vault", "v1"), key("v1", 0).key());
        KeyRing ring = new KeyRing(loaded);
        loaded.clear();
        assertThat(MaterialEnvelope.open(resource("envelope.bin"), ID, digest(), SCHEMA, ring))
            .containsExactly(resource("plaintext.bin"));
        assertThatThrownBy(() -> new KeyMaterial("vault", "bad", new SecretKeySpec(new byte[16], "AES")))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KeyRing.of(key("v1", 0), key("v1", 1))).isInstanceOf(IllegalArgumentException.class);
    }

    private static KeyMaterial key(String id, int salt) {
        byte[] bytes = new byte[32];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) (i + salt);
        }
        return new KeyMaterial("vault", id, new SecretKeySpec(bytes, "AES"));
    }

    private static String digest() throws IOException {
        return new String(resource("digest.txt"), StandardCharsets.US_ASCII);
    }

    private static byte[] resource(String name) throws IOException {
        if (name.endsWith(".bin")) {
            return Base64.getDecoder().decode(resource(name.substring(0, name.length() - 4) + ".base64"));
        }
        try (InputStream stream = MaterialEnvelopeTest.class.getResourceAsStream("/material-envelope/" + name)) {
            if (stream == null) {
                throw new IOException("missing vector");
            }
            return stream.readAllBytes();
        }
    }

    private static byte[] replaceHeader(byte[] source, String from, String to) {
        int length = ByteBuffer.wrap(source).getInt();
        String text = new String(source, 4, length, StandardCharsets.UTF_8);
        byte[] changed = text.replace(from, to).getBytes(StandardCharsets.UTF_8);
        if (changed.length != length || Arrays.equals(changed, Arrays.copyOfRange(source, 4, 4 + length))) {
            throw new IllegalArgumentException("test replacement");
        }
        byte[] copy = source.clone();
        System.arraycopy(changed, 0, copy, 4, length);
        return copy;
    }

    private static final class FixedRandom extends SecureRandom {
        private static final long serialVersionUID = 1L;

        @Override
        public void nextBytes(byte[] bytes) {
            for (int i = 0; i < bytes.length; i++) {
                bytes[i] = (byte) i;
            }
        }
    }
}
