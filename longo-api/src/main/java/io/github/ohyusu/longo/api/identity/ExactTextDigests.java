package io.github.ohyusu.longo.api.identity;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/**
 * First-party text hashing; not an application extension or persistence format.
 * Well-formed Unicode is hashed as UTF-8. A text containing an
 * unpaired surrogate uses a disjoint encoding: 0xFF followed by exact UTF-16 code
 * units. The marker cannot occur in valid UTF-8, and no charset replaces input.
 */
public final class ExactTextDigests {
    private ExactTextDigests() {
    }

    /**
     * Hashes the exact text with the Unicode encoding described by this class.
     *
     * @param value non-null text whose code units must be preserved
     * @return lowercase hexadecimal SHA-256 digest
     */
    public static String sha256(String value) {
        Objects.requireNonNull(value, "value");
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            if (hasUnpairedSurrogate(value)) {
                updateMalformed(digest, value);
            } else {
                digest.update(value.getBytes(StandardCharsets.UTF_8));
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    /**
     * Updates an existing digest with a four-byte byte-length frame.
     *
     * @param digest digest to update without finalizing or resetting it
     * @param value non-null text to encode and append after its byte-length frame
     */
    public static void updateFramed(MessageDigest digest, String value) {
        Objects.requireNonNull(digest, "digest");
        Objects.requireNonNull(value, "value");
        if (hasUnpairedSurrogate(value)) {
            long length = 1L + 2L * value.length();
            if (length > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("Text frame exceeds its byte-length bound");
            }
            length(digest, (int) length);
            updateMalformed(digest, value);
        } else {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            length(digest, bytes.length);
            digest.update(bytes);
        }
    }

    private static void length(MessageDigest digest, int value) {
        digest.update((byte) (value >>> 24));
        digest.update((byte) (value >>> 16));
        digest.update((byte) (value >>> 8));
        digest.update((byte) value);
    }

    private static void updateMalformed(MessageDigest digest, String value) {
        digest.update((byte) 0xFF);
        byte[] buffer = new byte[4096];
        int used = 0;
        for (int index = 0; index < value.length(); index++) {
            char unit = value.charAt(index);
            buffer[used++] = (byte) (unit >>> 8);
            buffer[used++] = (byte) unit;
            if (used == buffer.length) {
                digest.update(buffer);
                used = 0;
            }
        }
        digest.update(buffer, 0, used);
    }

    private static boolean hasUnpairedSurrogate(String value) {
        for (int index = 0; index < value.length(); index++) {
            char unit = value.charAt(index);
            if (Character.isHighSurrogate(unit)) {
                if (index + 1 == value.length() || !Character.isLowSurrogate(value.charAt(index + 1))) {
                    return true;
                }
                index++;
            } else if (Character.isLowSurrogate(unit)) {
                return true;
            }
        }
        return false;
    }
}
