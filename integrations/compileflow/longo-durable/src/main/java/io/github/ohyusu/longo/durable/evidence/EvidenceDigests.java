package io.github.ohyusu.longo.durable.evidence;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Content identity shared by evidence storage implementations.
 */
public final class EvidenceDigests {
    private EvidenceDigests() {
    }

    /**
     * Hashes the exact evidence bytes without a text-encoding conversion.
     *
     * @param value the evidence bytes
     * @return the lowercase 64-character SHA-256 digest
     */
    public static String sha256(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /**
     * Validates the canonical hexadecimal evidence digest.
     *
     * @param value the proposed SHA-256 digest
     * @return the unchanged digest
     * @throws IllegalArgumentException when the digest is not 64 lowercase hexadecimal characters
     */
    public static String require(String value) {
        if (!Objects.requireNonNull(value, "digest").matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("Expected a SHA-256 digest");
        }
        return value;
    }

    /**
     * Verifies that the exact content bytes have the declared evidence identity.
     *
     * @param digest the expected canonical SHA-256 digest
     * @param content the evidence bytes to verify
     * @throws IllegalStateException when the content digest differs from the declared digest
     */
    public static void verify(String digest, byte[] content) {
        if (!require(digest).equals(sha256(content))) {
            throw new IllegalStateException("Evidence content digest mismatch");
        }
    }
}
