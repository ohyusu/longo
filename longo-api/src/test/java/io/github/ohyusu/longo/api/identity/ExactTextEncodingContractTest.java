package io.github.ohyusu.longo.api.identity;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/**
 * Independent integer-unit oracle; never derives expected bytes from the production encoder.
 */
class ExactTextEncodingContractTest {
    private static final String BOUND = "Retained text exceeds its bound";
    private static final String NEGATIVE = "Text bound must not be negative";
    private static final String INVALID = "Invalid retained text encoding";
    private static final String PLAIN = "Malformed text requires its tagged encoding";
    private static final String REDUNDANT = "Tagged text must contain an unpaired surrogate";

    @Test
    void matchesFixedRawAndPlainOrTaggedVectors() throws IOException {
        List<Vector> vectors = vectors("golden.tsv");
        assertEquals(25, vectors.size());
        for (Vector vector : vectors) {
            String value = vector.value();
            byte[] expected = HexFormat.of().parseHex(vector.hex());
            assertArrayEquals(expected, ExactTextEncoding.encodeUtf16be(value, value.length()), vector.id());
            assertEquals(value, ExactTextEncoding.decodeUtf16be(expected, value.length()), vector.id());
            if (vector.wellFormed()) {
                assertEquals(Optional.empty(), ExactTextEncoding.encodeMalformed(value, value.length(), 0), vector.id());
                assertSame(value, ExactTextEncoding.decodePlain(value, value.length()), vector.id());
            } else {
                assertEquals(Optional.of(vector.base64()),
                        ExactTextEncoding.encodeMalformed(value, value.length(), vector.base64().length()), vector.id());
                assertEquals(value,
                        ExactTextEncoding.decodeMalformed("utf16be", vector.base64(), value.length(),
                                vector.base64().length()), vector.id());
                invalid(() -> ExactTextEncoding.decodePlain(value, value.length()), PLAIN);
            }
        }
    }

    @Test
    void preservesEverySingleUnpairedUnitAgainstFixedOracle() throws IOException {
        List<Vector> vectors = vectors("lone-surrogates.tsv");
        assertEquals(2_048, vectors.size());
        assertEquals("lone-D800", vectors.get(0).id());
        assertEquals("lone-DFFF", vectors.get(vectors.size() - 1).id());
        for (Vector vector : vectors) {
            String value = vector.value();
            assertEquals(1, value.length());
            byte[] expected = HexFormat.of().parseHex(vector.hex());
            assertArrayEquals(expected, ExactTextEncoding.encodeUtf16be(value, 1), vector.id());
            assertEquals(value, ExactTextEncoding.decodeUtf16be(expected, 1), vector.id());
            assertEquals(Optional.of(vector.base64()), ExactTextEncoding.encodeMalformed(value, 1, 4), vector.id());
            assertEquals(value, ExactTextEncoding.decodeMalformed("utf16be", vector.base64(), 1, 4), vector.id());
            invalid(() -> ExactTextEncoding.decodePlain(value, 1), PLAIN);
        }
    }

    @Test
    void rejectsNonCanonicalBase64() {
        List<String> invalid = new ArrayList<>(List.of("2AA", "2AAAQQ", "2AA==", "2A=A", "2AB=", "2AAAQR==", "2-A=",
                "3_8=", "2!A=", "====", "A===", "2AA=AAAA"));
        invalid.add(chars(0x32, 0x20, 0x41, 0x3d));
        invalid.add(chars(0x32, 0x0a, 0x41, 0x3d));
        invalid.add(chars(0x32, 0, 0x41, 0x3d));
        invalid.add(chars(0x32, 0x0100, 0x41, 0x3d));
        for (String data : invalid) {
            invalid(() -> ExactTextEncoding.decodeMalformed("utf16be", data, 32, 128), INVALID);
        }
        assertEquals(chars(0xd800), ExactTextEncoding.decodeMalformed("utf16be", "2AA=", 1, 4));
        assertEquals(chars(0xd800, 0x41), ExactTextEncoding.decodeMalformed("utf16be", "2AAAQQ==", 2, 8));
        assertEquals(chars(0xd800, 0x41, 0x42), ExactTextEncoding.decodeMalformed("utf16be", "2AAAQQBC", 3, 8));
        assertEquals(chars(0xdbe0), ExactTextEncoding.decodeMalformed("utf16be", "2+A=", 1, 4));
        assertEquals(chars(0xdfff), ExactTextEncoding.decodeMalformed("utf16be", "3/8=", 1, 4));
    }

    @Test
    void rejectsRedundantTagsAndUnknownEncodings() {
        for (String data : List.of("", "AEE=", "AAA=", "/v8=", "2D3eAA==")) {
            invalid(() -> ExactTextEncoding.decodeMalformed("utf16be", data, 16, 64), REDUNDANT);
        }
        for (String encoding : List.of("", "UTF16BE", "utf-16be", " utf16be", "utf16be ", "SECRET_encoding")) {
            invalid(() -> ExactTextEncoding.decodeMalformed(encoding, "2AA=", 1, 4), INVALID);
        }
        invalid(() -> ExactTextEncoding.decodeMalformed("utf16be", "2A==", 1, 4), INVALID);
    }

    @Test
    void enforcesUtf16AndBase64BoundsIndependently() {
        String[] values = {chars(0xd800), chars(0xd800, 0x41), chars(0xd800, 0x41, 0x42)};
        String[] data = {"2AA=", "2AAAQQ==", "2AAAQQBC"};
        for (int index = 0; index < values.length; index++) {
            String value = values[index];
            String base64 = data[index];
            int units = index + 1;
            int length = base64.length();
            assertEquals(Optional.of(base64), ExactTextEncoding.encodeMalformed(value, units, length));
            assertEquals(Optional.of(base64), ExactTextEncoding.encodeMalformed(value, units + 1, length + 1));
            invalid(() -> ExactTextEncoding.encodeMalformed(value, units - 1, length), BOUND);
            invalid(() -> ExactTextEncoding.encodeMalformed(value, units, length - 1), BOUND);
            assertEquals(value, ExactTextEncoding.decodeMalformed("utf16be", base64, units, length));
            assertEquals(value, ExactTextEncoding.decodeMalformed("utf16be", base64, units + 1, length + 1));
            invalid(() -> ExactTextEncoding.decodeMalformed("utf16be", base64, units - 1, length), BOUND);
            invalid(() -> ExactTextEncoding.decodeMalformed("utf16be", base64, units, length - 1), BOUND);
        }
        String pair = chars(0xd800, 0xdc00);
        invalid(() -> ExactTextEncoding.decodePlain(pair, 1), BOUND);
        invalid(() -> ExactTextEncoding.encodeMalformed(pair, 1, 0), BOUND);
        invalid(() -> ExactTextEncoding.encodeUtf16be(pair, 1), BOUND);
        invalid(() -> ExactTextEncoding.decodeUtf16be(HexFormat.of().parseHex("d800dc00"), 1), BOUND);
        assertSame(pair, ExactTextEncoding.decodePlain(pair, 2));
        assertEquals(Optional.empty(), ExactTextEncoding.encodeMalformed(pair, 2, 0));
        assertEquals(Optional.empty(), ExactTextEncoding.encodeMalformed("", 0, 0));
        assertSame("", ExactTextEncoding.decodePlain("", 0));
        assertArrayEquals(new byte[0], ExactTextEncoding.encodeUtf16be("", 0));
        assertEquals("", ExactTextEncoding.decodeUtf16be(new byte[0], 0));
        invalid(() -> ExactTextEncoding.encodeMalformed(chars(0xd800), 1, 0), BOUND);
        invalid(() -> ExactTextEncoding.decodePlain("A", 0), BOUND);
        assertArrayEquals(HexFormat.of().parseHex("0041"), ExactTextEncoding.encodeUtf16be("A", Integer.MAX_VALUE));
        assertEquals("A", ExactTextEncoding.decodeUtf16be(HexFormat.of().parseHex("0041"), Integer.MAX_VALUE));
        assertSame(pair, ExactTextEncoding.decodePlain(pair, Integer.MAX_VALUE));
        assertEquals(Optional.empty(), ExactTextEncoding.encodeMalformed(pair, Integer.MAX_VALUE, Integer.MAX_VALUE));
        assertEquals(Optional.of("2AA="),
                ExactTextEncoding.encodeMalformed(chars(0xd800), Integer.MAX_VALUE, Integer.MAX_VALUE));
        assertEquals(chars(0xd800),
                ExactTextEncoding.decodeMalformed("utf16be", "2AA=", Integer.MAX_VALUE, Integer.MAX_VALUE));
    }

    @Test
    void rawDecoderRejectsOddLengthAndPreservesAllUnits() {
        invalid(() -> ExactTextEncoding.decodeUtf16be(new byte[] {(byte) 0xd8}, 1), INVALID);
        invalid(() -> ExactTextEncoding.decodeUtf16be(new byte[] {0, 0x41, 0}, 2), INVALID);
        assertEquals("", ExactTextEncoding.decodeUtf16be(new byte[0], 0));
        String exact = chars(0xfeff, 0xfffe, 0, 0xd800, 0xdc00, 0xdc00);
        byte[] expected = HexFormat.of().parseHex("fefffffe0000d800dc00dc00");
        assertEquals(exact, ExactTextEncoding.decodeUtf16be(expected, 6));
        assertEquals(exact, ExactTextEncoding.decodeUtf16be(expected, 7));
        invalid(() -> ExactTextEncoding.decodeUtf16be(expected, 5), BOUND);
        String key = chars(0xfeff, 0xd800, 0, 0x41).repeat(40);
        byte[] keyBytes = HexFormat.of().parseHex("feffd80000000041".repeat(40));
        assertEquals(160, key.length());
        assertEquals(320, keyBytes.length);
        assertArrayEquals(keyBytes, ExactTextEncoding.encodeUtf16be(key, 160));
        assertEquals(key, ExactTextEncoding.decodeUtf16be(keyBytes, 160));
        invalid(() -> ExactTextEncoding.encodeUtf16be(key, 159), BOUND);
        invalid(() -> ExactTextEncoding.decodeUtf16be(keyBytes, 159), BOUND);
    }

    @Test
    void doesNotExposeOrRetainMutableByteArrays() {
        String value = chars(0xfeff, 0xd800, 0);
        byte[] expected = HexFormat.of().parseHex("feffd8000000");
        byte[] first = ExactTextEncoding.encodeUtf16be(value, 3);
        byte[] second = ExactTextEncoding.encodeUtf16be(value, 3);
        assertNotSame(first, second);
        first[0] = 0;
        assertArrayEquals(expected, second);
        assertArrayEquals(expected, ExactTextEncoding.encodeUtf16be(value, 3));
        byte[] source = expected.clone();
        String decoded = ExactTextEncoding.decodeUtf16be(source, 3);
        Arrays.fill(source, (byte) 0);
        assertEquals(value, decoded);
        byte[] firstEmpty = ExactTextEncoding.encodeUtf16be("", 0);
        byte[] secondEmpty = ExactTextEncoding.encodeUtf16be("", 0);
        assertNotSame(firstEmpty, secondEmpty);
    }

    @Test
    void rejectsNullAndNegativeConfiguration() {
        missing(() -> ExactTextEncoding.encodeMalformed(null, 1, 4), "value");
        missing(() -> ExactTextEncoding.decodePlain(null, 1), "value");
        missing(() -> ExactTextEncoding.encodeUtf16be(null, 1), "value");
        missing(() -> ExactTextEncoding.decodeUtf16be(null, 1), "value");
        missing(() -> ExactTextEncoding.decodeMalformed(null, "2AA=", 1, 4), "encoding");
        missing(() -> ExactTextEncoding.decodeMalformed("utf16be", null, 1, 4), "data");
        invalid(() -> ExactTextEncoding.encodeMalformed("", -1, 0), NEGATIVE);
        invalid(() -> ExactTextEncoding.encodeMalformed("", 0, -1), NEGATIVE);
        invalid(() -> ExactTextEncoding.encodeMalformed("A", 1, -1), NEGATIVE);
        invalid(() -> ExactTextEncoding.decodePlain("", -1), NEGATIVE);
        invalid(() -> ExactTextEncoding.encodeUtf16be("", -1), NEGATIVE);
        invalid(() -> ExactTextEncoding.decodeUtf16be(new byte[0], -1), NEGATIVE);
        invalid(() -> ExactTextEncoding.decodeMalformed("utf16be", "2AA=", -1, 4), NEGATIVE);
        invalid(() -> ExactTextEncoding.decodeMalformed("utf16be", "2AA=", 1, -1), NEGATIVE);
    }

    @Test
    void reportsOnlyFixedRedactedFailures() {
        String secret = "SECRET_CONTENT_BOUND_42";
        invalid(() -> ExactTextEncoding.encodeUtf16be(secret, 0), BOUND);
        invalid(() -> ExactTextEncoding.decodePlain(secret, 0), BOUND);
        invalid(() -> ExactTextEncoding.decodePlain(secret + chars(0xd800), 128), PLAIN);
        invalid(() -> ExactTextEncoding.encodeMalformed(secret, 128, -1), NEGATIVE);
        invalid(() -> ExactTextEncoding.decodeMalformed("SECRET_ENCODING_42", "2AA=", 1, 4), INVALID);
        invalid(() -> ExactTextEncoding.decodeMalformed("utf16be", "SECRET_BASE64_42", 128, 128), INVALID);
        invalid(() -> ExactTextEncoding.decodeMalformed("utf16be", "AEE=", 1, 4), REDUNDANT);
        invalid(() -> ExactTextEncoding.decodeUtf16be(new byte[] {0x53}, 1), INVALID);
    }

    private static void invalid(Executable operation, String message) {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, operation);
        assertEquals(message, failure.getMessage());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
    }

    private static void missing(Executable operation, String name) {
        NullPointerException failure = assertThrows(NullPointerException.class, operation);
        assertEquals(name, failure.getMessage());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
    }

    private static String chars(int... values) {
        char[] units = new char[values.length];
        for (int index = 0; index < values.length; index++) {
            units[index] = (char) values[index];
        }
        return new String(units);
    }

    private static List<Vector> vectors(String name) throws IOException {
        InputStream source = ExactTextEncodingContractTest.class.getResourceAsStream("/exact-text-helper/" + name);
        if (source == null) {
            throw new IOException("Missing independent exact-text fixture");
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(source, StandardCharsets.US_ASCII))) {
            List<Vector> result = new ArrayList<>();
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("#") || line.isEmpty()) {
                    continue;
                }
                String[] columns = line.split("\\|", -1);
                assertEquals(6, columns.length);
                String[] numbers = columns[1].isEmpty() ? new String[0] : columns[1].split(",");
                char[] units = new char[numbers.length];
                for (int index = 0; index < numbers.length; index++) {
                    units[index] = (char) Integer.parseInt(numbers[index], 16);
                }
                assertTrue(columns[3].equals("true") || columns[3].equals("false"));
                result.add(
                        new Vector(columns[0], new String(units), Boolean.parseBoolean(columns[3]), columns[4],
                                columns[5]));
            }
            return List.copyOf(result);
        }
    }

    private record Vector(String id, String value, boolean wellFormed, String hex, String base64) {}
}
