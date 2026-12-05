package io.github.ohyusu.longo.api.wire;

import java.net.URI;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.Base64;
import java.util.Locale;
import java.util.Objects;

/**
 * Strict scalar checks for first-party wire implementations.
 *
 * <p>This is an unstable internal implementation, not a supported extension
 * contract. It does not authenticate resources or change historical internal
 * text identity rules.</p>
 */
public final class WireScalars {
    private static final int MAX_EMBEDDED_BYTES = 16 * 1_024 * 1_024;
    private static final int MAX_BASE64_CHARACTERS = 4 * ((MAX_EMBEDDED_BYTES + 2) / 3);
    private static final DateTimeFormatter MICRO_INSTANT = DateTimeFormatter
        .ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSSSS'Z'", Locale.ROOT)
        .withResolverStyle(ResolverStyle.STRICT);

    private WireScalars() {
    }

    /**
     * Validates exact opaque ASCII identity syntax without normalization.
     *
     * @param value exact identity
     * @param name fixed non-sensitive field label
     * @return the original identity
     */
    public static String opaqueRef(String value, String name) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(value, name);
        if (value.isEmpty() || value.length() > 256) {
            throw new IllegalArgumentException(name + " must contain 1 to 256 opaque ASCII characters");
        }
        for (int index = 0; index < value.length(); index++) {
            char unit = value.charAt(index);
            if (!(unit >= 'A' && unit <= 'Z' || unit >= 'a' && unit <= 'z' || unit >= '0' && unit <= '9' || unit == '.'
                    || unit == '_' || unit == '~' || unit == '-')) {
                throw new IllegalArgumentException(name + " must use opaque ASCII syntax");
            }
        }
        return value;
    }

    /**
     * Validates a lower-case SHA-256 reference without authenticating its bytes.
     *
     * @param value exact digest reference
     * @param name fixed non-sensitive field label
     * @return the original digest reference
     */
    public static String digest(String value, String name) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(value, name);
        if (value.length() != 71 || !value.startsWith("sha256:")) {
            throw new IllegalArgumentException(name + " must be a canonical SHA-256 reference");
        }
        for (int index = 7; index < value.length(); index++) {
            char unit = value.charAt(index);
            if (!(unit >= '0' && unit <= '9' || unit >= 'a' && unit <= 'f')) {
                throw new IllegalArgumentException(name + " must be a canonical SHA-256 reference");
            }
        }
        return value;
    }

    /**
     * Validates a guarantee identifier without consulting current capabilities.
     *
     * @param value exact lower-case identifier
     * @return the original identifier
     */
    public static String guaranteeId(String value) {
        Objects.requireNonNull(value, "guaranteeId");
        if (value.isEmpty() || value.length() > 160 || value.charAt(0) < 'a' || value.charAt(0) > 'z') {
            throw new IllegalArgumentException("guaranteeId must use canonical lower-case syntax");
        }
        for (int index = 1; index < value.length(); index++) {
            char unit = value.charAt(index);
            if (!(unit >= 'a' && unit <= 'z' || unit >= '0' && unit <= '9' || unit == '.' || unit == '-')) {
                throw new IllegalArgumentException("guaranteeId must use canonical lower-case syntax");
            }
        }
        return value;
    }

    /**
     * Validates the nonnegative typed count domain.
     *
     * @param value count
     * @param name fixed non-sensitive field label
     * @return the unchanged count
     */
    public static long wideUInt(long value, String name) {
        Objects.requireNonNull(name, "name");
        if (value < 0) {
            throw new IllegalArgumentException(name + " must not be negative");
        }
        return value;
    }

    /**
     * Validates the positive typed count domain.
     *
     * @param value count
     * @param name fixed non-sensitive field label
     * @return the unchanged count
     */
    public static long positiveCount(long value, String name) {
        Objects.requireNonNull(name, "name");
        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }

    /**
     * Parses strict decimal wire text before any numeric normalization.
     *
     * @param value exact unsigned decimal string
     * @param name fixed non-sensitive field label
     * @return a value from zero through Long.MAX_VALUE
     */
    public static long parseWideUInt(String value, String name) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(value, name);
        if (value.isEmpty() || value.length() > 19 || value.length() > 1 && value.charAt(0) == '0') {
            throw new IllegalArgumentException(name + " must be a canonical unsigned decimal count");
        }
        long result = 0;
        for (int index = 0; index < value.length(); index++) {
            char unit = value.charAt(index);
            if (unit < '0' || unit > '9') {
                throw new IllegalArgumentException(name + " must be a canonical unsigned decimal count");
            }
            int digit = unit - '0';
            if (result > (Long.MAX_VALUE - digit) / 10) {
                throw new IllegalArgumentException(name + " exceeds the unsigned count domain");
            }
            result = result * 10 + digit;
        }
        return result;
    }

    /**
     * Parses strict positive decimal wire text without retaining an input cause.
     *
     * @param value exact positive decimal string
     * @param name fixed non-sensitive field label
     * @return a value from one through Long.MAX_VALUE
     */
    public static long parsePositiveCount(String value, String name) {
        return positiveCount(parseWideUInt(value, name), name);
    }

    /**
     * Validates exact Unicode scalar text without normalization.
     *
     * @param value original text
     * @param name non-sensitive field label used in errors
     * @param maxScalars inclusive Unicode scalar count bound
     * @return the original string
     */
    public static String unicode(String value, String name, int maxScalars) {
        Objects.requireNonNull(value, name);
        Objects.requireNonNull(name, "name");
        if (maxScalars < 0) {
            throw new IllegalArgumentException("maxScalars must not be negative");
        }
        int count = 0;
        for (int index = 0; index < value.length(); index++) {
            char unit = value.charAt(index);
            if (Character.isHighSurrogate(unit)) {
                if (index + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(index + 1))) {
                    throw new IllegalArgumentException(name + " contains an unpaired surrogate");
                }
                index++;
            } else if (Character.isLowSurrogate(unit)) {
                throw new IllegalArgumentException(name + " contains an unpaired surrogate");
            }
            if (++count > maxScalars) {
                throw new IllegalArgumentException(name + " exceeds its Unicode scalar limit");
            }
        }
        return value;
    }

    /**
     * Validates a display name using the fixed wire whitespace set.
     *
     * @param value exact name
     * @return the original name, including surrounding whitespace
     */
    public static String displayName(String value) {
        unicode(value, "name", 1_024);
        for (int index = 0; index < value.length(); ) {
            int scalar = value.codePointAt(index);
            if (!displayWhitespace(scalar)) {
                return value;
            }
            index += Character.charCount(scalar);
        }
        throw new IllegalArgumentException("name must contain a non-whitespace scalar");
    }

    /**
     * Validates an already canonical lower-case media type.
     *
     * @param value exact media type
     * @return the original media type
     */
    public static String mediaType(String value) {
        unicode(value, "mediaType", 256);
        if (!value.matches("[a-z0-9!#$&^_.+-]+/[a-z0-9!#$&^_.+-]+")) {
            throw new IllegalArgumentException("mediaType is malformed");
        }
        return value;
    }

    /**
     * Validates an absolute locator without resolution or lexical rewriting.
     *
     * @param value URI data; this does not grant access
     * @return its original lexical representation
     */
    public static String uri(URI value) {
        Objects.requireNonNull(value, "uri");
        String text = unicode(value.toString(), "uri", 8_192);
        if (!value.isAbsolute()) {
            throw new IllegalArgumentException("uri must be absolute");
        }
        return text;
    }

    /**
     * Formats an exact UTC microsecond instant in years 0001 through 9999.
     *
     * @param value timestamp, without sub-microsecond remainder
     * @return the fixed six-fractional-digit UTC representation
     */
    public static String microInstant(Instant value) {
        Objects.requireNonNull(value, "instant");
        if (value.getNano() % 1_000 != 0) {
            throw new IllegalArgumentException("instant must have exact microsecond precision");
        }
        try {
            LocalDateTime dateTime = LocalDateTime.ofInstant(value, ZoneOffset.UTC);
            if (dateTime.getYear() < 1 || dateTime.getYear() > 9_999) {
                throw new IllegalArgumentException("instant year must be between 0001 and 9999");
            }
            return MICRO_INSTANT.format(dateTime);
        } catch (DateTimeException failure) {
            throw new IllegalArgumentException("instant is outside the wire calendar", failure);
        }
    }

    /**
     * Parses the exact wire microsecond grammar and a real calendar date.
     *
     * @param value fixed six-fractional-digit UTC text
     * @return the exact timestamp, without truncation
     */
    public static Instant parseMicroInstant(String value) {
        Objects.requireNonNull(value, "instant");
        if (!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{6}Z")) {
            throw new IllegalArgumentException("instant must use the exact wire microsecond grammar");
        }
        try {
            Instant instant = LocalDateTime.parse(value, MICRO_INSTANT).toInstant(ZoneOffset.UTC);
            if (!microInstant(instant).equals(value)) {
                throw new IllegalArgumentException("instant is not canonical");
            }
            return instant;
        } catch (DateTimeException failure) {
            throw new IllegalArgumentException("instant is not a valid wire calendar date", failure);
        }
    }

    /**
     * Decodes canonical padded basic Base64 for a bounded embedded resource.
     *
     * @param value exact standard Base64, without whitespace
     * @return newly allocated bytes, at most 16 MiB
     */
    public static byte[] decodeBase64(String value) {
        Objects.requireNonNull(value, "dataBase64");
        if (value.length() > MAX_BASE64_CHARACTERS || value.length() % 4 != 0) {
            throw new IllegalArgumentException("dataBase64 exceeds its bound or has invalid padding");
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(value);
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("dataBase64 is malformed", failure);
        }
        if (bytes.length > MAX_EMBEDDED_BYTES || !Base64.getEncoder().encodeToString(bytes).equals(value)) {
            throw new IllegalArgumentException("dataBase64 must be canonical within the embedded byte limit");
        }
        return bytes;
    }

    private static boolean displayWhitespace(int scalar) {
        return scalar >= 0x0009 && scalar <= 0x000D || scalar == 0x0020 || scalar == 0x00A0 || scalar == 0x1680
                || scalar >= 0x2000 && scalar <= 0x200A || scalar == 0x2028 || scalar == 0x2029 || scalar == 0x202F
                || scalar == 0x205F || scalar == 0x3000 || scalar == 0xFEFF;
    }
}
