package io.github.ohyusu.longo.api.identity;

import java.util.Base64;
import java.util.Objects;
import java.util.Optional;

/**
 * Bounded, lossless text encoding for first-party retained data and query keys.
 *
 * <p>This is not an application extension or a public wire format. Schema owners
 * validate the surrounding JSON shape and complete document budget. Raw bytes
 * preserve every UTF-16 code unit; no byte order mark has special meaning.</p>
 *
 * @hidden
 */
public final class ExactTextEncoding {
    private static final String NEGATIVE_BOUND = "Text bound must not be negative";
    private static final String EXCESSIVE = "Retained text exceeds its bound";
    private static final String INVALID = "Invalid retained text encoding";
    private static final String REQUIRES_TAG = "Malformed text requires its tagged encoding";
    private static final String REQUIRES_MALFORMED = "Tagged text must contain an unpaired surrogate";

    private ExactTextEncoding() {
    }

    /**
     * Encodes only text containing an unpaired surrogate as canonical Base64.
     *
     * <p>A well-formed value, including the empty string, returns an empty
     * Optional even when the Base64 bound is zero. An empty Optional does not
     * represent an absent source value. All bounds must still be nonnegative.</p>
     *
     * @param value exact original text
     * @param maxUtf16Units maximum original UTF-16 code units
     * @param maxBase64Characters maximum Base64 data characters, excluding any JSON wrapper
     * @return Base64 of raw big-endian units, or empty for well-formed text
     * @throws NullPointerException if value is null
     * @throws IllegalArgumentException if a bound is negative or the text exceeds a bound
     */
    public static Optional<String> encodeMalformed(String value, int maxUtf16Units, int maxBase64Characters) {
        requireBound(maxUtf16Units);
        requireBound(maxBase64Characters);
        Objects.requireNonNull(value, "value");
        requireUnits(value.length(), maxUtf16Units);
        if (!hasUnpairedSurrogate(value)) {
            return Optional.empty();
        }
        long byteLength = 2L * value.length();
        long base64Length = 4L * ((byteLength + 2L) / 3L);
        if (byteLength > Integer.MAX_VALUE || base64Length > Integer.MAX_VALUE || base64Length > maxBase64Characters) {
            throw new IllegalArgumentException(EXCESSIVE);
        }
        return Optional.of(Base64.getEncoder().encodeToString(encodeUtf16be(value, maxUtf16Units)));
    }

    /**
     * Validates a plain retained string without changing its value.
     *
     * @param value original plain string
     * @param maxUtf16Units maximum UTF-16 code units
     * @return the original string
     * @throws NullPointerException if value is null
     * @throws IllegalArgumentException if the bound is negative, exceeded, or the string contains an unpaired surrogate
     */
    public static String decodePlain(String value, int maxUtf16Units) {
        requireBound(maxUtf16Units);
        Objects.requireNonNull(value, "value");
        requireUnits(value.length(), maxUtf16Units);
        if (hasUnpairedSurrogate(value)) {
            throw new IllegalArgumentException(REQUIRES_TAG);
        }
        return value;
    }

    /**
     * Decodes canonical Base64 data from a malformed-text capsule.
     *
     * <p>The schema owner must separately validate the capsule's exact fields,
     * types and duplicate keys. This method requires the encoding name
     * {@code utf16be}, canonical standard Base64 and an unpaired surrogate in
     * the decoded value. A redundant capsule for well-formed text is rejected.</p>
     *
     * @param encoding exact encoding identifier
     * @param data canonical Base64 of original big-endian UTF-16 units
     * @param maxUtf16Units maximum decoded UTF-16 code units
     * @param maxBase64Characters maximum Base64 data characters
     * @return the exact original text
     * @throws NullPointerException if encoding or data is null
     * @throws IllegalArgumentException if a bound, encoding or data is invalid, or decoded text is well-formed
     */
    public static String decodeMalformed(String encoding, String data, int maxUtf16Units, int maxBase64Characters) {
        requireBound(maxUtf16Units);
        requireBound(maxBase64Characters);
        Objects.requireNonNull(encoding, "encoding");
        Objects.requireNonNull(data, "data");
        if (!"utf16be".equals(encoding)) {
            throw new IllegalArgumentException(INVALID);
        }
        int length = data.length();
        if (length > maxBase64Characters) {
            throw new IllegalArgumentException(EXCESSIVE);
        }
        if (length % 4 != 0) {
            throw new IllegalArgumentException(INVALID);
        }
        int padding = length > 0 && data.charAt(length - 1) == '=' ? 1 : 0;
        if (padding == 1 && data.charAt(length - 2) == '=') {
            padding = 2;
        }
        long byteLength = 3L * (length / 4L) - padding;
        if (byteLength > Integer.MAX_VALUE || byteLength / 2L > maxUtf16Units) {
            throw new IllegalArgumentException(EXCESSIVE);
        }
        if (byteLength % 2L != 0) {
            throw new IllegalArgumentException(INVALID);
        }
        int bodyLength = length - padding;
        for (int index = 0; index < bodyLength; index++) {
            if (base64Value(data.charAt(index)) < 0) {
                throw new IllegalArgumentException(INVALID);
            }
        }
        if (padding > 0) {
            int last = base64Value(data.charAt(bodyLength - 1));
            int unusedBits = padding == 2 ? 15 : 3;
            if ((last & unusedBits) != 0) {
                throw new IllegalArgumentException(INVALID);
            }
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(data);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(INVALID);
        }
        String value = decodeUtf16be(bytes, maxUtf16Units);
        if (!hasUnpairedSurrogate(value)) {
            throw new IllegalArgumentException(REQUIRES_MALFORMED);
        }
        return value;
    }

    /**
     * Encodes all original UTF-16 units as two big-endian bytes each.
     *
     * <p>Well-formed and malformed text are equally representable. No marker,
     * replacement, normalization or byte order mark is added.</p>
     *
     * @param value exact original text
     * @param maxUtf16Units maximum original UTF-16 code units
     * @return a newly allocated byte array
     * @throws NullPointerException if value is null
     * @throws IllegalArgumentException if the bound is negative or a length bound is exceeded
     */
    public static byte[] encodeUtf16be(String value, int maxUtf16Units) {
        requireBound(maxUtf16Units);
        Objects.requireNonNull(value, "value");
        requireUnits(value.length(), maxUtf16Units);
        long byteLength = 2L * value.length();
        if (byteLength > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(EXCESSIVE);
        }
        byte[] bytes = new byte[(int) byteLength];
        for (int index = 0; index < value.length(); index++) {
            char unit = value.charAt(index);
            bytes[2 * index] = (byte) (unit >>> 8);
            bytes[2 * index + 1] = (byte) unit;
        }
        return bytes;
    }

    /**
     * Restores original UTF-16 units from their raw big-endian bytes.
     *
     * <p>Every code unit is preserved, including unpaired surrogates and
     * {@code U+FEFF}. Later input-array changes cannot change the result. A
     * consistent snapshot during concurrent input modification is not promised.</p>
     *
     * @param value raw bytes containing exactly two bytes per code unit
     * @param maxUtf16Units maximum decoded UTF-16 code units
     * @return an immutable string of the original units
     * @throws NullPointerException if value is null
     * @throws IllegalArgumentException if the bound is negative, exceeded, or the byte length is odd
     */
    public static String decodeUtf16be(byte[] value, int maxUtf16Units) {
        requireBound(maxUtf16Units);
        Objects.requireNonNull(value, "value");
        if (value.length % 2 != 0) {
            throw new IllegalArgumentException(INVALID);
        }
        int units = value.length / 2;
        requireUnits(units, maxUtf16Units);
        char[] characters = new char[units];
        for (int index = 0; index < units; index++) {
            characters[index] = (char) (((value[2 * index] & 255) << 8) | (value[2 * index + 1] & 255));
        }
        return new String(characters);
    }

    private static void requireBound(int bound) {
        if (bound < 0) {
            throw new IllegalArgumentException(NEGATIVE_BOUND);
        }
    }

    private static void requireUnits(int units, int maximum) {
        if (units > maximum) {
            throw new IllegalArgumentException(EXCESSIVE);
        }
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

    private static int base64Value(char value) {
        if (value >= 'A' && value <= 'Z') {
            return value - 'A';
        }
        if (value >= 'a' && value <= 'z') {
            return value - 'a' + 26;
        }
        if (value >= '0' && value <= '9') {
            return value - '0' + 52;
        }
        if (value == '+') {
            return 62;
        }
        return value == '/' ? 63 : -1;
    }
}
