package io.github.ohyusu.longo.api.wire;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Immutable encoded bytes and their content digest returned by typed material APIs.
 *
 * <p>This value is supported where returned by public APIs, including Skill
 * snapshot and review material. Its accessors expose the exact bytes, digest
 * and byte length; byte arrays are copied defensively. Construction remains
 * owned by the existing typed writers. Supporting this value does not make
 * the surrounding first-party wire types or writers application APIs.</p>
 *
 * <p>The value represents the outer shape and exact bytes only. It does not
 * establish nested structured-JSON validity, current authorization, result
 * adoption or deployment qualification.</p>
 */
public final class CanonicalMaterial {
    private final byte[] bytes;
    private final String digest;

    CanonicalMaterial(byte[] canonicalBytes) {
        bytes = Objects.requireNonNull(canonicalBytes, "canonicalBytes").clone();
        try {
            digest = "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by Java", impossible);
        }
    }

    /**
     * {@return a defensive copy of the exact canonical UTF-8 bytes}
     */
    public byte[] bytes() {
        return bytes.clone();
    }

    /**
     * {@return SHA-256 of the exact bytes with its lower-case algorithm prefix}
     */
    public String digest() {
        return digest;
    }

    /**
     * {@return the actual encoded UTF-8 byte length}
     */
    public int byteLength() {
        return bytes.length;
    }

    @Override
    public String toString() {
        return "CanonicalMaterial[byteLength=" + bytes.length + ", digest=" + digest + ']';
    }
}
